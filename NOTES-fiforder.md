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
