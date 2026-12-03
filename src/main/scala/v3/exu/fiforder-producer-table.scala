package boom.v3.exu

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.Parameters

import boom.v3.common._
import boom.v3.util.{GetNewBrMask, IsKilledByBranch}

class FIFOrderProducerWrite(val pregSz: Int)(implicit p: Parameters) extends BoomBundle
{
  val pdst    = UInt(pregSz.W)
  val is_load = Bool()
  val in_fifo = Bool()
  val br_mask = UInt(maxBrCount.W)
}

/**
 * One entry per physical register. Written when the producing uop dispatches,
 * cleared when that register wakes up. A mispredicted producer is dropped with
 * the same branch mask the issue queue uses, and a pipeline flush clears the
 * table. Readers see the registered state; same-cycle producers are bypassed
 * by the caller.
 */
class FIFOrderProducerTable(
  val numPregs: Int,
  val numWbPorts: Int)
  (implicit p: Parameters) extends BoomModule
{
  val pregSz = log2Ceil(numPregs)

  val io = IO(new BoomBundle {
    val writes    = Input(Vec(coreWidth, Valid(new FIFOrderProducerWrite(pregSz))))
    val wb_valids = Input(Vec(numWbPorts, Bool()))
    val wb_pdsts  = Input(Vec(numWbPorts, UInt(maxPregSz.W)))
    val brupdate  = Input(new BrUpdateInfo())
    val flush     = Input(Bool())

    val valids  = Output(Vec(numPregs, Bool()))
    val is_load = Output(Vec(numPregs, Bool()))
    val in_fifo = Output(Vec(numPregs, Bool()))
  })

  val valids  = RegInit(VecInit(Seq.fill(numPregs)(false.B)))
  val loads   = RegInit(VecInit(Seq.fill(numPregs)(false.B)))
  val fifos   = RegInit(VecInit(Seq.fill(numPregs)(false.B)))
  val masks   = RegInit(VecInit(Seq.fill(numPregs)(0.U(maxBrCount.W))))

  for (i <- 0 until numPregs) {
    val idx = i.U(pregSz.W)
    val woken = io.wb_valids.zip(io.wb_pdsts).map { case (valid, pdst) =>
      valid && pdst(pregSz - 1, 0) === idx
    }.reduce(_ || _)
    val killed = valids(i) && IsKilledByBranch(io.brupdate, masks(i))

    val next_valid  = Wire(Bool())
    val next_load   = Wire(Bool())
    val next_fifo   = Wire(Bool())
    val next_mask   = Wire(UInt(maxBrCount.W))
    next_valid := valids(i) && !woken && !killed
    next_load  := loads(i)
    next_fifo  := fifos(i)
    next_mask  := GetNewBrMask(io.brupdate, masks(i))

    // Younger slots in this dispatch group override older writes to the same preg.
    for (w <- 0 until coreWidth) {
      when (io.writes(w).valid && io.writes(w).bits.pdst === idx) {
        next_valid := true.B
        next_load  := io.writes(w).bits.is_load
        next_fifo  := io.writes(w).bits.in_fifo
        next_mask  := io.writes(w).bits.br_mask
      }
    }

    when (io.flush) {
      valids(i) := false.B
      loads(i)  := false.B
      fifos(i)  := false.B
      masks(i)  := 0.U
    } .otherwise {
      valids(i) := next_valid
      loads(i)  := next_load
      fifos(i)  := next_fifo
      masks(i)  := next_mask
    }
  }

  io.valids  := valids
  io.is_load := loads
  io.in_fifo := fifos
}

/**
 * Dispatch-time FIFOrder class for one uop.
 * R@D: no busy source. AR@D: every busy source is produced from a FIFO.
 * LDTail: a busy source is a load, and none is an unknown or out-of-order producer.
 * Anything else, including a producer-table miss, stays in the conventional queue.
 *
 * inFifo is recorded only for a uop that will actually enter a FIFO: its
 * unit is enabled, its class is not OOO, and that class's FIFO has depth > 0
 * (a depth-0 class is steered into the conventional window by the issue unit).
 * The caller additionally clears it for an FP uop that spills to the window.
 *
 * Integer SFB-shadow (predicated) uops stay OOO. The FIFOs do not track the
 * predicate operand (ppred), so only the conventional window may hold them.
 */
object FIFOrderClassify
{
  def apply(
    u: MicroOp,
    slot: Int,
    // Pre-bypass source physregs and busy bits. The bypassed copies depend on dis_fire.
    rawPrs1: UInt, rawBusy1: Bool,
    rawPrs2: UInt, rawBusy2: Bool,
    rawPrs3: UInt, rawBusy3: Bool,
    valids: Vec[Bool],
    uops: Vec[MicroOp],
    olderInFifo: Seq[Bool],
    fpValids: Option[Vec[Bool]],
    fpLoads: Option[Vec[Bool]],
    fpFifos: Option[Vec[Bool]],
    intValids: Option[Vec[Bool]],
    intLoads: Option[Vec[Bool]],
    intFifos: Option[Vec[Bool]],
    fpregSz: Int,
    ipregSz: Int,
    enableFp: Boolean,
    enableInt: Boolean,
    // FIFO depths per class: (R@D, AR@D, LDTail). 0 means that FIFO does not exist.
    fpDepths: (Int, Int, Int) = (1, 1, 1),
    intDepths: (Int, Int, Int) = (1, 1, 1)
  ): (UInt, Bool) = {

    def stored(valids: Option[Vec[Bool]], loads: Option[Vec[Bool]], fifos: Option[Vec[Bool]],
               prs: UInt, sz: Int): (Bool, Bool) = {
      (valids, loads, fifos) match {
        case (Some(v), Some(l), Some(f)) =>
          val idx = prs(sz - 1, 0)
          (v(idx) && l(idx), v(idx) && f(idx))
        case _ => (false.B, false.B)
      }
    }

    // hit is a same-group writer of this architectural source. The rename
    // bypass marks that source busy, but the bypass reads dis_fire, so the
    // busy bit here is the pre-bypass table and the hit stands in for it.
    def producer(isFlt: Bool, prs: UInt, lrs: UInt): (Bool, Bool, Bool) = {
      val (fpLoad, fpFifo) = stored(fpValids, fpLoads, fpFifos, prs, fpregSz)
      val (intLoad, intFifo) = stored(intValids, intLoads, intFifos, prs, ipregSz)
      val tableLoad = Mux(isFlt, fpLoad, intLoad)
      val tableFifo = Mux(isFlt, fpFifo, intFifo)
      if (slot == 0) {
        (tableLoad, tableFifo, false.B)
      } else {
        // Match the architectural register. pdst === prs would read the
        // dis_fire bypass and close a loop through dispatch readiness.
        val hits = (0 until slot).map { j =>
          valids(j) && uops(j).ldst_val && uops(j).ldst === lrs &&
            Mux(isFlt, uops(j).dst_rtype === RT_FLT, uops(j).dst_rtype === RT_FIX)
        }
        val hit = hits.reduce(_ || _)
        val sel = PriorityEncoderOH(hits.reverse).reverse
        val bypassLoad = Mux1H(sel, (0 until slot).map(j => uops(j).uopc === uopLD))
        val bypassFifo = Mux1H(sel, olderInFifo)
        (Mux(hit, bypassLoad, tableLoad), Mux(hit, bypassFifo, tableFifo), hit)
      }
    }

    // rs3 is only a source when frs3_en is set. rs1/rs2 busy is already gated
    // by rtype in the rename stage; a same-group hit is only counted for those.
    val sources = Seq(
      (rawBusy1, u.lrs1_rtype === RT_FLT, rawPrs1, u.lrs1, u.lrs1_rtype === RT_FLT || u.lrs1_rtype === RT_FIX),
      (rawBusy2, u.lrs2_rtype === RT_FLT, rawPrs2, u.lrs2, u.lrs2_rtype === RT_FLT || u.lrs2_rtype === RT_FIX),
      (rawBusy3, true.B, rawPrs3, u.lrs3, u.frs3_en)
    )
    val resolved = sources.map { case (busy, isFlt, prs, lrs, live) =>
      val (isLoad, inFifo, hit) = producer(isFlt, prs, lrs)
      val effBusy = busy || (hit && live)
      val other = effBusy && !isLoad && !inFifo
      val load  = effBusy && isLoad
      (other, load, effBusy)
    }
    val anyBusy  = resolved.map(_._3).reduce(_ || _)
    val anyOther = resolved.map(_._1).reduce(_ || _)
    val anyLoad  = resolved.map(_._2).reduce(_ || _)

    val steerFp = if (enableFp) {
      (u.iq_type & IQT_FP) =/= 0.U && u.uopc =/= uopSTA
    } else {
      false.B
    }
    val steerInt = if (enableInt) {
      (u.iq_type & IQT_INT) =/= 0.U && !u.is_sfb_shadow
    } else {
      false.B
    }
    val steer = steerFp || steerInt

    // Conventional queue wins over a load, and a load wins over a FIFO producer.
    val computed = Mux(!anyBusy, FIFOClass.R_AT_D,
                   Mux(anyOther, FIFOClass.OOO,
                   Mux(anyLoad,  FIFOClass.LD_TAIL, FIFOClass.AR_AT_D)))
    val fclass = Mux(steer, computed, FIFOClass.OOO)
    def hasFifo(d: (Int, Int, Int)): Bool =
      Mux(fclass === FIFOClass.R_AT_D,  (d._1 > 0).B,
      Mux(fclass === FIFOClass.AR_AT_D, (d._2 > 0).B,
      Mux(fclass === FIFOClass.LD_TAIL, (d._3 > 0).B, false.B)))
    val recordInFifo = (steerFp && hasFifo(fpDepths)) || (steerInt && hasFifo(intDepths))
    (fclass, recordInFifo)
  }
}
