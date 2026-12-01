package boom.v3.exu

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.Parameters

import boom.v3.common._
import boom.v3.util.{IsKilledByBranch, UpdateBrMask}

class FIFOrderFifoIO(
  val depth: Int,
  val pregSz: Int,
  val numWakeupPorts: Int,
  val dispatchWidth: Int)
  (implicit p: Parameters) extends BoomBundle
{
  val enq_uops       = Input(Vec(dispatchWidth, Valid(new MicroOp())))
  val wakeup_ports   = Input(Vec(numWakeupPorts, Valid(new IqWakeup(pregSz))))
  // FP rename busy table. Bit set means that physical register has not written back.
  val fp_busy        = Input(UInt(numFpPhysRegs.W))
  val brupdate       = Input(new BrUpdateInfo())
  val flush_pipeline = Input(Bool())

  // Head-of-line issue interface (index 0)
  val head_valid     = Output(Bool())
  val head_ready     = Output(Bool())
  val head_uop       = Output(new MicroOp())
  val head_grant     = Input(Bool())

  // Registered dispatch readiness for up to dispatchWidth simultaneous enqueues
  val dis_ready      = Output(Vec(dispatchWidth, Bool()))
  val empty          = Output(Bool())
  val occupancy      = Output(UInt(math.max(log2Ceil(depth + 1), 1).W))
  // Uops that pass the kill/flush filter and are presented to the packer this cycle.
  val enq_count      = Output(UInt(log2Ceil(dispatchWidth + 1).W))
}

/**
 * Collapsing FIFO queue for FIFOrder scheduling.
 * Enforces strict head-of-line (index 0) issue while compacting mid-queue
 * branch-squashed entries so dead bubbles never block the head.
 * Supports 3-source FP operands (prs1, prs2, prs3 gated by frs3_en).
 */
class FIFOrderFifoQueue(
  val depth: Int,
  val pregSz: Int,
  val numWakeupPorts: Int,
  val dispatchWidth: Int)
  (implicit p: Parameters)
  extends BoomModule
{
  val io = IO(new FIFOrderFifoIO(depth, pregSz, numWakeupPorts, dispatchWidth))

  if (depth == 0) {
    io.head_valid := false.B
    io.head_ready := false.B
    io.head_uop   := NullMicroOp()
    io.dis_ready.foreach(_ := false.B)
    io.empty      := true.B
    io.occupancy  := 0.U
    io.enq_count  := 0.U
  } else {
    val valids = RegInit(VecInit(Seq.fill(depth)(false.B)))
    val uops   = RegInit(VecInit(Seq.fill(depth)(NullMicroOp())))
    val p1s    = RegInit(VecInit(Seq.fill(depth)(false.B)))
    val p2s    = RegInit(VecInit(Seq.fill(depth)(false.B)))
    val p3s    = RegInit(VecInit(Seq.fill(depth)(false.B)))

    
    // 1. Branch squash. Ready bits travel with the uop and are not compared
    // against the wakeup ports here; only the entry that will be head next
    // cycle does that, below.

    val surviving_valid = Wire(Vec(depth, Bool()))
    val updated_uops    = Wire(Vec(depth, new MicroOp()))
    val updated_p1      = Wire(Vec(depth, Bool()))
    val updated_p2      = Wire(Vec(depth, Bool()))
    val updated_p3      = Wire(Vec(depth, Bool()))

    for (i <- 0 until depth) {
      val killed  = IsKilledByBranch(io.brupdate, uops(i))
      val granted = (i == 0).B && io.head_grant

      surviving_valid(i) := valids(i) && !killed && !granted && !io.flush_pipeline
      updated_p1(i)      := p1s(i)
      updated_p2(i)      := p2s(i)
      updated_p3(i)      := p3s(i)
      updated_uops(i)    := UpdateBrMask(io.brupdate, uops(i))
      updated_uops(i).prs1_busy := !p1s(i)
      updated_uops(i).prs2_busy := !p2s(i)
      updated_uops(i).prs3_busy := !p3s(i)
    }

    // 2. Incoming uops capture dispatch-time readiness. A same-cycle wakeup is
    // resolved only if this uop actually becomes the head.

    val enq_valid = Wire(Vec(dispatchWidth, Bool()))
    val enq_uop   = Wire(Vec(dispatchWidth, new MicroOp()))
    val enq_p1    = Wire(Vec(dispatchWidth, Bool()))
    val enq_p2    = Wire(Vec(dispatchWidth, Bool()))
    val enq_p3    = Wire(Vec(dispatchWidth, Bool()))

    for (w <- 0 until dispatchWidth) {
      val killed = IsKilledByBranch(io.brupdate, io.enq_uops(w).bits)
      val enq_u  = io.enq_uops(w).bits
      enq_valid(w) := io.enq_uops(w).valid && !killed && !io.flush_pipeline
      // core.scala already masks prs3_busy with frs3_en.
      val p1 = !enq_u.prs1_busy || enq_u.lrs1_rtype =/= RT_FLT
      val p2 = !enq_u.prs2_busy || enq_u.lrs2_rtype =/= RT_FLT
      val p3 = !enq_u.prs3_busy || !enq_u.frs3_en
      enq_p1(w)  := p1
      enq_p2(w)  := p2
      enq_p3(w)  := p3
      enq_uop(w) := UpdateBrMask(io.brupdate, enq_u)
      enq_uop(w).prs1_busy := !p1
      enq_uop(w).prs2_busy := !p2
      enq_uop(w).prs3_busy := !p3
    }

    // 3. Collapsing Shift & Tail Append (Preserves Strict FIFO Order)

    val totalSlots = depth + dispatchWidth
    val comb_valid = VecInit(surviving_valid ++ enq_valid)
    val comb_uop   = VecInit(updated_uops ++ enq_uop)
    val comb_p1    = VecInit(updated_p1 ++ enq_p1)
    val comb_p2    = VecInit(updated_p2 ++ enq_p2)
    val comb_p3    = VecInit(updated_p3 ++ enq_p3)

    // Count how many preceding slots are vacant so surviving + new uops pack toward index 0
    val vacants = comb_valid.map(!_)
    val shamts_oh = Array.fill(totalSlots)(Wire(UInt(totalSlots.W)))
    shamts_oh(0) := 0.U
    for (i <- 1 until totalSlots) {
      shamts_oh(i) := Mux(vacants(i - 1),
        Mux(shamts_oh(i - 1) === 0.U, 1.U, shamts_oh(i - 1) << 1.U),
        shamts_oh(i - 1))
    }

    val next_valids = WireInit(VecInit(Seq.fill(depth)(false.B)))
    val next_uops   = WireInit(VecInit(Seq.fill(depth)(NullMicroOp())))
    val next_p1s    = WireInit(VecInit(Seq.fill(depth)(false.B)))
    val next_p2s    = WireInit(VecInit(Seq.fill(depth)(false.B)))
    val next_p3s    = WireInit(VecInit(Seq.fill(depth)(false.B)))

    for (i <- 0 until depth) {
      when (shamts_oh(i) === 0.U) {
        next_valids(i) := comb_valid(i)
        next_uops(i)   := comb_uop(i)
        next_p1s(i)    := comb_p1(i)
        next_p2s(i)    := comb_p2(i)
        next_p3s(i)    := comb_p3(i)
      }
      for (j <- 1 until totalSlots - i) {
        when (shamts_oh(i + j) === (1.U << (j - 1))) {
          next_valids(i) := comb_valid(i + j)
          next_uops(i)   := comb_uop(i + j)
          next_p1s(i)    := comb_p1(i + j)
          next_p2s(i)    := comb_p2(i + j)
          next_p3s(i)    := comb_p3(i + j)
        }
      }
    }

    // The uop that lands in slot 0 checks the wakeup ports and, if it was
    // already waiting in the FIFO, the FP rename busy table. A uop that
    // enters the head directly from dispatch does not read the busy table:
    // that register still shows the previous owner of the preg until this
    // cycle's allocation marks it busy. Issue uses the registered ready
    // bits, so a wakeup observed here issues on the following cycle.
    val head_uop = Wire(new MicroOp())
    val head_p1  = Wire(Bool())
    val head_p2  = Wire(Bool())
    val head_p3  = Wire(Bool())
    val head_resident = Wire(Bool())
    head_uop := comb_uop(0)
    head_p1  := comb_p1(0)
    head_p2  := comb_p2(0)
    head_p3  := comb_p3(0)
    head_resident := true.B
    for (j <- 1 until totalSlots) {
      when (shamts_oh(j) === (1.U << (j - 1))) {
        head_uop := comb_uop(j)
        head_p1  := comb_p1(j)
        head_p2  := comb_p2(j)
        head_p3  := comb_p3(j)
        head_resident := (j < depth).B
      }
    }

    def woken(prs: UInt): Bool =
      io.wakeup_ports.map(w => w.valid && w.bits.pdst === prs).foldLeft(false.B)(_ || _)
    def scoreboardReady(prs: UInt): Bool =
      head_resident && !io.fp_busy(prs(fpregSz - 1, 0))
    def srcReady(captured: Bool, prs: UInt, used: Bool): Bool =
      Mux(used, captured || woken(prs) || scoreboardReady(prs), true.B)

    when (next_valids(0)) {
      val p1 = srcReady(head_p1, head_uop.prs1, head_uop.lrs1_rtype === RT_FLT)
      val p2 = srcReady(head_p2, head_uop.prs2, head_uop.lrs2_rtype === RT_FLT)
      val p3 = srcReady(head_p3, head_uop.prs3, head_uop.frs3_en)
      next_p1s(0) := p1
      next_p2s(0) := p2
      next_p3s(0) := p3
      next_uops(0).prs1_busy := !p1
      next_uops(0).prs2_busy := !p2
      next_uops(0).prs3_busy := !p3
    }

    when (io.flush_pipeline) {
      for (i <- 0 until depth) {
        valids(i) := false.B
        uops(i)   := NullMicroOp()
        p1s(i)    := false.B
        p2s(i)    := false.B
        p3s(i)    := false.B
      }
    } .otherwise {
      valids := next_valids
      uops   := next_uops
      p1s    := next_p1s
      p2s    := next_p2s
      p3s    := next_p3s
    }

    // 4. Head-of-Line Outputs & Registered Dispatch Backpressure

    io.head_valid := valids(0) && !io.flush_pipeline
    io.head_ready := valids(0) && p1s(0) && p2s(0) && (p3s(0) || !uops(0).frs3_en) && !io.flush_pipeline
    io.head_uop   := uops(0)

    // Ready is the slot count the next dispatch can use. next_valids already
    // includes this cycle's enqueues; counting only survivors advertises the
    // pre-enqueue free count for one extra cycle and the packer drops the
    // overflow after those uops have entered the ROB.
    val free_next = depth.U - PopCount(next_valids)
    for (w <- 0 until dispatchWidth) {
      io.dis_ready(w) := RegNext(free_next > w.U, false.B)
    }

    io.empty := !valids.reduce(_ || _)
    io.occupancy := PopCount(valids)
    io.enq_count := PopCount(enq_valid)
  }
}
