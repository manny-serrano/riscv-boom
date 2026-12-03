package boom.v3.exu

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.Parameters

import boom.v3.common._
import boom.v3.exu.FUConstants._

/**
 * INT FIFOrder Issue Unit. Mirrors IssueUnitFpFIFOrder for the integer queue.
 * Splits the baseline INT issue window into:
 *   1. R@D FIFO    (FIFOClass.R_AT_D)  - all operands ready at dispatch
 *   2. AR@D FIFO   (FIFOClass.AR_AT_D) - every busy operand is produced by a FIFO uop
 *   3. LDTail FIFO (FIFOClass.LD_TAIL) - a busy operand is produced by a load
 *   4. Conventional OoO window (intConvIssueParam) - everything else
 * R@D + AR@D + LDTail + conventional = baseline INT entries (MegaBoom: 40).
 *
 * Speculation policy (see issue-slot.scala):
 *  - The FIFOs do not take spec_ld_wakeup. Their ready bits come only from the
 *    wakeup ports and the INT rename busy table, which are never speculative,
 *    so a FIFO uop is never poisoned and ld_miss never applies to it. A load
 *    consumer in a FIFO therefore issues one cycle later than it would from the
 *    conventional window.
 *  - Poison bits are cleared on enqueue, as IssueUnit does for its slots. The
 *    core squashes an issued uop on ld_miss when its poison bit is set; a stale
 *    bit would squash a uop the FIFO has already dequeued.
 *  - SFB-shadow uops wait on a predicate the FIFOs do not track. The classifier
 *    keeps them OOO, so only the conventional window sees pred_wakeup_port.
 *
 * Fallback (intFallbackToConv, off by default, mirrors fpFallbackToConv): a uop
 * whose own FIFO is full enqueues in the conventional window when it has room,
 * instead of stalling dispatch. fiforder_fell_back tells the core, which records
 * the spilled uop as not FIFO-resident so its consumers classify OOO.
 */
class IssueUnitIntFIFOrder(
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
  // Real ports, not BoringUtils. INT rename busy table and the pre-stall dispatch mask.
  val fiforder_int_busy   = IO(Input(UInt(numIntPhysRegs.W)))
  val fiforder_dis_valids = IO(Input(UInt(dispatchWidth.W)))
  // Uops steered into the conventional window because their FIFO was full.
  val fiforder_fell_back  = IO(Output(Vec(dispatchWidth, Bool())))

  // min(intFifoIssueWidth, INT issue width). MegaBoom: 3.
  val nIss = intFifoIssueWidth
  val rdFifo     = Module(new FIFOrderFifoQueue(intRdDepth,     maxPregSz, numWakeupPorts, dispatchWidth, nIss, isFp = false))
  val ardFifo    = Module(new FIFOrderFifoQueue(intArdDepth,    maxPregSz, numWakeupPorts, dispatchWidth, nIss, isFp = false))
  val ldTailFifo = Module(new FIFOrderFifoQueue(intLdTailDepth, maxPregSz, numWakeupPorts, dispatchWidth, nIss, isFp = false))
  val oooWindow  = Module(new IssueUnitCollapsing(intConvIssueParam, numWakeupPorts))
  rdFifo.suggestName("int_rd_fifo")
  ardFifo.suggestName("int_ard_fifo")
  ldTailFifo.suggestName("int_ldtail_fifo")
  oooWindow.suggestName("int_conv_window")

  val fifos = Seq(rdFifo, ardFifo, ldTailFifo)

  for (f <- fifos) {
    f.io.wakeup_ports   := io.wakeup_ports
    f.io.busy           := fiforder_int_busy
    f.io.brupdate       := io.brupdate
    f.io.flush_pipeline := io.flush_pipeline
  }

  // Only the conventional window takes the speculative and predicate ports.
  oooWindow.io.wakeup_ports     := io.wakeup_ports
  oooWindow.io.pred_wakeup_port := io.pred_wakeup_port
  oooWindow.io.spec_ld_wakeup   := io.spec_ld_wakeup
  oooWindow.io.ld_miss          := io.ld_miss
  oooWindow.io.brupdate         := io.brupdate
  oooWindow.io.flush_pipeline   := io.flush_pipeline
  oooWindow.io.tsc_reg          := io.tsc_reg

  //-------------------------------------------------------------
  // 1. Dispatch steering and per-slot readiness
  //
  // The core dispatches an in-order prefix: slot w fires only if every older
  // slot fires. Slot w here is ready when it is not an INT uop, or when its own
  // queue has room after the earlier INT uops of this group that target the
  // same queue. dis_ready(k) of a FIFO means "more than k free entries", from
  // a count that already includes last cycle's enqueues.

  require(dispatchWidth == coreWidth)
  val disValids = VecInit(fiforder_dis_valids.asBools)
  val allReady = VecInit(Seq.fill(dispatchWidth)(true.B))
  val rdReady = if (intRdDepth > 0)     rdFifo.io.dis_ready     else allReady
  val arReady = if (intArdDepth > 0)    ardFifo.io.dis_ready    else allReady
  val ldReady = if (intLdTailDepth > 0) ldTailFifo.io.dis_ready else allReady
  val ooReady = VecInit(oooWindow.io.dis_uops.map(_.ready))

  def nthReady(ready: Vec[Bool], n: UInt): Bool =
    MuxLookup(n, false.B)((0 until dispatchWidth).map(i => i.U -> ready(i)))

  // Which queue a uop lands in. A class whose FIFO has depth 0 goes to the window.
  def isRd(u: MicroOp): Bool  = (intRdDepth > 0).B     && u.fClass === FIFOClass.R_AT_D
  def isArd(u: MicroOp): Bool = (intArdDepth > 0).B    && u.fClass === FIFOClass.AR_AT_D
  def isLd(u: MicroOp): Bool  = (intLdTailDepth > 0).B && u.fClass === FIFOClass.LD_TAIL
  def isOoo(u: MicroOp): Bool = !isRd(u) && !isArd(u) && !isLd(u)
  def intUop(u: MicroOp): Bool = (u.iq_type & IQT_INT) =/= 0.U

  val ownHasRoom = Wire(Vec(dispatchWidth, Bool()))
  val fellBack   = Wire(Vec(dispatchWidth, Bool()))

  for (w <- 0 until dispatchWidth) {
    val u = io.dis_uops(w)
    val intSlot = disValids(w) && intUop(u.bits)

    def earlier(pred: MicroOp => Bool): UInt =
      if (w == 0) 0.U
      else PopCount((0 until w).map { i =>
        val q = io.dis_uops(i).bits
        disValids(i) && intUop(q) && pred(q)
      })

    // Window room counts earlier OOO uops and earlier spills: a spill ahead of
    // this uop takes one of the window's advertised free entries too.
    val earlierConv = if (w == 0) 0.U else PopCount((0 until w).map { i =>
      val q = io.dis_uops(i).bits
      disValids(i) && intUop(q) && (isOoo(q) || fellBack(i))
    })
    val convRoom = nthReady(ooReady, earlierConv)
    val fifoClass = !isOoo(u.bits)
    val own = Mux(isRd(u.bits),  nthReady(rdReady, earlier(isRd)),
              Mux(isArd(u.bits), nthReady(arReady, earlier(isArd)),
              Mux(isLd(u.bits),  nthReady(ldReady, earlier(isLd)),
                                 convRoom)))
    val spill = fifoOrder.intFallbackToConv.B && intSlot && fifoClass && !own && convRoom
    fellBack(w)   := spill
    ownHasRoom(w) := own
    // A spill is ready: it takes a window entry instead of its FIFO entry.
    io.dis_uops(w).ready := !intSlot || own || spill

    // The FIFO copy gets the fixups IssueUnit applies to INT dispatch uops.
    val fifoUop = WireInit(u.bits)
    fifoUop.iw_p1_poisoned := false.B
    fifoUop.iw_p2_poisoned := false.B
    fifoUop.iw_state       := s_valid_1
    fifoUop.prs3_busy      := false.B

    // u.valid is the dispatcher's fire for this queue, so these are exactly
    // the uops that enqueue this cycle.
    rdFifo.io.enq_uops(w).valid     := u.valid && isRd(u.bits) && !spill
    rdFifo.io.enq_uops(w).bits      := fifoUop
    ardFifo.io.enq_uops(w).valid    := u.valid && isArd(u.bits) && !spill
    ardFifo.io.enq_uops(w).bits     := fifoUop
    ldTailFifo.io.enq_uops(w).valid := u.valid && isLd(u.bits) && !spill
    ldTailFifo.io.enq_uops(w).bits  := fifoUop
    oooWindow.io.dis_uops(w).valid  := u.valid && (isOoo(u.bits) || spill)
    oooWindow.io.dis_uops(w).bits   := u.bits

    val toFifo = u.valid && fifoClass && !spill
    assert(!(u.valid && !own && !spill), "FIFOrder INT: uop dispatched into a queue that advertised no room")
    assert(!(toFifo && (u.bits.uopc === uopSTA || u.bits.uopc === uopAMO_AG)),
      "FIFOrder INT: two-state address-generation uop steered into a FIFO")
    assert(!(toFifo && (u.bits.is_sfb_shadow || u.bits.ppred_busy)),
      "FIFOrder INT: predicated uop steered into a FIFO")
  }
  fiforder_fell_back := fellBack

  //-------------------------------------------------------------
  // 2. INT issue port arbitration
  // Priority: R@D, then AR@D, then LDTail, then the conventional window.
  // Each FIFO walks from its head and stops at the first entry it cannot
  // issue (not ready, or no free compatible port), so a blocked head blocks
  // every younger entry in that FIFO. One FIFO takes at most nIss ports, and
  // the total stays at the baseline INT issue width.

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
      val can = f.io.iss_valid(i) && f.io.iss_ready(i) && matches.asUInt.orR && !blocked(i)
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

  //-------------------------------------------------------------
  // 3. Statistics. Every counter adds a PopCount of uops that actually
  // enqueued (or stalled) this cycle, in one assignment.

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
  val convFull = RegInit(0.U(32.W))
  // Ports used per cycle, split by source, to see who feeds the ALUs.
  val issFifo = RegInit(0.U(32.W))
  val issConv = RegInit(0.U(32.W))
  // Uops that actually enqueued in the window because their FIFO was full.
  val fallbackUops = RegInit(0.U(32.W))
  fallbackUops := fallbackUops + PopCount((0 until dispatchWidth).map(w => io.dis_uops(w).valid && fellBack(w)))

  cntRd  := cntRd  + rdFifo.io.enq_count
  cntAr  := cntAr  + ardFifo.io.enq_count
  cntLd  := cntLd  + ldTailFifo.io.enq_count
  cntOoo := cntOoo + PopCount(oooWindow.io.dis_uops.map(_.valid))

  // Uops that wanted to dispatch, did not, and whose own FIFO had no room.
  def classStall(sel: MicroOp => Bool): UInt = PopCount((0 until dispatchWidth).map { w =>
    val u = io.dis_uops(w)
    disValids(w) && !u.valid && intUop(u.bits) && sel(u.bits) && !ownHasRoom(w)
  })
  stallRd := stallRd + classStall(isRd)
  stallAr := stallAr + classStall(isArd)
  stallLd := stallLd + classStall(isLd)
  convFull := convFull + !ooReady(0)

  issFifo := issFifo + PopCount(portFree.map(!_))
  issConv := issConv + PopCount((0 until issueWidth).map(w => portFree(w) && oooWindow.io.iss_valids(w)))

  when (rdFifo.io.occupancy > maxRd) { maxRd := rdFifo.io.occupancy }
  when (ardFifo.io.occupancy > maxAr) { maxAr := ardFifo.io.occupancy }
  when (ldTailFifo.io.occupancy > maxLd) { maxLd := ldTailFifo.io.occupancy }

  val seen = RegInit(VecInit(false.B, false.B, false.B))
  when (rdFifo.io.occupancy =/= 0.U && !seen(0)) {
    seen(0) := true.B
    printf("FIFOrder INT R@D FIFO nonempty\n")
  }
  when (ardFifo.io.occupancy =/= 0.U && !seen(1)) {
    seen(1) := true.B
    printf("FIFOrder INT AR@D FIFO nonempty\n")
  }
  when (ldTailFifo.io.occupancy =/= 0.U && !seen(2)) {
    seen(2) := true.B
    printf("FIFOrder INT LDTail FIFO nonempty\n")
  }

  // Same print cadence as the FP unit: every 8192 cycles while active, and once
  // after 64 idle cycles when the totals changed.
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
    printf(p"FIFOrder INT counts OOO=$cntOoo RD=$cntRd AR=$cntAr LD=$cntLd stalls RD=$stallRd AR=$stallAr LD=$stallLd max RD=$maxRd AR=$maxAr LD=$maxLd convFull=$convFull issFifo=$issFifo issConv=$issConv fallbackUops=$fallbackUops\n")
  }
}
