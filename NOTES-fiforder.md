# FIFOrder FP results (mm.riscv)

MegaBoom v3, FP issue width 2. `mm.riscv` prints the last of 8 kernel iterations: 24428 instructions. Baseline MegaBoom is 8304 cycles, IPC 2.942. Stall counts are stalled dispatch slots, not cycles. Median is unchanged at 5492 cycles / 4658 instructions (IPC 0.848). rv64uf and rv64ud passed on the prefix-dispatch 6/4/10/12 build.

## Depth sweep

Per-FIFO issue of a ready prefix, dispatch still the AND of every queue's ready bit. Depths are R@D / AR@D / LDTail / conventional.

| Depths | Cycles | IPC | Stalls RD/AR/LD | Max RD/AR/LD |
|---|---:|---:|---|---|
| 4/4/4/20 | 20394 | 1.198 | 58307 / 23942 / 76063 | 4 / 4 / 4 |
| 8/4/4/16 | 14231 | 1.717 | 19180 / 14940 / 71897 | 6 / 4 / 4 |
| 8/6/6/12 | 13479 | 1.812 | 15296 / 0 / 73084 | 6 / 0 / 6 |
| 6/4/10/12 | 12833 | 1.904 | 14394 / 0 / 59220 | 4 / 2 / 10 |
| 8/4/8/12 | 12847 | 1.901 | 3846 / 0 / 62349 | 6 / 0 / 8 |

Cross-queue split groups (a stalled FP uop whose own queue had `free > slot` while another queue did not): 19304 whole-run / 17264 at the kernel plateau on 6/4/10/12, and 17125 whole-run on 8/4/8/12. Conventional-window-full cycles on the 12-entry window were about 2690, all in the checker on 6/4/10/12.

## Prefix dispatch

A slot is ready when it does not enter an FP queue, or its own queue has room after counting earlier same-class FP uops in the group. The core then dispatches the in-order prefix. Split groups below use the new definition: a stalled FP uop that has room in its own queue behind an older uop whose FIFO is full.

| Config | Cycles | IPC | Kernel stalls RD/AR/LD | Max RD/AR/LD | Kernel split groups |
|---|---:|---:|---|---|---:|
| 6/4/10/12 before | 12833 | 1.904 | 14394 / 0 / 59220 | 4 / 2 / 10 | 17264 |
| 6/4/10/12 prefix | 9992 | 2.445 | 1759 / 1489 / 44943 | 4 / 4 / 10 | 2458 |
| 8/4/8/12 before | 12847 | 1.901 | 3846 / 0 / 62349 | 6 / 0 / 8 | 17125 (whole run) |
| 8/4/8/12 prefix | 10466 | 2.334 | 724 / 655 / 58318 | 6 / 4 / 8 | 3697 |

Whole-run prefix split groups are 4082 (6/4/10/12) and 5304 (8/4/8/12). AR@D is no longer ~0: faster dispatch classifies consumers while the producer is still in a FIFO. Kernel class totals stay about 115k. LDTail is full in both configs; AR@D is full at 4; R@D is not.

## Fallback estimate (not implemented)

Counter: cycles whose oldest waiting uop is blocked by its own FIFO while the 12-entry conventional window has room. About 3160 such cycles per kernel iteration on 6/4/10/12 (32% of 9992) and about 3770 on 8/4/8/12 (36% of 10466). Subtracting them one-for-one gives IPC about 3.58 and 3.65, above the baseline, so that is not a prediction.

The ceiling is baseline IPC 2.942, and this policy should fall short of it. The counter includes cycles also stalled by the ROB or the integer/memory queues. The spill target is the 12-entry window, already full for about 110 and 80 cycles per iteration, and it would fill further. Issue width stays 2, FIFOs keep port priority, and empty R@D slots stay unused when LDTail or AR@D is the full queue. The remaining gap to baseline is 1688 cycles on 6/4/10/12 and 2162 on 8/4/8/12.

## Benchmark comparison

Every program in `riscv-tests/benchmarks`, on the existing MegaBoomV3Config binary and the existing prefix-dispatch `FIFOrderFp6x4x10x12` binary (the class name uses `x` because Chipyard splits `CONFIG` on `_`). IPC is instret/cycles. The three `stats()` programs print cycles and CPI to one decimal, so their IPC is 1/CPI. Cycle change is FIFOrder relative to baseline. A benchmark uses the FP FIFOs when the final count line has a nonzero R@D, AR@D, or LDTail enqueue, or a FIFO-nonempty line. The others never enqueued into an FP issue queue.

| Benchmark | Baseline cycles / IPC | FIFOrder cycles / IPC | Cycle change | Result | FP FIFOs | Final FIFOrder FP counts |
|---|---|---|---:|---|---|---|
| dhrystone | 72903 / 2.922 | 72903 / 2.922 | 0% | pass | no | no FP issue traffic |
| median | 5492 / 0.848 | 5492 / 0.848 | 0% | pass | no | no FP issue traffic |
| memcpy | 9125 / 0.605 | 9125 / 0.605 | 0% | pass | no | no FP issue traffic |
| mm | 8304 / 2.942 | 9992 / 2.445 | +20.3% | pass | yes | OOO=18240 RD=39862 AR=19668 LD=61509 stalls RD=1759 AR=37512 LD=44947 max RD=4 AR=4 LD=10 |
| mt-matmul | 7362 / 5.0 | 7362 / 5.0 | 0% | pass | no | no FP issue traffic |
| mt-memcpy | 24335 / 0.588 | 24335 / 0.588 | 0% | pass | no | no FP issue traffic |
| mt-vvadd | 5565 / 1.67, then 2805 / 3.33 | 5461 / 1.67, then 3049 / 3.33 | -1.9%, then +8.7% | pass | yes | OOO=3004 RD=133 AR=0 LD=3873 stalls RD=0 AR=0 LD=4233 max RD=1 AR=0 LD=10 |
| multiply | 7005 / 3.828 | 7005 / 3.828 | 0% | pass | no | no FP issue traffic |
| pmp | no mcycle print | no mcycle print | — | pass | no | no FP issue traffic |
| qsort | 196532 / 0.625 | 196532 / 0.625 | 0% | pass | no | no FP issue traffic |
| rsort | 47478 / 3.604 | 47478 / 3.604 | 0% | pass | no | no FP issue traffic |
| spmv | 17323 / 1.934 | 17293 / 1.937 | -0.2% | pass | yes | OOO=12001 RD=79 AR=379 LD=1885 stalls RD=0 AR=0 LD=514 max RD=3 AR=3 LD=10 |
| towers | 2085 / 1.597 | 2085 / 1.597 | 0% | pass | no | no FP issue traffic |
| vec-daxpy | — | — | — | fail | no | no FP issue traffic |
| vec-memcpy | — | — | — | fail | no | no FP issue traffic |
| vec-sgemm | — | — | — | fail | no | no FP issue traffic |
| vec-strcmp | — | — | — | fail | no | no FP issue traffic |
| vvadd | 706 / 3.422 | 706 / 3.422 | 0% | pass | no | no FP issue traffic |

`mm`, `mt-vvadd` (double vectors), and `spmv` (double sparse matvec) are the three that enter the FP FIFOs. The integer programs match baseline cycle for cycle. `mt-vvadd` CPI stays in the same one-decimal bucket, so the printed IPC does not move; the cycle counts do. `pmp` exits without printing `mcycle`. The four `vec-*` programs hit tohost 1337 (unhandled trap) at the same simulation time on both binaries. MegaBoom has no V extension, and the failure is not an FP-issue difference.
