# Completion step 3 — schema discovery

[Completion plan](../batch-streaming.md#completion-plan) ·
[9.4 baseline](README.md) · [Ownership checks](step-2.md)

The original shape and native-column tests failed 19 and 14 assertions
respectively on step 2. Both now pass. Replay and field rules are still
open, so this is an intermediate checkpoint.

## What changed

- [Stream](../../collet-core/src/collet/stream.clj) classifies untagged
  input as batches, rows or a value and returns the traversal used for
  lookahead. It counts runs of nils. It keeps ambiguous empty sequences
  until the next item establishes the shape, since an all-empty untagged
  result must retain its elements. Tagged handles stay unopened.
- [Runtime](../../collet-core/src/collet/runtime.clj) uses that decision
  for standalone output, scratch and scheduled handoff, including ordinary
  iterations. Explicit flattening still streams nested items with their
  error paths. A tagged stream with no records or declaration yields an
  empty value after one read. A nil inside a record batch fails even in
  the first position or after the 200-record sample.
- `stream/discover-batches` resolves the handle, reader and first
  meaningful batch on the owning cursor. It preserves a declared empty
  batch and keeps a native empty dataset as a fallback. Direct
  [Arrow](../../collet-core/src/collet/arrow.clj) inference on raw batches
  enters the same discovery function. The second search in
  `arrow/declared-input` and the runtime's three competing probes are gone.
- The [file adapter](../../collet-action-file/src/collet/actions/file.clj)
  checks native evidence on the way into discovery, before an empty
  dataset can be skipped. Both codecs use the first named columns to
  check names, order, datatypes and decimal constraints. The success path
  reuses that description. Sparse mapped Parquet columns still resolve
  across the sample. IPC omits zero-row batches mixed with data because
  TMD cannot concatenate them reliably. An all-empty typed input emits
  one buffer-backed empty batch.

## Regression evidence

| Owning tests | Checks |
|---|---|
| [Batch contracts](../../collet-core/test/collet/batch_contract_test.clj) | `result-shape-is-independent-of-batch-boundaries` exercises all three handoffs. `classification-preserves-one-shot-input-and-scalar-prefixes` covers 4,097 leading nils, a managed source, one-shot inner batches, scalars and late invalid rows. `absent-batches-are-distinct-from-nil-records` checks empty views and a nil-only record batch. |
| [Direct inference and iteration](../../collet-core/test/collet/batch_contract_test.clj) | `discovery-is-shared-with-iterator-and-direct-inference` checks alias, encoding, batch identity and exact pulls. `discovery-replays-plain-iterables-without-reopening` covers empty and populated Java iterables. The latter initially opened twice during lookahead and sampling. |
| [Stream](../../collet-core/test/collet/stream_test.clj) | `discovery-skips-absent-and-shapeless-prefixes-once` checks that the tail stays unread until consumption and closes once. The focused run includes the [step 2 ownership checks](step-2.md#ownership-checks), the sampling matrix and the runtime skip-conversion guard. |
| [File](../../collet-action-file/test/collet/actions/file_operations_test.clj) | `columnar-writes-respect-native-columns-before-publication` compares fresh and existing files and compatible round trips. `columnar-writes-check-native-evidence-through-empty-and-declared-input` rejects an incompatible empty batch with handle, batch and absent declarations. The reader stops at the bad batch, closes once and leaves no file. `untagged-native-batches-skip-absent-input-once` covers both codecs on a single-use input. |

## Memory and reads

With a 384 MiB heap the classifier consumed eight million nils and the
one following batch in 8,000,001 pulls. Live heap after explicit GC was
40 MiB at 0, 2, 4, 6 and 8 million nils. This checks retention of the
consumed prefix. Preserving an ambiguous sequence of actual empty
collections still costs space proportional to those collections.

The unchanged [partition probe](../../dev/partition_bench.clj) held
53 MiB at groups 128, 256, 384 and 512. The 9.4 control exhausted the
same heap before 256. The other heap probes showed the following.

- Writers kept one payload at intermediate checkpoints and zero at
  completion. With mapped single-row batches they held 199 at row 199,
  one at 201 and zero at completion. The lazy and iterator row counts
  matched [all four 9.4 checkpoints](README.md#resource-observations).
- Each 65,536-value list opened one iterator, held 201 source strings at
  each checkpoint and released all of them at completion. Discovery
  generated 224 elements for lazy and managed inputs and 200 for the
  eduction. Each replay checked all 8,192 in order. With 200 lists of
  201 items, the writer opened at 8,258,048 plain or 8,256,000 mapped
  payload bytes, matching 9.4.
- Parallel, queue, JDBC and Lucene each opened and closed once for 512
  inputs. Their live heap ranges were 108–117, 107–109, 104–106 and
  104–107 MiB. Join held 52–54 MiB and slicer and mapper 51–53 MiB.
  Parquet retained one prior batch at each checkpoint.
- All 65 readers in the stream benchmark closed. Passive observation
  opened zero readers. An explicit preview opened, pulled and closed once.
  Scratch flushed 200/4,096/4,096/3,896 rows, staged 263,738 bytes and
  left no files. Join, HTTP and Parquet staged 1,107,624, 39,528 and
  9,985 bytes. Fresh and overwrite pipelines each wrote 20,704 bytes
  with one source scan and a separate verification read. Peak disk
  usage was not sampled.

## Allocation during validation

The first implementation iterated `(vals dataset)` and read each column's
metadata for every native batch. The [writer benchmark](../../dev/writer_bench.clj)
showed roughly 100 KiB of extra calling-thread allocation across 64
one-column batches. TMD already exposes its ordered columns through
`.values`. Looking up each name and element datatype directly avoids
constructing map entries and full metadata. Only mismatches build a
second vector to explain the error.

The local `native-check.clj` probe checks field equality and measures
validation alone. It uses prebuilt 128-row batches, 20,000 warmups and
50,000 calls per measurement. Median allocated bytes per successful check
across three measurements fell from 1,240 to 24 for one column and from
8,000 to 24 for ten columns. This excludes the first description, the
separate decimal checks, I/O and publication.

## Validation

Run the [step 1 commands](README.md) with the same test JVM settings.
For the focused runs use `bb test:module` with the owning module, `-n`
for each test namespace and `-v` for the fully qualified tests above.
Totals overlap.

| Command | Tests | Assertions | Failures | Errors |
|---|---:|---:|---:|---:|
| Focused core checks | 17 | 632 | 0 | 0 |
| Focused file checks | 3 | 114 | 0 | 0 |
| `bb test:module collet-core` | 290 | 2,892 | 32 | 0 |
| `bb test:module collet-action-file` | 66 | 603 | 0 | 0 |
| `bb test:unit` | 631 | 6,372 | 32 | 0 |
| `bb test:integration` | 19 | 270 | 0 | 0 |

Both core and workspace failures match the step 2 test names, contexts,
expected and actual values after normalizing generated IDs and source
positions. There are 24 in `partitioned-lists-can-be-inspected-mapped-and-written`
and eight in `field-rules-survive-composed-transforms`. No tests were
disabled. The three rebuilt JARs for core, the app and the CLI each
matched all 26 core source checksums.

The reflection-enabled reload reported no warnings in the changed code.
Six changed files passed `bb fmt:check --file`. Formatting copies of
`file.clj` showed only unrelated pre-existing differences, which were
left alone. The root clj-kondo configuration reports the same four
warnings and two unresolved bindings in the file test's `with-directory`
macro as before. Supplying the macro's binding form to clj-kondo with
`:lint-as` yielded zero errors and the four existing warnings.

## Benchmark comparison

The [timings](step-3-timings.csv) cover 110 cases with the
[9.4 inputs and JVM settings](README.md#reproduction). Each case ran
three paired JVMs per side, alternating old/new, new/old, old/new.
The old classpath preferred the frozen 9.4 sources. Scripts ran in
parallel with other benchmarks and builds, so elapsed times include
contention. Any script with three medians above the full paired or
historical range for either metric ran again in isolation after the
test suites finished. This selected all 15 scripts.

The [process counters](step-3-process.csv) include startup, warmup
and trials. The partition heap probe reached 315 MiB before a logged
GC and 526.2 MiB maximum resident memory. These measurements do not
isolate native allocations or the continuous peak of live heap.

Each entry gives 9.4 → step 3. The paired columns use the median of
three per-JVM medians. Time is in microseconds. Allocation covers
the calling thread and excludes parallel workers.

| Case | Paired µs | Isolated repeat µs | Paired bytes |
|---|---:|---:|---:|
| partition handle/full | 4,516 → 3,592 | 1,655 → 1,606 | 3,417,088 → 3,417,088 |
| consumer view/parallel | 21,144 → 29,766 | 11,023 → 10,911 | 456,704 → 451,584 |
| review managed | 275 → 324 | 242 → 242 | 658,056 → 658,200 |
| review raw | 751 → 781 | 609 → 653 | 1,178,712 → 1,379,416 |
| stream memory/early | 6 → 7 | 5 → 5 | 7,024 → 8,344 |
| stream memory/full | 37 → 38 | 32 → 32 | 169,336 → 170,712 |
| review lists | 1,627 → 1,842 | 1,275 → 1,339 | 2,162,552 → 2,163,496 |
| review mapped-lists | 1,958 → 1,992 | 1,479 → 1,548 | 3,549,760 → 3,551,392 |
| review long-lists | 1,550 → 1,728 | 1,455 → 1,409 | 3,183,168 → 3,184,112 |
| writer handle/fresh | 10,984 → 9,605 | 6,557 → 6,143 | 1,382,400 → 1,392,640 |
| writer handle/overwrite | 11,440 → 12,491 | 6,552 → 6,159 | 1,380,352 → 1,390,592 |
| writer mapped/scratch | 30,008 → 31,735 | 22,232 → 21,534 | 12,068,864 → 12,068,864 |
| pipeline fresh | 52,766 → 61,658 | 19,450 → 20,478 | 8,387,864 → 8,390,128 |
| pipeline overwrite | 36,118 → 42,952 | 15,054 → 15,705 | 8,343,824 → 8,346,192 |
| writer batch/fresh | 9,330 → 9,486 | 6,465 → 5,739 | 1,332,224 → 1,329,152 |
| parquet fresh | 37,675 → 47,274 | 15,918 → 16,057 | 5,261,240 → 5,269,632 |
| parquet overwrite | 35,358 → 49,970 | 13,497 → 13,607 | 5,252,136 → 5,260,424 |

All three times exceeded the historical range in 92 cases. Only two
also exceeded the slowest concurrent control. Neither repeated in
isolation. Managed-list discovery took 244 → 207 µs and reading nested
structs took 1,640 → 1,565 µs. Individual medians still vary substantially.

All three allocation medians exceeded the paired controls in 50 cases.
Of those, 39 also increased in isolation. Two increases exceeded 1% in
the isolated run. Opening 256 raw readers for one item each added 808
bytes per reader. Stopping an in-memory stream early added 1,112 bytes.
Both measure the [ownership setup cost](step-2.md#allocation-by-input-size)
already present before discovery changed. The raw-reader probe only
opens a cursor, reads one item and closes it. Keep the scope that
protects dependent values. The remaining repeated increases were under
1%, including the native checks on the Parquet path.

### End-to-end Parquet follow-up

The first isolated repeat above took 5.3% longer for fresh output and
4.3% longer for overwrite. We ran two more isolated pairs in alternating
order using the same read → select → map → write workload. The direction
changed between pairs, so the timings do not establish a consistent
slowdown or speedup.

| Output | 9.4 isolated µs | Step 3 isolated µs | Median µs | Median thread bytes |
|---|---|---|---:|---:|
| Fresh | 19,450 / 21,492 / 18,225 | 20,478 / 19,326 / 18,422 | 19,450 → 19,326 | 8,387,936 → 8,388,936 |
| Overwrite | 15,054 / 17,293 / 16,354 | 15,705 / 15,208 / 15,555 | 16,354 → 15,555 | 8,343,840 → 8,344,664 |

## Local reproduction

The ignored directory `target/batch-streaming/step-3-3283d428/` holds
the input snapshot, manifests, diagnostic probes, logs and reporting
scripts. The production manifest SHA-256 is
`3283d428d3b66cb13aeb473aaa76c366aef17ba0ff32968a209e132d942f7662`.
All 87 production, test and benchmark inputs matched the worktree.
The benchmark manifest matches [step 1](README.md#reproduction).
Extracting `raw.tar.gz` alongside `historical.csv`, `report.py`,
`compare.py` and `repeats.py`, then running `python3 compare.py`
followed by `python3 repeats.py`, reproduced both CSV files byte for
byte. Run `python3 pipecheck.py` there for all three isolated pipeline
pairs. The timings CSV includes the first repeat for every case.
