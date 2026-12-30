# Completion step 4 — inference and replay

[Completion plan](../batch-streaming.md#completion-plan) ·
[9.4 controls](README.md) · [Step 3](step-3.md)

The original [replay case](../../collet-core/test/collet/batch_contract_test.clj)
reproduced all 24 failures on the step 3 sources. Six combinations of
eager or streamed partition with lazy, managed or single-use lists each
returned 401 values on the first read and 200 on the second. Mapping
and encoding then saw only the prefix. All 36 assertions in that test
now pass.

## What owns each value

1. [Stream](../../collet-core/src/collet/stream.clj) samples each
   deferred cell once. Both pull discovery and push buffering charge
   list columns against the same remaining byte allowance. The limits
   remain 200 records, 200 inspected items per list, an estimated 8 MiB
   and 4,096 rows per write batch.
2. [Schema inference](../../collet-core/src/collet/schema.clj) receives
   plain immutable prefixes. It reduces each list to one element
   descriptor and rejects empty, mixed or nested evidence as before.
   The iterator-backed `schema/SampledList` type is gone.
3. A traversal that has unfinished reads allocates a local identity map
   on demand. Equal prefixes may have different tails. The prefix
   vector's identity distinguishes them without hashing any list content.
   The writer scope binds this table so the existing [Arrow encoder](../../collet-core/src/collet/arrow.clj)
   can remove a pending read and drain the prefix and iterator in order.
   No iterator is attached to a schema, a dataset cell or a callback row.
   The owner of a managed reader still releases it on failure or early exit.
4. [Partition](../../collet-core/src/collet/actions/slicer.clj) uses a
   separate table on each traversal. A group reuses stable values and
   finishes reader-dependent cells while the parent is available. The
   finished vector belongs to that group. A requested eager result still
   holds all its groups. Standalone schema inspection and eager partition
   open local resource scopes even outside a task.

The [runtime](../../collet-core/src/collet/runtime.clj) and
[Parquet file adapter](../../collet-action-file/src/collet/actions/file.clj)
keep their existing publication and cleanup protocols. A late validation
marker currently changes the vector's identity. `stream/with-list-meta`
moves the pending read with that change. Remove this helper with the
marker when step 5 moves the check to the field description.

## Regression evidence

All the following tests live in
[`collet.batch-contract-test`](../../collet-core/test/collet/batch_contract_test.clj).

| Test | Check |
|---|---|
| `partitioned-lists-can-be-inspected-mapped-and-written` | Read twice, compute the length and verify the decoded values in order. |
| `inference-sees-only-bounded-immutable-evidence` | Standalone and scratch handoffs give inference a 200-item vector. Chunked sources can have generated 224 values at that point. Each source produces exactly 401 items in total. |
| `partition-detaches-only-the-requested-group` | Request one group from two lists in a single batch, close the reader and read the first list twice. The second list produces zero items with a declaration and only the sample without one. |
| `partition-keeps-stable-values-and-detaches-late-cells` | Preserve vector and lazy sequence identity. Detach single-use and managed lists after row 200, including the final close. |
| `discovery-releases-managed-cells-without-a-task` | Check success and inference failure for standalone inspection and both partition modes. |
| `equal-prefixes-keep-their-own-tails` | Two list columns share 200 equal values but have distinct final items. Check both writers with the default and one-byte budgets. |
| `pending-mapped-list-keeps-its-tail` | The byte limit leaves a replacement pending in the next batch. Validation and both writers retain all 401 values. |
| `buffered-rows-never-return-truncated-cells` | Read the entire single-use value returned by a buffer without a spill. |

## Group retention

The [new probe](../../dev/partition_replay_probe.clj) puts 512 groups in
one dataset. Each list generates a unique 256 KiB string just after the
200-item sample. Weak references count how many of those strings remain
reachable after explicit GC. The ordinary partition probe uses separate
batches and could not expose retention within one input dataset.

```sh
clojure -J-Xmx384m -M:dev dev/partition_replay_probe.clj
```

| Live tail strings after group | 32 | 128 | 200 | 256 | 384 | 512 |
|---|---:|---:|---:|---:|---:|---:|
| Intermediate implementation with a cached vector per sampled cell | 32 | 128 | 200 | 201 | 201 | 201 |
| Group-owned vectors | 1 | 1 | 1 | 1 | 1 | 1 |

The intermediate version grew from 59 to 102 MiB live. The final version
held 52 MiB at every checkpoint on the benchmark classpath and 63 MiB
under the development CLI with dev mode enabled. Both use a 384 MiB
heap. TMD's column preparation and chunked row traversal could also
access later groups early. The sparse overlay supplies the known datatype
and missing bitmap, and row traversal uses the dataset's iterator.

## Resource checks

- The original partition heap workload held 53 MiB at groups 128, 256,
  384 and 512. The 9.4 control exhausted its 384 MiB heap before 256.
- Writer batch probes retained one payload at intermediate checkpoints
  and zero at completion. Mapped single-row inputs held 199 at row 199,
  one at 201 and zero at completion. The lazy and iterator row counts
  matched [all four 9.4 checkpoints](README.md#resource-observations).
- The plain, mapped and managed 65,536-value list probes each opened
  one iterator. They held 200 source strings at 4,096, 32,768 and
  65,535 items and zero at completion. Both 9.4 and step 3 held 201
  at the intermediate checkpoints.
- Parallel, queue, JDBC and Lucene each opened and closed once for 512
  inputs. Their live heap ranges were 112–117, 110–112, 99–101 and
  99–102 MiB. Join held 52–54 MiB and slicer and mapper 51–53 MiB.
  Parquet retained one prior batch at each checkpoint.
- On the 8,192-element list workload, the lazy and managed producers
  generated 224 elements before writing. The eduction generated 200.
  Replay checked all 8,192 values in order. With 200 lists of 201 items
  the writer opened after 8,258,048 plain or 8,256,000 mapped payload
  bytes, matching 9.4. Payload bytes exclude the JVM's object overhead.
- The stream benchmark closed all 65 readers. Passive observation opened
  none. Explicit preview opened, pulled and closed once. Scratch flushed
  200/4,096/4,096/3,896 rows, staged 263,738 bytes and left no files.
  Join, HTTP and Parquet staged 1,107,624, 39,528 and 9,985 bytes.
  Fresh and overwrite pipelines each wrote 20,704 bytes. The verification
  read is separate from the source scan. Peak disk use was not sampled.

## Validation

Use the [step 1 test settings](README.md) and `bb test:module collet-core`
with `-n` for each namespace and `-v` for each fully qualified test.
The focused run combines the [17 earlier checks](step-3.md#validation)
with the eight replay tests above. Counts overlap across commands.

| Command | Tests | Assertions | Failures | Errors |
|---|---:|---:|---:|---:|
| Focused core checks | 25 | 748 | 0 | 0 |
| `bb test:module collet-core` | 297 | 2,972 | 8 | 0 |
| `bb test:module collet-action-file` | 66 | 603 | 0 | 0 |
| `bb test:unit` | 638 | 6,448 | 8 | 0 |
| `bb test:integration` | 19 | 270 | 0 | 0 |

All eight failures in both runs belong to
`field-rules-survive-composed-transforms`. The test contexts, expected
values and actual values matched step 3 after ignoring source positions
and generated IDs. The unrelated map still loses the inferred list
rule in step 5's regression case. No tests were disabled. The app ran
the same 85 tests with 1,506 assertions this time and 1,510 in step 3.
Core gained seven tests and 80 assertions.

The core, app and CLI JARs each matched all 26 core source checksums.
Reloading with reflection warnings enabled reported none in the changed
code. Seven files passed `bb fmt:check --file`. Formatting copies of
`file.clj` showed only the pre-existing differences outside the change.
Scoped clj-kondo checks found zero errors and the same warning about a
`cond` fallback in `runtime.clj` as before.

## Benchmark comparison

The [110 cases](step-4-timings.csv) used the
[9.4 inputs and JVM settings](README.md#reproduction). Each case ran in
three pairs of fresh JVMs, alternating 9.4 first, step 4 first, then
9.4 first. All 90 timing runs and nine memory probes completed. We
excluded preliminary runs that overlapped code edits. The paired runs
overlapped builds and other benchmarks. All three timings exceeded the
historical range in 69 cases and the concurrent control range in seven.
All three allocation medians exceeded the concurrent control range in
44 cases. At least one case per script exceeded a historical or paired
range, so all 15 scripts qualified for an isolated repeat.

[Process counters](step-4-process.csv) include startup, warmup and
trials. Partition reached 315 MiB before a logged GC and 507.9 MiB
maximum resident memory. The single-list probe reached 221 MiB and
666.2 MiB respectively. Neither measure isolates native allocation or
the continuous peak of live heap. The post-GC observations above measure
retention at specific checkpoints.

Each entry shows 9.4 → step 4. Paired values are the medians of the
three per-JVM medians. The isolated column shows the first isolated
pair. Allocation covers the calling thread and excludes worker threads.

| Case | Paired µs | Isolated µs | Paired bytes |
|---|---:|---:|---:|
| partition handle/full | 4,465 → 2,117 | 1,572 → 1,475 | 3,418,112 → 2,915,328 |
| consumer view/parallel | 19,482 → 21,630 | 13,154 → 14,804 | 456,704 → 453,632 |
| deferred lazy | 468 → 598 | 217 → 162 | 113,496 → 82,232 |
| deferred managed | 537 → 601 | 199 → 174 | 297,664 → 264,864 |
| deferred eduction | 441 → 526 | 113 → 103 | 98,528 → 69,888 |
| many plain | 111,623 → 123,821 | 97,871 → 101,981 | 279,866,368 → 276,953,192 |
| many mapped | 111,299 → 133,716 | 99,788 → 106,394 | 280,297,832 → 278,152,368 |
| partition untyped/full | 3,231 → 2,459 | 1,522 → 1,574 | 3,615,744 → 3,113,984 |
| review raw | 681 → 823 | 713 → 670 | 1,178,712 → 1,381,464 |
| stream memory/early | 6 → 6 | 5 → 5 | 6,992 → 8,264 |
| review lists | 1,650 → 1,363 | 1,348 → 1,302 | 2,162,408 → 2,455,960 |
| review mapped-lists | 2,081 → 2,240 | 1,669 → 1,284 | 3,549,728 → 3,264,928 |
| review long-lists | 1,705 → 1,497 | 1,310 → 1,131 | 1,613,376 → 1,614,320 |
| writer handle/fresh | 12,253 → 10,534 | 6,159 → 6,205 | 1,355,776 → 1,370,112 |
| writer handle/overwrite | 12,867 → 9,644 | 6,239 → 6,340 | 1,353,728 → 1,368,064 |
| writer mapped/scratch | 28,178 → 26,804 | 20,561 → 20,241 | 12,065,792 → 12,070,912 |
| pipeline fresh | 33,365 → 54,928 | 20,137 → 19,448 | 8,388,096 → 8,389,944 |
| pipeline overwrite | 25,139 → 50,779 | 15,282 → 15,744 | 8,343,880 → 8,345,728 |

Discovery for 8,192-item lists allocated 27.5% less for lazy inputs,
11.0% less for managed inputs and 29.1% less for eductions. These
figures measure discovery only. Each trial verified the full replay
after measurement. Reducing the element descriptions avoids allocating
a descriptor vector and distinct set for each list. Iterating dataset
rows directly also removed about 500 KiB per full partition traversal.

The many-list workload allocated 2.9 MB less for plain rows and 2.1 MB
less for mapped rows. Its first isolated runs took 4.2% and 6.6% longer.
The paired ranges overlapped. End-to-end Parquet timing moved in
opposite directions for fresh and overwrite outputs in isolation.
Neither workload establishes a general speedup.

### Isolated follow-up

Five of the seven timing outliers were slower in the first isolated
pair. We ran two more alternating pairs for all seven and the list
cases, one JVM at a time. Here are the medians across the three
isolated pairs, again 9.4 → step 4.

| Case | Isolated µs | Calling-thread bytes |
|---|---:|---:|
| review lists | 1,352 → 1,302 | 2,162,544 → 2,163,488 |
| review explicit-lists | 1,221 → 1,091 | 2,153,272 → 2,154,352 |
| review mapped-lists | 1,603 → 1,331 | 3,549,736 → 2,972,656 |
| review long-lists | 1,310 → 1,156 | 3,183,024 → 1,614,448 |
| review raw | 712 → 746 | 1,178,712 → 1,397,848 |
| schema 2/untyped/select | 528 → 540 | 1,716,224 → 1,717,248 |
| schema 2/canonical/map | 1,929 → 1,949 | 5,875,712 → 5,876,736 |
| schema 2/untyped/map | 1,765 → 1,779 | 5,772,288 → 5,773,312 |
| schema 20/canonical/select | 399 → 496 | 1,718,272 → 1,719,296 |
| ownership http | 11,446 → 10,977 | 87,099,824 → 87,105,312 |
| ownership parquet | 14,873 → 15,353 | 5,386,856 → 5,389,640 |

Short-list allocation rose by about 287 KiB in two concurrent step 4
runs. In isolation the difference stayed within 1.2 KiB per 4,096 rows
for both inferred and explicit lists. Mapped-list allocation fell by
16.3% in isolation. For long lists the 9.4 runs varied between 1.61 and
3.18 MB, as in [step 1](README.md#performance-and-memory). Step 4 also
produced both values across the concurrent runs. The isolated difference
on long lists is insufficient evidence of a stable improvement.

The two selection cases and staged Parquet reads were slower in all
three isolated comparisons with 9.4. The largest median difference was
20-column selection, 399 → 496 µs. Selection and mapping in this probe
read scalar columns, bypassing list sampling, grouping and encoding.
We checked the same four cases in three more alternating pairs against
the step 3 snapshot. Every case changed direction between pairs. The
20-column time returned to 399 µs, and the allocation differences were
at most 1 KiB.

| Case | Step 3 → step 4 isolated µs | Step 3 → step 4 thread bytes |
|---|---:|---:|
| 2 untyped columns, select | 558 → 545 | 1,716,224 → 1,716,224 |
| 2 canonical columns, map | 1,963 → 1,968 | 5,876,736 → 5,875,712 |
| 2 untyped columns, map | 1,767 → 1,730 | 5,773,312 → 5,772,288 |
| 20 canonical columns, select | 395 → 399 | 1,719,296 → 1,718,272 |

The staged Parquet read benchmark includes staging, partial and full
reads, replay and disposal. Its 3.2% higher isolated median against
9.4 concerns the whole reader lifecycle. This step changes the file
writer. The staged read still closed three readers and used 9,985
staging bytes. Retain the reader ownership checks.

### Allocation costs

Of the 44 allocation increases above the paired range, 40 also increased
in the first isolated pair. Five exceeded 1% in that pair.

- Opening 256 raw readers for one item each added 188,416 bytes. Stopping
  a memory stream early added 1,304 bytes. These probes pay the
  [ownership setup cost](step-2.md#allocation-by-input-size) and do
  no list sampling. Retain the scope through the last dependent read.
- Fresh and overwrite Parquet writes with a handle and overwrite with a
  declaration on the batch added 22,528, 23,552 and 13,312 bytes.
  Absolute allocation stayed within the [step 3 ranges](step-3-timings.csv).
  To isolate this step's cost, we called `call-with-writer-samples` with
  `realized?` as the callback. A scalar write left the table unallocated.
  The delay and dynamic binding cost 848 bytes per scope in three runs
  of 50,000 calls after 20,000 warmups. The control allocated zero.
  Keep this fixed cost once per write so the encoder can use the owning
  traversal's pending reads without attaching them to values.

## Local reproduction

The ignored directory `target/batch-streaming/step-4-8ad7c74e/` contains
the input snapshot, manifests, diagnostic probes, logs and reporting
scripts. The production manifest SHA-256 is
`8ad7c74efe0eddd4fd7c08a17e6bb62e649edda9cd40bfe773cde707709b5108`.
All 86 production, test and benchmark inputs matched the worktree.
The benchmark manifest matches [step 1](README.md#reproduction).
Extracting `raw.tar.gz` alongside `historical.csv`, `report.py`,
`compare.py` and `repeats.py`, then running `python3 compare.py`
followed by `python3 repeats.py`, reproduced both CSV files byte for byte.

Run `python3 extra.py` and `python3 compare3.py` beside those scripts for
the additional isolated comparisons. The archive also contains
`scope.clj` and the allocation probe output. The timing and process
CSVs include the first isolated pair for every script.
