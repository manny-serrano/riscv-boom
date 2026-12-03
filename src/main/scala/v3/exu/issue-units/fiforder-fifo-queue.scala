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
  val dispatchWidth: Int,
  val issueWidth: Int,
  val numBusyPregs: Int)
  (implicit p: Parameters) extends BoomBundle
{
  val enq_uops       = Input(Vec(dispatchWidth, Valid(new MicroOp())))
  val wakeup_ports   = Input(Vec(numWakeupPorts, Valid(new IqWakeup(pregSz))))
  // Rename busy table of this queue's register file (FP or INT). Bit set means
  // that physical register has not written back.
  val busy           = Input(UInt(numBusyPregs.W))
  val brupdate       = Input(new BrUpdateInfo())
  val flush_pipeline = Input(Bool())

  // Oldest issueWidth entries. Entry 0 is the head. A grant is a prefix:
  // entry i leaves only when every older entry leaves in the same cycle.
  val iss_valid      = Output(Vec(issueWidth, Bool()))
  val iss_ready      = Output(Vec(issueWidth, Bool()))
  val iss_uop        = Output(Vec(issueWidth, new MicroOp()))
  val iss_grant      = Input(Vec(issueWidth, Bool()))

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
 * isFp selects the register file the queue waits on:
 *   true  - FP sources (RT_FLT), FP busy table, prs3 gated by frs3_en.
 *   false - INT sources (RT_FIX), INT busy table, no third source.
 * Sources of the other type are treated as ready, as before.
 */
class FIFOrderFifoQueue(
  val depth: Int,
  val pregSz: Int,
  val numWakeupPorts: Int,
  val dispatchWidth: Int,
  val issueWidth: Int,
  val isFp: Boolean)
  (implicit p: Parameters)
  extends BoomModule
{
  require(issueWidth >= 1)
  val numBusyPregs = if (isFp) numFpPhysRegs else numIntPhysRegs
  val busyPregSz   = if (isFp) fpregSz else ipregSz
  // Register type this queue waits on.
  val srcRtype     = if (isFp) RT_FLT else RT_FIX
  val io = IO(new FIFOrderFifoIO(depth, pregSz, numWakeupPorts, dispatchWidth, issueWidth, numBusyPregs))

  // A third source exists only for FP fused multiply-add.
  def usesRs3(u: MicroOp): Bool = if (isFp) u.frs3_en else false.B

  if (depth == 0) {
    io.iss_valid.foreach(_ := false.B)
    io.iss_ready.foreach(_ := false.B)
    io.iss_uop.foreach(_ := NullMicroOp())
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
    // against the wakeup ports here; the entries that will sit in the issue
    // window next cycle do that, below.

    val surviving_valid = Wire(Vec(depth, Bool()))
    val updated_uops    = Wire(Vec(depth, new MicroOp()))
    val updated_p1      = Wire(Vec(depth, Bool()))
    val updated_p2      = Wire(Vec(depth, Bool()))
    val updated_p3      = Wire(Vec(depth, Bool()))

    // A grant on entry i is ignored unless entries 0..i-1 are granted too,
    // so a younger ready uop cannot leave ahead of a blocked head.
    val grant_prefix = Wire(Vec(depth, Bool()))
    grant_prefix(0) := true.B
    for (i <- 1 until depth) {
      grant_prefix(i) := grant_prefix(i - 1) && (if (i - 1 < issueWidth) io.iss_grant(i - 1) else false.B)
    }

    for (i <- 0 until depth) {
      val killed  = IsKilledByBranch(io.brupdate, uops(i))
      val granted = if (i < issueWidth) io.iss_grant(i) && grant_prefix(i) else false.B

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
    // resolved only for a uop that lands in the issue window.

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
      val p1 = !enq_u.prs1_busy || enq_u.lrs1_rtype =/= srcRtype
      val p2 = !enq_u.prs2_busy || enq_u.lrs2_rtype =/= srcRtype
      val p3 = !enq_u.prs3_busy || !usesRs3(enq_u)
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

    // The packer keeps only the first `depth` valid entries. More than that
    // means dispatch enqueued past the advertised free count and a uop that is
    // already in the ROB would be dropped.
    assert(PopCount(comb_valid) <= depth.U, "FIFOrder FIFO overflow: enqueue exceeded free entries")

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
    // Captured bits and residency of whatever the packer selects, before the
    // issue-window ready override below. Reading next_p* there would loop.
    val packed_p1       = Wire(Vec(depth, Bool()))
    val packed_p2       = Wire(Vec(depth, Bool()))
    val packed_p3       = Wire(Vec(depth, Bool()))
    val packed_resident = Wire(Vec(depth, Bool()))

    for (i <- 0 until depth) {
      packed_p1(i)       := comb_p1(i)
      packed_p2(i)       := comb_p2(i)
      packed_p3(i)       := comb_p3(i)
      packed_resident(i) := true.B
      when (shamts_oh(i) === 0.U) {
        next_valids(i)     := comb_valid(i)
        next_uops(i)       := comb_uop(i)
        next_p1s(i)        := comb_p1(i)
        next_p2s(i)        := comb_p2(i)
        next_p3s(i)        := comb_p3(i)
        packed_p1(i)       := comb_p1(i)
        packed_p2(i)       := comb_p2(i)
        packed_p3(i)       := comb_p3(i)
        packed_resident(i) := true.B
      }
      for (j <- 1 until totalSlots - i) {
        when (shamts_oh(i + j) === (1.U << (j - 1))) {
          next_valids(i)     := comb_valid(i + j)
          next_uops(i)       := comb_uop(i + j)
          next_p1s(i)        := comb_p1(i + j)
          next_p2s(i)        := comb_p2(i + j)
          next_p3s(i)        := comb_p3(i + j)
          packed_p1(i)       := comb_p1(i + j)
          packed_p2(i)       := comb_p2(i + j)
          packed_p3(i)       := comb_p3(i + j)
          packed_resident(i) := (i + j < depth).B
        }
      }
    }

    // Each entry that can issue next cycle checks the wakeup ports and, if it
    // was already waiting in the FIFO, this register file's rename busy table. A uop that
    // enters this window directly from dispatch does not read the busy table:
    // that register still shows the previous owner of the preg until this
    // cycle's allocation marks it busy. Issue uses the registered ready
    // bits, so a wakeup observed here issues on the following cycle.
    def woken(prs: UInt): Bool =
      io.wakeup_ports.map(w => w.valid && w.bits.pdst === prs).foldLeft(false.B)(_ || _)

    val nIss = math.min(issueWidth, depth)
    for (i <- 0 until nIss) {
      when (next_valids(i)) {
        val resident = packed_resident(i)
        val u = next_uops(i)
        def scoreboardReady(prs: UInt): Bool =
          resident && !io.busy(prs(busyPregSz - 1, 0))
        def srcReady(captured: Bool, prs: UInt, used: Bool): Bool =
          Mux(used, captured || woken(prs) || scoreboardReady(prs), true.B)
        val p1 = srcReady(packed_p1(i), u.prs1, u.lrs1_rtype === srcRtype)
        val p2 = srcReady(packed_p2(i), u.prs2, u.lrs2_rtype === srcRtype)
        val p3 = srcReady(packed_p3(i), u.prs3, usesRs3(u))
        next_p1s(i) := p1
        next_p2s(i) := p2
        next_p3s(i) := p3
        next_uops(i).prs1_busy := !p1
        next_uops(i).prs2_busy := !p2
        next_uops(i).prs3_busy := !p3
      }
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

    for (i <- 0 until issueWidth) {
      if (i < depth) {
        io.iss_valid(i) := valids(i) && !io.flush_pipeline
        io.iss_ready(i) := valids(i) && p1s(i) && p2s(i) && (p3s(i) || !usesRs3(uops(i))) && !io.flush_pipeline
        io.iss_uop(i)   := uops(i)
      } else {
        io.iss_valid(i) := false.B
        io.iss_ready(i) := false.B
        io.iss_uop(i)   := NullMicroOp()
      }
    }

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
