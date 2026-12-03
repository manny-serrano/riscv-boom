package boom.v3.exu

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.Parameters

import boom.v3.common._
import boom.v3.exu.FUConstants._

/**
 * FP FIFOrder Issue Unit:
 * Splits the baseline FP issue window into:
 *   1. R@D FIFO    (FIFOClass.R_AT_D)  - all operands ready at dispatch
 *   2. AR@D FIFO   (FIFOClass.AR_AT_D) - operands become ready shortly after dispatch
 *   3. LDTail FIFO (FIFOClass.LD_TAIL) - load-dependent chains
 *   4. Conventional OoO Window (fpConvIssueParam) - fallback/irregular instructions
 */
class IssueUnitFpFIFOrder(
  params: IssueParams,
  numWakeupPorts: Int)
  (implicit p: Parameters)
  extends BoomModule
  with IssueUnitConstants
  with HasIssueUnitIO
{
  val issueWidth    = params.issueWidth
  val dispatchWidth = params.dispatchWidth

  val io = IO(new IssueUnitIO(issueWidth, numWakeupPorts, dispatchWidth))
  // Present only on this unit, so the baseline FP issue unit's ports stay unchanged.
  // These are the rename busy-table bits. Residents consult them; the table is not copied.
  val fiforder_fp_busy = IO(Input(UInt(numFpPhysRegs.W)))
  val fiforder_dis_valids = IO(Input(UInt(dispatchWidth.W)))
  // Uops steered into the conventional window because their FIFO was full.
  // The producer table must record these as not FIFO-resident.
  val fiforder_fell_back = IO(Output(Vec(dispatchWidth, Bool())))

  // Paper window is fifoIssueWidth (3). Clamped to the baseline FP issue width.
  val nIss = fpFifoIssueWidth
  val rdFifo     = Module(new FIFOrderFifoQueue(fpRdDepth, maxPregSz,     numWakeupPorts, dispatchWidth, nIss, isFp = true))
  val ardFifo    = Module(new FIFOrderFifoQueue(fpArdDepth, maxPregSz,    numWakeupPorts, dispatchWidth, nIss, isFp = true))
  val ldTailFifo = Module(new FIFOrderFifoQueue(fpLdTailDepth, maxPregSz, numWakeupPorts, dispatchWidth, nIss, isFp = true))
  val oooWindow  = Module(new IssueUnitCollapsing(fpConvIssueParam.get, numWakeupPorts))

  val fifos = Seq(rdFifo, ardFifo, ldTailFifo)

  // Broadcast common control/wakeup signals
  for (f <- fifos) {
    f.io.wakeup_ports   := io.wakeup_ports
    f.io.busy           := fiforder_fp_busy
    f.io.brupdate       := io.brupdate
    f.io.flush_pipeline := io.flush_pipeline
  }

  oooWindow.io.wakeup_ports     := io.wakeup_ports
  oooWindow.io.pred_wakeup_port := io.pred_wakeup_port
  oooWindow.io.spec_ld_wakeup   := io.spec_ld_wakeup
  oooWindow.io.ld_miss          := io.ld_miss
  oooWindow.io.brupdate         := io.brupdate
  oooWindow.io.flush_pipeline   := io.flush_pipeline
  oooWindow.io.tsc_reg          := io.tsc_reg

  // 1. Dispatch Steering & Backpressure
  // BOOM already stalls in order: slot w fires only when every older slot fires.
  // Ready here is only this uop's own queue. A full LDTail FIFO no longer marks
  // an R@D slot, or an integer slot, not-ready. The free-slot check counts how
  // many earlier uops in the group target the same queue, so a prefix cannot
  // enqueue more uops than the queue advertised last cycle.
  require(dispatchWidth == coreWidth)
  val disValids = VecInit(fiforder_dis_valids.asBools)
  val rdReady = if (fpRdDepth > 0)     rdFifo.io.dis_ready     else VecInit(Seq.fill(dispatchWidth)(true.B))
  val arReady = if (fpArdDepth > 0)    ardFifo.io.dis_ready    else VecInit(Seq.fill(dispatchWidth)(true.B))
  val ldReady = if (fpLdTailDepth > 0) ldTailFifo.io.dis_ready else VecInit(Seq.fill(dispatchWidth)(true.B))
  val ooReady = VecInit(oooWindow.io.dis_uops.map(_.ready))

  def nthReady(ready: Vec[Bool], n: UInt): Bool =
    MuxLookup(n, false.B)((0 until dispatchWidth).map(i => i.U -> ready(i)))

  val ownHasRoom    = Wire(Vec(dispatchWidth, Bool()))
  val ownFifoBlocks = Wire(Vec(dispatchWidth, Bool()))
  val convCanTake   = Wire(Vec(dispatchWidth, Bool()))
  val fellBack      = Wire(Vec(dispatchWidth, Bool()))

  for (w <- 0 until dispatchWidth) {
    val u = io.dis_uops(w)
    val is_rd     = (fpRdDepth > 0).B     && (u.bits.fClass === FIFOClass.R_AT_D)
    val is_ard    = (fpArdDepth > 0).B    && (u.bits.fClass === FIFOClass.AR_AT_D)
    val is_ldtail = (fpLdTailDepth > 0).B && (u.bits.fClass === FIFOClass.LD_TAIL)
    val is_ooo    = !is_rd && !is_ard && !is_ldtail
    val fpSlot = disValids(w) && (u.bits.iq_type & IQT_FP) =/= 0.U

    def earlier(pred: MicroOp => Bool): UInt =
      if (w == 0) 0.U
      else PopCount((0 until w).map { i =>
        val p = io.dis_uops(i)
        disValids(i) && (p.bits.iq_type & IQT_FP) =/= 0.U && pred(p.bits)
      })
    val earlierSame = earlier(_.fClass === u.bits.fClass)
    // Spills take a conventional entry too. dis_ready is the registered free
    // count from last cycle (708854c3); this index keeps the group inside it.
    val earlierConv = if (w == 0) 0.U else PopCount((0 until w).map { i =>
      val p = io.dis_uops(i)
      disValids(i) && (p.bits.iq_type & IQT_FP) =/= 0.U &&
        (p.bits.fClass === FIFOClass.OOO || fellBack(i))
    })
    // Conventional room counts earlier OOO uops and earlier spills. A spill
    // ahead of an OOO uop has to consume one of the free entries too.
    val convRoom = nthReady(ooReady, earlierConv)
    val own = Mux(is_rd,  nthReady(rdReady, earlierSame),
              Mux(is_ard, nthReady(arReady, earlierSame),
              Mux(is_ldtail, nthReady(ldReady, earlierSame),
                             convRoom)))
    val fifoClass = is_rd || is_ard || is_ldtail
    val spill = fifoOrder.fpFallbackToConv.B && fpSlot && fifoClass && !own && convRoom
    fellBack(w) := spill

    rdFifo.io.enq_uops(w).valid     := u.valid && is_rd && !spill
    rdFifo.io.enq_uops(w).bits      := u.bits

    ardFifo.io.enq_uops(w).valid    := u.valid && is_ard && !spill
    ardFifo.io.enq_uops(w).bits     := u.bits

    ldTailFifo.io.enq_uops(w).valid := u.valid && is_ldtail && !spill
    ldTailFifo.io.enq_uops(w).bits  := u.bits

    oooWindow.io.dis_uops(w).valid  := u.valid && (is_ooo || spill)
    oooWindow.io.dis_uops(w).bits   := u.bits

    // A slot that does not enter an FP queue must not block dispatch.
    // A spill is ready: it takes a conventional slot instead of its FIFO.
    io.dis_uops(w).ready := !fpSlot || own || spill
    ownHasRoom(w)    := own
    ownFifoBlocks(w) := fpSlot && fifoClass && !own
    convCanTake(w)   := convRoom
  }
  fiforder_fell_back := fellBack

  // 2. FP Issue Port Arbitration
  // Priority: R@D, then AR@D, then LDTail, then the conventional window.
  // Each FIFO walks from its head and stops at the first entry it cannot
  // issue, so a not-ready head blocks every younger entry in that FIFO.
  // One FIFO may take several ports, but never more than nIss, and the
  // total number of ports stays at the baseline FP issue width.

  for (w <- 0 until issueWidth) {
    io.iss_valids(w) := false.B
    io.iss_uops(w)   := NullMicroOp()
  }

  var portFree = VecInit(Seq.fill(issueWidth)(true.B))
  def issuePrefix(f: FIFOrderFifoQueue): Unit = {
    val blocked = Wire(Vec(nIss + 1, Bool()))
    blocked(0) := false.B
    val grants = Wire(Vec(nIss, Bool()))
    var free = portFree
    for (i <- 0 until nIss) {
      val uop = f.io.iss_uop(i)
      val matches = VecInit((0 until issueWidth).map { w =>
        free(w) && ((uop.fu_code & io.fu_types(w)) =/= 0.U)
      })
      val sel = PriorityEncoderOH(matches)
      val any = matches.asUInt.orR
      val can = f.io.iss_valid(i) && f.io.iss_ready(i) && any && !blocked(i)
      grants(i) := can
      blocked(i + 1) := blocked(i) || !can
      for (w <- 0 until issueWidth) {
        when (can && sel(w)) {
          io.iss_valids(w) := true.B
          io.iss_uops(w)   := uop
        }
      }
      free = VecInit((0 until issueWidth).map(w => free(w) && !(can && sel(w))))
    }
    f.io.iss_grant := grants
    portFree = free
  }
  issuePrefix(rdFifo)
  issuePrefix(ardFifo)
  issuePrefix(ldTailFifo)

  // Ports a FIFO claimed are hidden from the conventional window.
  for (w <- 0 until issueWidth) {
    oooWindow.io.fu_types(w) := Mux(portFree(w), io.fu_types(w), 0.U)
    when (portFree(w) && oooWindow.io.iss_valids(w)) {
      io.iss_valids(w) := true.B
      io.iss_uops(w)   := oooWindow.io.iss_uops(w)
    }
  }

  io.event_empty := rdFifo.io.empty && ardFifo.io.empty && ldTailFifo.io.empty && oooWindow.io.event_empty

  // Dispatch-fire is the only valid the issue port sees. disValids is the
  // pre-stall mask, so a full FIFO can be counted while the uop waits.
  val cntOoo  = RegInit(0.U(32.W))
  val cntRd   = RegInit(0.U(32.W))
  val cntAr   = RegInit(0.U(32.W))
  val cntLd   = RegInit(0.U(32.W))
  val stallRd = RegInit(0.U(32.W))
  val stallAr = RegInit(0.U(32.W))
  val stallLd = RegInit(0.U(32.W))
  val maxRd   = RegInit(0.U(rdFifo.io.occupancy.getWidth.W))
  val maxAr   = RegInit(0.U(ardFifo.io.occupancy.getWidth.W))
  val maxLd   = RegInit(0.U(ldTailFifo.io.occupancy.getWidth.W))
  // Cycles the conventional window told dispatch it had no free entry.
  val convFull = RegInit(0.U(32.W))
  // Stalled FP uops whose own queue had room, behind an older uop whose FIFO did not.
  val splitGroups = RegInit(0.U(32.W))
  val splitUops   = RegInit(0.U(32.W))
  // Cycles the oldest waiting uop is blocked by its own FIFO while the conventional window has room.
  val fallbackCycles = RegInit(0.U(32.W))
  // Uops that actually enqueued into the conventional window because their FIFO was full.
  val fallbackUops = RegInit(0.U(32.W))

  // One assignment per counter. A when-loop of `cnt := cnt + 1` is last-connect,
  // so a dispatch group of four uops used to increment by one.
  cntRd  := cntRd  + rdFifo.io.enq_count
  cntAr  := cntAr  + ardFifo.io.enq_count
  cntLd  := cntLd  + ldTailFifo.io.enq_count
  cntOoo := cntOoo + PopCount((0 until dispatchWidth).map { w =>
    oooWindow.io.dis_uops(w).valid
  })

  def classStall(cls: UInt): UInt = PopCount((0 until dispatchWidth).map { w =>
    val u = io.dis_uops(w)
    val fpUop = (u.bits.iq_type & IQT_FP) =/= 0.U && u.bits.uopc =/= uopSTA
    disValids(w) && !u.valid && fpUop && u.bits.fClass === cls && !ownHasRoom(w)
  })
  stallRd := stallRd + classStall(FIFOClass.R_AT_D)
  stallAr := stallAr + classStall(FIFOClass.AR_AT_D)
  stallLd := stallLd + classStall(FIFOClass.LD_TAIL)

  convFull := convFull + !ooReady(0)

  val splitHit = VecInit((0 until dispatchWidth).map { w =>
    val u = io.dis_uops(w)
    val fpUop = (u.bits.iq_type & IQT_FP) =/= 0.U && u.bits.uopc =/= uopSTA
    val olderFifoBlock = if (w == 0) false.B else (0 until w).map(ownFifoBlocks(_)).reduce(_ || _)
    disValids(w) && !u.valid && fpUop && ownHasRoom(w) && olderFifoBlock
  })
  splitUops := splitUops + PopCount(splitHit)
  splitGroups := splitGroups + splitHit.asUInt.orR

  val fallbackHit = VecInit((0 until dispatchWidth).map { w =>
    val olderWaiting = if (w == 0) false.B else (0 until w).map { i =>
      disValids(i) && !io.dis_uops(i).valid
    }.reduce(_ || _)
    !olderWaiting && ownFifoBlocks(w) && convCanTake(w)
  })
  fallbackCycles := fallbackCycles + fallbackHit.asUInt.orR
  fallbackUops := fallbackUops + PopCount((0 until dispatchWidth).map { w =>
    io.dis_uops(w).valid && fellBack(w)
  })

  when (rdFifo.io.occupancy > maxRd) { maxRd := rdFifo.io.occupancy }
  when (ardFifo.io.occupancy > maxAr) { maxAr := ardFifo.io.occupancy }
  when (ldTailFifo.io.occupancy > maxLd) { maxLd := ldTailFifo.io.occupancy }

  val seen = RegInit(VecInit(false.B, false.B, false.B))
  when (rdFifo.io.occupancy =/= 0.U && !seen(0)) {
    seen(0) := true.B
    printf("FIFOrder FP R@D FIFO nonempty\n")
  }
  when (ardFifo.io.occupancy =/= 0.U && !seen(1)) {
    seen(1) := true.B
    printf("FIFOrder FP AR@D FIFO nonempty\n")
  }
  when (ldTailFifo.io.occupancy =/= 0.U && !seen(2)) {
    seen(2) := true.B
    printf("FIFOrder FP LDTail FIFO nonempty\n")
  }

  val cycle = RegInit(0.U(13.W))
  cycle := cycle + 1.U
  val dispatched = cntOoo + cntRd + cntAr + cntLd
  val lastPrint = RegInit(0.U(32.W))
  val busy = io.dis_uops.map(_.valid).reduce(_ || _) || !io.event_empty
  val idle = RegInit(0.U(8.W))
  when (busy) { idle := 0.U } .otherwise { idle := Mux(idle === 255.U, idle, idle + 1.U) }

  val doPrint = (cycle === 4095.U && dispatched =/= 0.U) || (idle === 64.U && dispatched =/= lastPrint)
  when (doPrint) {
    lastPrint := dispatched
    printf(p"FIFOrder FP counts OOO=$cntOoo RD=$cntRd AR=$cntAr LD=$cntLd stalls RD=$stallRd AR=$stallAr LD=$stallLd max RD=$maxRd AR=$maxAr LD=$maxLd convFull=$convFull splitGroups=$splitGroups splitUops=$splitUops fallback=$fallbackCycles fallbackUops=$fallbackUops\n")
  }
}
