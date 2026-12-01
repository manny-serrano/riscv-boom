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

## Fallback estimate

This section is the estimate from the counter, made before the policy existed. The measured run is under Fallback measurement.

Counter: cycles whose oldest waiting uop is blocked by its own FIFO while the 12-entry conventional window has room. About 3160 such cycles per kernel iteration on 6/4/10/12 (32% of 9992) and about 3770 on 8/4/8/12 (36% of 10466). Subtracting them one-for-one gives IPC about 3.58 and 3.65, above the baseline, so that is not a prediction.

The ceiling is baseline IPC 2.942, and this policy should fall short of it. The counter includes cycles also stalled by the ROB or the integer/memory queues. The spill target is the 12-entry window, already full for about 110 and 80 cycles per iteration, and it would fill further. Issue width stays 2, FIFOs keep port priority, and empty R@D slots stay unused when LDTail or AR@D is the full queue. The remaining gap to baseline is 1688 cycles on 6/4/10/12 and 2162 on 8/4/8/12.

## Benchmark comparison

Every program in `riscv-tests/benchmarks`, on the existing MegaBoomV3Config binary and the existing prefix-dispatch `FIFOrderFp6x4x10x12` binary (the class name uses `x` because Chipyard splits `CONFIG` on `_`). IPC is instret/cycles. The three `stats()` programs print cycles and CPI to one decimal, so their IPC is 1/CPI. Cycle change is FIFOrder relative to baseline. A benchmark uses the FP FIFOs when the final count line has a nonzero R@D, AR@D, or LDTail enqueue, or a FIFO-nonempty line. The others never enqueued into an FP issue queue.

| Benchmark | Baseline cycles / IPC | FIFOrder cycles / IPC | Cycle change | Result | FP FIFOs | Final FIFOrder FP counts | Fallback cycles / IPC, fallbackUops |
|---|---|---|---:|---|---|---|---|
| dhrystone | 72903 / 2.922 | 72903 / 2.922 | 0% | pass | no | no FP issue traffic | — |
| median | 5492 / 0.848 | 5492 / 0.848 | 0% | pass | no | no FP issue traffic | 5492 / 0.848, no FP issue traffic |
| memcpy | 9125 / 0.605 | 9125 / 0.605 | 0% | pass | no | no FP issue traffic | — |
| mm | 8304 / 2.942 | 9992 / 2.445 | +20.3% | pass | yes | OOO=18240 RD=39862 AR=19668 LD=61509 stalls RD=1759 AR=37512 LD=44947 max RD=4 AR=4 LD=10 | 8880 / 2.751, 4670 |
| mt-matmul | 7362 / 5.0 | 7362 / 5.0 | 0% | pass | no | no FP issue traffic | — |
| mt-memcpy | 24335 / 0.588 | 24335 / 0.588 | 0% | pass | no | no FP issue traffic | — |
| mt-vvadd | 5565 / 1.67, then 2805 / 3.33 | 5461 / 1.67, then 3049 / 3.33 | -1.9%, then +8.7% | pass | yes | OOO=3004 RD=133 AR=0 LD=3873 stalls RD=0 AR=0 LD=4233 max RD=1 AR=0 LD=10 | 5516 / 1.67, then 2961 / 3.33, 482 |
| multiply | 7005 / 3.828 | 7005 / 3.828 | 0% | pass | no | no FP issue traffic | — |
| pmp | no mcycle print | no mcycle print | — | pass | no | no FP issue traffic | — |
| qsort | 196532 / 0.625 | 196532 / 0.625 | 0% | pass | no | no FP issue traffic | — |
| rsort | 47478 / 3.604 | 47478 / 3.604 | 0% | pass | no | no FP issue traffic | — |
| spmv | 17323 / 1.934 | 17293 / 1.937 | -0.2% | pass | yes | OOO=12001 RD=79 AR=379 LD=1885 stalls RD=0 AR=0 LD=514 max RD=3 AR=3 LD=10 | 17293 / 1.937, 80 |
| towers | 2085 / 1.597 | 2085 / 1.597 | 0% | pass | no | no FP issue traffic | — |
| vvadd | 706 / 3.422 | 706 / 3.422 | 0% | pass | no | no FP issue traffic | — |

`mm`, `mt-vvadd` (double vectors), and `spmv` (double sparse matvec) are the three that enter the FP FIFOs. The integer programs match baseline cycle for cycle. `mt-vvadd` CPI stays in the same one-decimal bucket, so the printed IPC does not move; the cycle counts do. `pmp` exits without printing `mcycle`. `vec-daxpy`, `vec-memcpy`, `vec-sgemm`, and `vec-strcmp` fail identically on baseline MegaBoom (tohost 1337, no vector unit) and are excluded. The fallback column is `FIFOrderFpFallback6x4x10x12`, filled only for configs that were run. `fallbackUops` is the whole-run counter. `spmv` stays at 17293 cycles with 80 fallback uops. `mt-vvadd` moves to 5516 then 2961 cycles with 482 fallback uops.

## Fallback measurement

`fpFallbackToConv` defaults off. `FIFOrderFpFallback6x4x10x12` turns it on for the 6/4/10/12 depths (Chipyard cannot take `FIFOrderFpFallback_6_4_10_12`, because it splits `CONFIG` on `_`). When a uop's own FP FIFO is full and the conventional window has room, that uop enqueues there with `inFifo=false` instead of stalling. The in-order prefix and the free-slot count from 708854c3 stay. `fallbackUops` counts uops that actually spilled. The OOO enqueue count includes those spills. Younger uops in the same group see the spilled producer as not FIFO-resident, so they classify as OOO rather than AR@D.

`mm.riscv` passes: 24428 instructions, 8880 cycles, IPC 2.751. That is 1112 cycles under the no-fallback prefix run (9992 / 2.445) and 576 cycles over baseline (8304 / 2.942). The one-for-one estimate (IPC about 3.58) was above the ceiling, and the measured point sits between the prefix result and baseline, as expected.

Printed mm cycles are the last kernel iteration. Counters cover the whole run. The pre-checker plateau is the sample whose class total matches the old kernel total of about 121k enqueues. FIFO stalls are flat from that plateau through the end of the run; the checker adds conventional-window-full cycles and more fallback uops, not more FIFO stalls. Max occupancy is R@D 4 of 6, AR@D 4 of 4, and LDTail 10 of 10.

| Window | Stalls RD/AR/LD | fallbackUops | fallback cycles | Max RD/AR/LD | convFull |
|---|---|---:|---:|---|---:|
| Kernel plateau | 45 / 48 / 257 | 3793 | 1838 | 4 / 4 / 10 | 18137 |
| Whole run | 45 / 48 / 257 | 4670 | 2419 | 4 / 4 / 10 | 42017 |

Final line: `OOO=75266 RD=16740 AR=6793 LD=40486 stalls RD=45 AR=48 LD=257 max RD=4 AR=4 LD=10 convFull=42017 splitGroups=4 splitUops=5 fallback=2419 fallbackUops=4670`.

rv64uf (11) and rv64ud (12) all passed. Median is unchanged at 5492 cycles / 4658 instructions and has no FP issue traffic, so the fallback path did not move it.
