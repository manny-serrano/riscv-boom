package boom.v3.exu

import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils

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

  
  val rdFifo     = Module(new FIFOrderFifoQueue(fpRdDepth, maxPregSz,     numWakeupPorts, dispatchWidth))
  val ardFifo    = Module(new FIFOrderFifoQueue(fpArdDepth, maxPregSz,    numWakeupPorts, dispatchWidth))
  val ldTailFifo = Module(new FIFOrderFifoQueue(fpLdTailDepth, maxPregSz, numWakeupPorts, dispatchWidth))
  val oooWindow  = Module(new IssueUnitCollapsing(fpConvIssueParam.get, numWakeupPorts))

  val fifos = Seq(rdFifo, ardFifo, ldTailFifo)

  // Same bits the FP rename busy table already keeps. No second copy to flush.
  val fpBusy = Wire(UInt(numFpPhysRegs.W))
  BoringUtils.addSink(fpBusy, "fiforderFpBusy", disableDedup = true)

  // Broadcast common control/wakeup signals
  for (f <- fifos) {
    f.io.wakeup_ports   := io.wakeup_ports
    f.io.fp_busy        := fpBusy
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
  oooWindow.io.fu_types         := io.fu_types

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
  // Priority order per issue port w:
  //   1) R@D head  ->  2) AR@D head  ->  3) LDTail head  ->  4) Conventional OoO window
  // Note: oooWindow already selects up to issueWidth compatible uops across ports 0..issueWidth-1.
  // If a FIFO head claims port w, we mask fu_types(w) to 0 for oooWindow so oooWindow
  // does not double-issue onto port w.

  for (w <- 0 until issueWidth) {
    io.iss_valids(w) := false.B
    io.iss_uops(w)   := NullMicroOp()
  }

  val fifo_heads = Seq(rdFifo.io, ardFifo.io, ldTailFifo.io)
  val fifo_granted = WireInit(VecInit(Seq.fill(fifo_heads.length)(false.B)))
  val port_taken   = Array.fill(issueWidth)(false.B)

  for (fIdx <- fifo_heads.indices) {
    val f = fifo_heads(fIdx)
    var issued_this_fifo = false.B

    for (w <- 0 until issueWidth) {
      val can_allocate = (f.head_uop.fu_code & io.fu_types(w)) =/= 0.U
      when (f.head_ready && !issued_this_fifo && can_allocate && !port_taken(w)) {
        fifo_granted(fIdx) := true.B
        io.iss_valids(w)   := true.B
        io.iss_uops(w)     := f.head_uop
      }
      val was_taken = port_taken(w)
      port_taken(w)    = (f.head_ready && !issued_this_fifo && can_allocate) || port_taken(w)
      issued_this_fifo = (f.head_ready && can_allocate && !was_taken) || issued_this_fifo
    }

    f.head_grant := fifo_granted(fIdx)
  }

  // Mask out ports claimed by FIFO heads when feeding fu_types into the conventional OoO window
  for (w <- 0 until issueWidth) {
    oooWindow.io.fu_types(w) := Mux(port_taken(w), 0.U, io.fu_types(w))
    when (!port_taken(w) && oooWindow.io.iss_valids(w)) {
      io.iss_valids(w) := true.B
      io.iss_uops(w)   := oooWindow.io.iss_uops(w)
    }
  }

  io.event_empty := rdFifo.io.empty && ardFifo.io.empty && ldTailFifo.io.empty && oooWindow.io.event_empty

  // Dispatch-fire is the only valid the issue port sees. The core bores the
  // pre-stall dispatch valids so a full FIFO can be counted while the uop waits.
  require(dispatchWidth == coreWidth)
  val disValidsU = Wire(UInt(dispatchWidth.W))
  BoringUtils.addSink(disValidsU, "fiforderFpDisValids", disableDedup = true)
  val disValids = VecInit(disValidsU.asBools)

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

  for (w <- 0 until dispatchWidth) {
    val u = io.dis_uops(w)
    val fpUop = (u.bits.iq_type & IQT_FP) =/= 0.U && u.bits.uopc =/= uopSTA
    val isRd  = fpUop && u.bits.fClass === FIFOClass.R_AT_D
    val isAr  = fpUop && u.bits.fClass === FIFOClass.AR_AT_D
    val isLd  = fpUop && u.bits.fClass === FIFOClass.LD_TAIL
    when (u.valid && isRd) { cntRd := cntRd + 1.U }
    when (u.valid && isAr) { cntAr := cntAr + 1.U }
    when (u.valid && isLd) { cntLd := cntLd + 1.U }
    when (u.valid && !isRd && !isAr && !isLd) { cntOoo := cntOoo + 1.U }
    when (disValids(w) && !u.valid && isRd && !rdFifo.io.dis_ready(w)) { stallRd := stallRd + 1.U }
    when (disValids(w) && !u.valid && isAr && !ardFifo.io.dis_ready(w)) { stallAr := stallAr + 1.U }
    when (disValids(w) && !u.valid && isLd && !ldTailFifo.io.dis_ready(w)) { stallLd := stallLd + 1.U }
  }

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
    printf(p"FIFOrder FP counts OOO=$cntOoo RD=$cntRd AR=$cntAr LD=$cntLd stalls RD=$stallRd AR=$stallAr LD=$stallLd max RD=$maxRd AR=$maxAr LD=$maxLd\n")
  }
}
