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

# FIFOrder INT results

MegaBoom v3, INT issue width 4, baseline INT issue queue 40 entries. `IssueUnitIntFIFOrder` splits it into R@D 6 / AR@D 6 / LDTail 6 FIFOs and a 22-entry conventional window (`FIFOrderIntMegaBoomV3Config`). Each FIFO issues an in-order ready prefix of up to `intFifoIssueWidth` = 3 entries; port priority is R@D, AR@D, LDTail, then the window, and the total stays at 4 ports. Dispatch uses the same per-slot prefix rule as FP: a slot is ready when its own queue has room after earlier same-queue INT uops in the group.

The INT unit shares `FIFOrderFifoQueue` with FP (`isFp = false`: RT_FIX sources, INT rename busy table, no third source). The FIFOs take no `spec_ld_wakeup`, so a FIFO uop is never poisoned and `ld_miss` does not apply to it; a load consumer in a FIFO issues one cycle later than from the window. Poison bits are cleared on enqueue. SFB-shadow uops classify OOO because the FIFOs do not track `ppred`. `inFifo` is recorded for INT uops that enqueue into a nonzero-depth FIFO. There is no INT fallback.

## Correctness

Each config ran 93 binaries: rv64ui/uf/ud `-p` and every program in `riscv-tests/benchmarks`. Baseline, INT-only, and combined (`FIFOrderComboMegaBoomV3Config`) each pass 88 and fail the same 5: `rv64ui-p-ma_data` and the four `vec-*` programs (tohost 1337, no vector unit). No hangs or assertion failures. After the queue was generalized, `FIFOrderFp6x4x10x12` still passes rv64uf (11) and rv64ud (12), and `mm.riscv` is still 24428 instructions / 9992 cycles, so FP behavior did not change.

## Benchmark comparison

Cycles / IPC (instret/cycles); `mt-*` print CPI to one decimal, so only cycles are given. Change is relative to baseline. The fresh baseline matches the baseline column of the FP comparison above on every benchmark that prints cycles. Instruction counts are identical across configs.

| Benchmark | Baseline | INT-only | Change | Combined | Change |
|---|---|---|---:|---|---:|
| dhrystone | 72903 / 2.922 | 101935 / 2.090 | +39.8% | 101935 / 2.090 | +39.8% |
| median | 5492 / 0.848 | 5452 / 0.854 | -0.7% | 5452 / 0.854 | -0.7% |
| memcpy | 9125 / 0.605 | 9125 / 0.605 | 0% | 9125 / 0.605 | 0% |
| mm | 8304 / 2.942 | 8319 / 2.936 | +0.2% | 13070 / 1.869 | +57.4% |
| mt-matmul | 7362 | 12383 | +68.2% | 12383 | +68.2% |
| mt-memcpy | 24335 | 24259 | -0.3% | 24259 | -0.3% |
| mt-vvadd | 5565, then 2805 | 5522, then 2797 | -0.8%, then -0.3% | 5551, then 3941 | -0.3%, then +40.5% |
| multiply | 7005 / 3.828 | 10306 / 2.602 | +47.1% | 10306 / 2.602 | +47.1% |
| pmp | no mcycle print | no mcycle print | — | no mcycle print | — |
| qsort | 196532 / 0.625 | 207802 / 0.591 | +5.7% | 207802 / 0.591 | +5.7% |
| rsort | 47478 / 3.605 | 82898 / 2.065 | +74.6% | 82898 / 2.065 | +74.6% |
| spmv | 17323 / 1.934 | 23905 / 1.402 | +38.0% | 23828 / 1.406 | +37.6% |
| towers | 2085 / 1.597 | 2041 / 1.632 | -2.1% | 2041 / 1.632 | -2.1% |
| vvadd | 706 / 3.422 | 723 / 3.342 | +2.4% | 723 / 3.342 | +2.4% |

Combined uses `WithFIFOrder(enableInt = true, enableFp = true)`, so its FP side is the default 4/4/4/20 with no fallback, not 6/4/10/12. Its FP results (`mm`, second `mt-vvadd` phase) are not comparable to the FP tables above. On the integer programs it matches INT-only cycle for cycle; `spmv` differs slightly because it also uses the FP FIFOs.

## INT FIFO counts

Final whole-run INT counts from the INT-only runs. Stalls are stalled dispatch slots. `issFifo` / `issConv` are issue slots fed by the FIFOs / by the window.

| Benchmark | OOO | RD | AR | LD | Stalls RD/AR/LD | Max RD/AR/LD | issFifo / issConv |
|---|---:|---:|---:|---:|---|---|---|
| dhrystone | 0 | 61819 | 58948 | 42967 | 48 / 32289 / 14568 | 5 / 6 / 6 | 163103 / 0 |
| multiply | 0 | 27264 | 26466 | 911 | 46 / 11072 / 231 | 5 / 6 / 6 | 54504 / 0 |
| qsort | 0 | 95324 | 93185 | 89791 | 47 / 5376 / 21954 | 5 / 6 / 6 | 249783 / 0 |
| rsort | 0 | 37922 | 123459 | 77943 | 47 / 76449 / 30175 | 5 / 6 / 6 | 239084 / 0 |
| spmv | 506 | 17422 | 27437 | 16358 | 49 / 21002 / 9386 | 5 / 6 / 6 | 53584 / 504 |
| mt-matmul | 0 | 4410 | 11523 | 12897 | 61 / 8084 / 11415 | 5 / 6 / 6 | 28630 / 0 |
| mm | 563 | 25349 | 11509 | 17760 | 133 / 9828 / 23131 | 6 / 6 / 6 | 54256 / 562 |
| towers | 0 | 1660 | 1007 | 2170 | 52 / 991 / 1554 | 5 / 6 / 6 | 4414 / 0 |

The 22-entry window is almost unused: OOO is 0 except where an FP uop produces an integer source (`mm`, `spmv`, `mt-vvadd`), and `convFull` is 0 everywhere. Every INT producer is either FIFO-resident or a load, so nearly every busy consumer classifies AR@D or LDTail. Those 6-entry FIFOs reach their maximum in every benchmark, and the AR@D/LDTail stalls track the slowdowns (rsort, dhrystone, spmv, multiply, mt-matmul). The INT unit therefore behaves like an 18-entry scheduler of in-order FIFOs rather than a 40-entry window. The ~48 R@D stalls are the same boot sequence in every run.

## Running notes

FIFOrder counts and the FIFO-nonempty lines are Chisel `printf`, which Chipyard prints only with `+verbose`. Filter the output (for example `grep -E 'FIFOrder|mcycle|minstret|cycles'`) because `+verbose` also prints the commit trace. Most simulated cycles are program load, not the benchmark: `towers` is 2041 of 476606 simulated cycles. `mt-memcpy` (about 96 KB of data and bss) needs about 5.6M simulated cycles and `pmp` about 4.8M, which is over an hour of wall time with several simulators sharing the machine; a 1-hour timeout cuts `mt-memcpy` off during the load.

# FIFOrder INT fallback and combined results

INT fallback mirrors FP fallback (`WithIntFIFOrder(fallback = true)`, `intFallbackToConv`, off by default). When an INT uop's own FIFO (R@D, AR@D or LDTail) has no room for it after earlier same-FIFO uops in the dispatch group, and the conventional window has room after earlier window-bound uops, the uop dispatches into the window instead of stalling. A spilled uop is not recorded as FIFO-resident, so its consumers classify as if its producer were in the window. `fallbackUops` counts spilled uops. Depths stay 6/6/6 with a 22-entry window.

Configs (chipyard `BoomConfigs.scala`):

- `FIFOrderIntFallbackMegaBoomV3Config`: INT-only 6/6/6/22 with INT fallback.
- `FIFOrderComboFpFallback6x4x10x12`: INT 6/6/6/22 without fallback, plus FP 6/4/10/12 with FP fallback.
- `FIFOrderComboFallback6x4x10x12`: INT 6/6/6/22 and FP 6/4/10/12, both with fallback.

## Correctness

INT-only with fallback and combined with both fallbacks each ran the same 93 binaries and pass 88, failing the same 5 as baseline (`rv64ui-p-ma_data` and the four `vec-*` programs). `FIFOrderComboFpFallback6x4x10x12` ran only `mm`, `spmv` and `mt-vvadd`; all three pass.

## Benchmark comparison

Cycles / IPC (instret/cycles), change relative to baseline. Baseline and INT-only (no fallback) are the columns from the INT table above.

| Benchmark | Baseline | INT-only, no fallback | INT-only, fallback | Change | Combined, both fallbacks | Change |
|---|---|---:|---|---:|---|---:|
| dhrystone | 72903 / 2.922 | +39.8% | 91381 / 2.331 | +25.3% | 91381 / 2.331 | +25.3% |
| median | 5492 / 0.848 | -0.7% | 5514 / 0.845 | +0.4% | 5514 / 0.845 | +0.4% |
| memcpy | 9125 / 0.605 | 0% | 9154 / 0.603 | +0.3% | 9154 / 0.603 | +0.3% |
| mm | 8304 / 2.942 | +0.2% | 8314 / 2.938 | +0.1% | 8884 / 2.750 | +7.0% |
| mt-matmul | 7362 | +68.2% | 7787 | +5.8% | 7787 | +5.8% |
| mt-memcpy | 24335 | -0.3% | 24416 | +0.3% | 24416 | +0.3% |
| mt-vvadd | 5565, then 2805 | -0.8%, then -0.3% | 5530, then 2920 | -0.6%, then +4.1% | 5349, then 2906 | -3.9%, then +3.6% |
| multiply | 7005 / 3.828 | +47.1% | 7009 / 3.826 | +0.1% | 7009 / 3.826 | +0.1% |
| qsort | 196532 / 0.625 | +5.7% | 206131 / 0.596 | +4.9% | 206131 / 0.596 | +4.9% |
| rsort | 47478 / 3.605 | +74.6% | 51100 / 3.349 | +7.6% | 51100 / 3.349 | +7.6% |
| spmv | 17323 / 1.934 | +38.0% | 18740 / 1.788 | +8.2% | 18784 / 1.784 | +8.4% |
| towers | 2085 / 1.597 | -2.1% | 2052 / 1.623 | -1.6% | 2052 / 1.623 | -1.6% |
| vvadd | 706 / 3.422 | +2.4% | 720 / 3.356 | +2.0% | 720 / 3.356 | +2.0% |

On integer-only programs the combined config matches INT-only with fallback cycle for cycle; only `mm`, `spmv` and `mt-vvadd` differ.

Combined with FP fallback only (`FIFOrderComboFpFallback6x4x10x12`, INT without fallback):

| Benchmark | Baseline | FP fallback only | Change | Both fallbacks | Change |
|---|---|---|---:|---|---:|
| mm | 8304 | 8876 | +6.9% | 8884 | +7.0% |
| mt-vvadd | 5565, then 2805 | 5366, then 2877 | -3.6%, then +2.6% | 5349, then 2906 | -3.9%, then +3.6% |
| spmv | 17323 | 23547 | +35.9% | 18784 | +8.4% |

With FP fallback only, `mm` (8876) matches the FP-only fallback result above (8880), and the `spmv` slowdown comes from the INT FIFOs (INT AR@D stalls 23660). Adding INT fallback brings `spmv` to +8.4%.

## INT FIFO counts with fallback

Final whole-run INT counts from the INT-only fallback runs. Columns as in the INT counts table above; `fallbackUops` is uops spilled to the window.

| Benchmark | OOO | RD | AR | LD | Stalls RD/AR/LD | convFull | issFifo / issConv | fallbackUops |
|---|---:|---:|---:|---:|---|---:|---|---:|
| dhrystone | 35955 | 66345 | 32032 | 35479 | 1 / 7 / 49 | 135 | 133090 / 41904 | 20754 |
| multiply | 49203 | 2079 | 1650 | 609 | 1 / 1 / 0 | 85 | 4319 / 49135 | 836 |
| qsort | 15186 | 89870 | 97475 | 79909 | 1 / 31 / 876 | 205 | 238948 / 17196 | 12057 |
| rsort | 139655 | 18128 | 44101 | 40520 | 1 / 1643 / 6213 | 5657 | 102401 / 143300 | 66746 |
| spmv | 20529 | 13934 | 18542 | 11288 | 1 / 315 / 646 | 667 | 37586 / 16126 | 9675 |
| mt-matmul | 11450 | 3611 | 5480 | 6676 | 1 / 5 / 13 | 34 | 15682 / 16556 | 6350 |
| mm | 21186 | 24916 | 4994 | 7470 | 2 / 49 / 187 | 226 | 37128 / 33297 | 13455 |
| towers | 1072 | 1657 | 869 | 1669 | 1 / 8 / 47 | 79 | 3821 / 1586 | 938 |

FIFO-full stalls drop to near zero and the window now carries a large share of issue. OOO is much larger than `fallbackUops` (for example `multiply`: 836 spilled, 49203 OOO) because a spilled producer is not FIFO-resident, so its consumers then classify OOO and go to the window directly. `dhrystone` stays at +25% although its FIFOs barely stall and the window is rarely full (`convFull` 135). The remaining loss is likely in-order head blocking: a ready uop cannot issue while an older, not-ready uop is at the head of its FIFO.
