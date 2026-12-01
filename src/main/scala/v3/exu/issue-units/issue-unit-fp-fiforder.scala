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

  // Paper window is fifoIssueWidth (3). Clamped to the baseline FP issue width.
  val nIss = fpFifoIssueWidth
  val rdFifo     = Module(new FIFOrderFifoQueue(fpRdDepth, maxPregSz,     numWakeupPorts, dispatchWidth, nIss))
  val ardFifo    = Module(new FIFOrderFifoQueue(fpArdDepth, maxPregSz,    numWakeupPorts, dispatchWidth, nIss))
  val ldTailFifo = Module(new FIFOrderFifoQueue(fpLdTailDepth, maxPregSz, numWakeupPorts, dispatchWidth, nIss))
  val oooWindow  = Module(new IssueUnitCollapsing(fpConvIssueParam.get, numWakeupPorts))

  val fifos = Seq(rdFifo, ardFifo, ldTailFifo)

  // Broadcast common control/wakeup signals
  for (f <- fifos) {
    f.io.wakeup_ports   := io.wakeup_ports
    f.io.fp_busy        := fiforder_fp_busy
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
  // Conservative ready: require space in every enabled sub-queue for slot w
  // (matches BOOM's 1-cycle registered dispatch readiness model).

  for (w <- 0 until dispatchWidth) {
    val u = io.dis_uops(w)
    val is_rd     = (fpRdDepth > 0).B     && (u.bits.fClass === FIFOClass.R_AT_D)
    val is_ard    = (fpArdDepth > 0).B    && (u.bits.fClass === FIFOClass.AR_AT_D)
    val is_ldtail = (fpLdTailDepth > 0).B && (u.bits.fClass === FIFOClass.LD_TAIL)
    val is_ooo    = !is_rd && !is_ard && !is_ldtail

    rdFifo.io.enq_uops(w).valid     := u.valid && is_rd
    rdFifo.io.enq_uops(w).bits      := u.bits

    ardFifo.io.enq_uops(w).valid    := u.valid && is_ard
    ardFifo.io.enq_uops(w).bits     := u.bits

    ldTailFifo.io.enq_uops(w).valid := u.valid && is_ldtail
    ldTailFifo.io.enq_uops(w).bits  := u.bits

    oooWindow.io.dis_uops(w).valid  := u.valid && is_ooo
    oooWindow.io.dis_uops(w).bits   := u.bits

    val rd_ok     = if (fpRdDepth > 0)     rdFifo.io.dis_ready(w)     else true.B
    val ard_ok    = if (fpArdDepth > 0)    ardFifo.io.dis_ready(w)    else true.B
    val ldtail_ok = if (fpLdTailDepth > 0) ldTailFifo.io.dis_ready(w) else true.B

    io.dis_uops(w).ready := rd_ok && ard_ok && ldtail_ok && oooWindow.io.dis_uops(w).ready
  }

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

  // Dispatch-fire is the only valid the issue port sees. The core forwards the
  // pre-stall dispatch valids so a full FIFO can be counted while the uop waits.
  require(dispatchWidth == coreWidth)
  val disValids = VecInit(fiforder_dis_valids.asBools)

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
  // Dispatch groups held up because one queue was full while another uop in the
  // group targeted a queue that had room. The ready signal is the AND of every queue.
  val splitGroups = RegInit(0.U(32.W))
  val splitUops   = RegInit(0.U(32.W))

  // One assignment per counter. A when-loop of `cnt := cnt + 1` is last-connect,
  // so a dispatch group of four uops used to increment by one.
  cntRd  := cntRd  + rdFifo.io.enq_count
  cntAr  := cntAr  + ardFifo.io.enq_count
  cntLd  := cntLd  + ldTailFifo.io.enq_count
  cntOoo := cntOoo + PopCount((0 until dispatchWidth).map { w =>
    oooWindow.io.dis_uops(w).valid
  })

  def classStall(cls: UInt, ready: Vec[Bool]): UInt = PopCount((0 until dispatchWidth).map { w =>
    val u = io.dis_uops(w)
    val fpUop = (u.bits.iq_type & IQT_FP) =/= 0.U && u.bits.uopc =/= uopSTA
    disValids(w) && !u.valid && fpUop && u.bits.fClass === cls && !ready(w)
  })
  stallRd := stallRd + classStall(FIFOClass.R_AT_D, rdFifo.io.dis_ready)
  stallAr := stallAr + classStall(FIFOClass.AR_AT_D, ardFifo.io.dis_ready)
  stallLd := stallLd + classStall(FIFOClass.LD_TAIL, ldTailFifo.io.dis_ready)

  val rdReady = if (fpRdDepth > 0)     rdFifo.io.dis_ready          else VecInit(Seq.fill(dispatchWidth)(true.B))
  val arReady = if (fpArdDepth > 0)    ardFifo.io.dis_ready         else VecInit(Seq.fill(dispatchWidth)(true.B))
  val ldReady = if (fpLdTailDepth > 0) ldTailFifo.io.dis_ready      else VecInit(Seq.fill(dispatchWidth)(true.B))
  val ooReady = oooWindow.io.dis_uops.map(_.ready)
  convFull := convFull + !ooReady(0)

  // Slot w can enter its own queue, but the AND of every queue is false because some other queue is full.
  val splitHit = VecInit((0 until dispatchWidth).map { w =>
    val u = io.dis_uops(w)
    val fpUop = (u.bits.iq_type & IQT_FP) =/= 0.U && u.bits.uopc =/= uopSTA
    val cls = u.bits.fClass
    val own = Mux(cls === FIFOClass.R_AT_D, rdReady(w),
              Mux(cls === FIFOClass.AR_AT_D, arReady(w),
              Mux(cls === FIFOClass.LD_TAIL, ldReady(w), ooReady(w))))
    val otherFull = Mux(cls === FIFOClass.R_AT_D, !arReady(w) || !ldReady(w) || !ooReady(w),
                    Mux(cls === FIFOClass.AR_AT_D, !rdReady(w) || !ldReady(w) || !ooReady(w),
                    Mux(cls === FIFOClass.LD_TAIL, !rdReady(w) || !arReady(w) || !ooReady(w),
                        !rdReady(w) || !arReady(w) || !ldReady(w))))
    disValids(w) && !u.valid && fpUop && own && otherFull
  })
  splitUops := splitUops + PopCount(splitHit)
  splitGroups := splitGroups + splitHit.asUInt.orR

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
    printf(p"FIFOrder FP counts OOO=$cntOoo RD=$cntRd AR=$cntAr LD=$cntLd stalls RD=$stallRd AR=$stallAr LD=$stallLd max RD=$maxRd AR=$maxAr LD=$maxLd convFull=$convFull splitGroups=$splitGroups splitUops=$splitUops\n")
  }
}
