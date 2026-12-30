# Completion step 2 — resource ownership

[Completion plan](../batch-streaming.md#completion-plan) · [Frozen 9.4 controls](README.md)

## Ownership checks

All 34 failing assertions in the three original ownership tests reproduced
before editing production code. The expanded run passed 327 assertions in
nine tests. The four remaining cases have the same 65 failures as 9.4,
including their expected and actual values.

| Owner | Contract and evidence |
|---|---|
| [Cursor](../../collet-core/test/collet/stream_test.clj) | `borrowed-traversals-keep-cells-readable-until-scope-exit` covers three source kinds and seven access paths. `borrowing-an-open-cursor-does-not-transfer-ownership` resumes after early reduction and nested borrowing. The pending-batch test now checks the reader is open inside the scope and closed on exit. Independent reductions still close on completion, early return and failure. |
| [Parallel coordinator](../../collet-core/test/collet/core_test.clj) | `parallel-reader-outlives-the-last-worker` holds a worker across EOF, sibling failure, interruption and producer failure for five kinds of input. The read and worker exit precede the single close. `parallel-worker-results-belong-to-the-task` checks the worker's own output outlives the input. |
| [Managed lists](../../collet-core/test/collet/batch_contract_test.clj) | `failing-list-cells-release-once-before-return` checks failed inference and replay, combined close failure, primary error paths, spill cleanup and continued access to the borrowed parent. `direct-writers-release-managed-cells-without-a-task` repeats failures at indices 1 and 301 through standalone, scratch and iterator output. `abandoning-a-sample-closes-its-managed-tail` throws after discovery. |
| [Registration](../../collet-core/test/collet/stream_test.clj) | `managed-values-register-on-consumption-and-unregister-on-close` checks zero outstanding callbacks after each of 32 drains, one for a partial read and one release per input. `consuming-an-input-does-not-acquire-its-output` checks independent values returned by cursor and collection callbacks. |

In [collet.stream](../../collet-core/src/collet/stream.clj) scoped cursors
borrow the same reducing loop as independent cursors. The scope defers
release through the last dependent read, including a failed producer pull.
A managed sequence records the borrow on its one-shot close hook so that
classification and a reader wrapping the sequence share the same lifetime.
The runtime can reduce its batches directly.

A cell can be constructed before a task and first read during sampling.
The consuming cursor or spill scope registers that acquisition and removes
the callback on release. This binding applies only to first reads of
managed values. Binding the whole task registry to the input closed
independent worker and reducer results early in a negative control.
The task keeps ownership of those results. No extra per-row wrapper,
executor, lock or queue was added.

A separate REPL probe injected open, pull and close failures into a cell
created before the task. Each preserved the original exception object,
closed once and left zero callbacks in the task registry.

## Partition retention

The [partition reader](../../collet-core/src/collet/actions/slicer.clj)
registered the parent cursor when it opened. It also exposed a second
close path through the iterable. The second callback held the iterable,
which captured the head of the lazy groups and thereby kept every realized
group reachable. The reader scope now closes the registered parent directly.

The unchanged [heap probe](../../dev/partition_bench.clj) checked IDs in
512 groups, each backed by a 1 MiB payload. Values are live MiB after
explicit GC. The diagnostic run wrapped the old reader with an iterable
exposing only its iterator and metadata, leaving the old grouping code
and parent registration intact.

| Run | Max heap, MiB | 128 | 256 | 384 | 512 |
|---|---:|---:|---:|---:|---:|
| 9.4 diagnostic from step 1 | 1,536 | 308 | 566 | 824 | 1,082 |
| 9.4 reproduced before edits | 384 | 309 | Out of memory | — | — |
| 9.4 with only the redundant close path hidden | 384 | 53 | 53 | 53 | 53 |
| Step 2 | 384 | 53 | 53 | 53 | 53 |

## Validation

Run the [step 1 commands](README.md) with the same test JVM settings.
For the focused subset, run `bb test:module collet-core` with `-n` for
each of `collet.stream-test`, `collet.core-test` and
`collet.batch-contract-test` and `-v` for each fully qualified test above.

| Command | Tests | Assertions | Failures | Errors |
|---|---:|---:|---:|---:|
| Focused ownership checks | 9 | 327 | 0 | 0 |
| `bb test:module collet-core` | 285 | 2,805 | 51 | 0 |
| `bb test:module collet-action-file` | 64 | 583 | 14 | 0 |
| `bb test:unit` | 624 | 6,265 | 65 | 0 |
| `bb test:integration` | 19 | 270 | 0 | 0 |

Counts overlap. Core still fails shape (19), replay (24) and field
rules (8). File still fails native columns (14). The workspace run
matches those 65 failures exactly. No test was disabled.
All 26 core source checksums matched in the rebuilt core JAR, app
uberjar and CLI pod JAR.

The four source files and three tests produced the same five clj-kondo
warnings as the pre-change files and no errors. Reloading with reflection
warnings enabled reported none in the changed code. Six files passed
`bb fmt:check --file`. The formatter also wants to reflow unrelated forms
in `core.clj`. Formatting copies of both revisions yielded the same
parallel-input diff, so the existing formatting elsewhere was preserved.

## Resource observations

- The writer heap probe retained one payload at intermediate checkpoints
  and zero after each write. Mapped single-row inputs held 199 at row
  199, one at row 201 and zero at completion. The lazy and iterator row
  probes matched the [9.4 checkpoints](README.md#resource-observations).
- Each 65,536-value list opened one iterator, held 201 source strings at
  the checkpoints and finished with zero. Discovery still generated 224
  lazy or managed values and 200 eduction values before full replay.
- Each parallel, queue, JDBC and Lucene probe opened and closed once
  across 512 inputs. Live heap ranged over 117–119, 115–117, 103–105
  and 104–106 MiB respectively. Join held 52–54 MiB and slicer and mapper
  51–53 MiB. Parquet retained one prior batch at each checkpoint.
- Scratch flushed 200/4,096/4,096/3,896 rows, staged 263,738 bytes and
  left zero files. Staged join, HTTP and Parquet used 1,107,624, 39,528
  and 9,985 bytes. The pipeline produced 20,704 bytes on fresh and
  overwrite runs. Peak disk usage was not sampled.

## Allocation by input size

A separate diagnostic varied batch count or cell length with 2,000 warmups
and 1,001 trials per size. Each cell below is the increase in median
calling-thread bytes over 9.4 for one complete traversal. The vector run
uses a single reader over already materialized batches. The list run opens
a managed value constructed outside the cursor. Every trial checks the
item count and exactly one close.

| Input | 1 | 32 | 512 |
|---|---:|---:|---:|
| Materialized batches | 1,328 | 1,304 | 1,320 |
| Elements in one managed list | 1,920 | 1,896 | 1,848 |

The fixed cost is visible on very short traversals. Clojure dynamic
binding carries the cell owner, and an external cell needs an unregister
callback. A private JDK `ScopedValue` experiment reduced setup allocation
but lost the owner across a Clojure future. The control awaited a partial
read before leaving the cursor. The JDK variant recorded zero closes on
exit and the Clojure binding recorded one. Keep the binding.

## Benchmark comparison

The [timings](step-2-timings.csv) cover 110 cases. Each pair used the
[9.4 inputs and JVM settings](README.md#reproduction) with the archived
9.4 sources first on the control classpath and the worktree on the other
side. Run order was old/new, new/old, old/new. The scripts and inputs
were unchanged. The two benchmark series and the build could overlap, so
elapsed time was noisy. We repeated every script with a case above the
entire paired or historical control range in three runs. These repeats
ran one JVM at a time after the builds and tests finished.

The [process counters](step-2-process.csv) cover startup, warmup and
measurement together. For the partition heap probe the highest logged
pre-GC heap was 316 MiB and maximum RSS was 592.3 MiB. The failed
9.4 run recorded 383 and 612.8 MiB respectively before it stopped.
Neither measure isolates native memory or continuous peak live heap.

Each entry below gives 9.4 → step 2. The paired columns use the median
of three per-JVM medians. Time is in microseconds. Allocation covers
the calling thread and excludes parallel workers.

| Case | Paired µs | Isolated repeat µs | Paired bytes |
|---|---:|---:|---:|
| partition handle/full | 1,631 → 1,774 | 1,551 → 1,602 | 3,418,112 → 3,417,088 |
| consumer view/parallel | 26,874 → 15,746 | 13,433 → 10,315 | 455,680 → 457,728 |
| review managed | 249 → 278 | 253 → 272 | 658,064 → 658,200 |
| review raw | 701 → 685 | 700 → 670 | 1,166,544 → 1,363,032 |
| stream memory/early | 5 → 5 | 5 → 5 | 7,024 → 8,208 |
| stream memory/full | 36 → 35 | 32 → 34 | 169,128 → 170,448 |
| review lists | 1,389 → 1,393 | 1,426 → 1,352 | 2,162,552 → 2,163,352 |
| review mapped-lists | 1,634 → 1,637 | 1,553 → 1,602 | 3,552,952 → 3,551,480 |
| review long-lists | 1,517 → 1,407 | 1,422 → 1,133 | 1,613,376 → 1,614,320 |
| writer handle/fresh | 7,692 → 7,387 | 5,939 → 6,139 | 1,355,776 → 1,372,160 |
| writer handle/overwrite | 7,828 → 7,251 | 6,021 → 6,373 | 1,352,704 → 1,370,112 |
| writer mapped/scratch | 22,052 → 22,286 | 20,596 → 20,659 | 12,065,792 → 12,068,864 |
| pipeline pipeline/fresh | 27,643 → 30,192 | 20,011 → 19,915 | 8,387,352 → 8,388,472 |
| pipeline pipeline/overwrite | 20,409 → 24,346 | 15,256 → 15,410 | 8,346,800 → 8,344,296 |
| parquet overwrite | 16,774 → 18,299 | 14,136 → 13,942 | 5,253,088 → 5,253,448 |

Only managed reduction and Parquet overwrite were slower in all three
JVMs than the slowest paired control. The Parquet slowdown disappeared
in isolation. Parallel timings also varied widely, with control medians
from 16.4 to 52.6 ms. Treat the observed decrease as inconclusive.

Managed reduction over 4,096 values still took 19 µs longer in the
isolated review script with 30 warmups and 31 trials. A follow-up ran
the same reduction and single-close assertion alone with 2,000 warmups
and 1,001 trials in three more alternating pairs. Control medians were
234/239/246 µs and step 2 medians were 243/235/237 µs. The longer run
added 64 bytes per traversal and showed no consistent slowdown. Keep
the short-run difference visible for workloads that rarely warm up.

For allocation, 38 cases exceeded the maximum of the paired controls
in all three JVMs. Of those, 35 also allocated more in the isolated
repeat. The largest relative costs were stopping an in-memory reader
after one batch and opening 256 raw readers for one item each. The raw
repeat added 776 bytes per open. The other repeated increases were
each under 1%. The JSON collection and read check added 42,600 bytes
over 5,001 records in isolation. The allocation comparisons include
setup and the whole read. They do not prove zero per-record overhead
in individual adapters.

## Local reproduction

The ignored directory `target/batch-streaming/step-2-b5bc9cea/` holds
the input snapshot, manifests, diagnostic probes, raw logs and reporting
scripts. The production manifest SHA-256 is
`b5bc9cea7722ae3819b7ad845bd1946d15dae5dd3e163796929f3393405b3335`.
All 87 archived sources, changed tests and benchmark inputs matched the
worktree. Extracting `raw.tar.gz` alongside `historical.csv`, `report.py`,
`compare.py` and `repeats.py`, then running `python3 compare.py` followed
by `python3 repeats.py`, reproduced both CSV files byte for byte.
