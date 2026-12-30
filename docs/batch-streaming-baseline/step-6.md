# Completion step 6 — prefix sizing and consumer checks

[Completion plan](../batch-streaming.md#completion-plan) ·
[9.4 controls](README.md) · [Step 5](step-5.md)

## Prefix sizing

The [step 5 diagnostic](step-5.md#repeated-prefix-sizing) replaced real
widths with a constant to isolate the work. This implementation keeps the
actual measurement. A traversal already has a delayed identity table for
sampled list prefixes. Each nonempty entry now holds its measured width
and an optional continuation. Two equal vectors can still have different
tails. A writer removes the entry when it consumes that prefix. No entry
is needed for an empty vector, whose width is always eight bytes.

The sampler, buffer and chunker share the measurement. Plain scalar rows
use the original size calculation without allocating the table. The
table belongs to one sample, never to the source, schema or list value.
A later physical Parquet conversion measures its own rows.

The [many-list workload](../../dev/writer_bench.clj) writes 200
single-use lists with 201 strings each through scratch handoff. Three
alternating isolated pairs compared the step 5 snapshot directly with
step 6. The table shows medians across the three JVMs for each version.
Every step 6 time was below the fastest step 5 time for the same input.

| Input | Step 5 ms | Step 6 ms | Time change | Step 5 thread bytes | Step 6 thread bytes |
|---|---:|---:|---:|---:|---:|
| Plain | 101.704 | 95.047 | −6.5% | 276,953,832 | 276,183,240 |
| Mapped | 106.427 | 90.419 | −15.0% | 278,097,928 | 276,567,472 |

Every trial checked 200 opens, 40,200 values and 200 returned rows of
201 elements. At writer open the plain sample had read 16,129 values
and 8,258,048 payload bytes. The mapped sample had read 16,125 values
and 8,256,000 bytes. Both opened 81 iterators, as in step 5. The savings
come from reusing measurements with the same sample.

The two sizing tests in [batch-contract-test](../../collet-core/test/collet/batch_contract_test.clj)
first produced eight failures in 36 assertions on step 5. We counted
visits to the original strings by identity, including equal prefixes in
two independent columns. Direct and mapped inputs gave the same counts.

| Strings per column | Standalone visits before → after | Scratch visits before → after |
|---|---:|---:|
| 4 | 28 → 8 | 20 → 8 |
| 201 | 1,400 → 400 | 1,000 → 400 |

`writers-measure-each-sampled-string-once` compares the complete output
including the unsampled element. `two-sampled-columns-share-the-exact-byte-budget`
uses two- and three-byte characters at budgets of 1, 113, 114 and 125
bytes. The two sampled lengths are respectively 1/1, 3/1, 3/2 and 3/3.
Both reads of the complete row agree. The byte target remains a soft
limit for a wide row or the element that crosses the boundary.

## Consumer matrix

These are the additional checks against the [original matrix](README.md#consumer-coverage).
The [owning test suites](../batch-streaming.md#consumer-test-matrix)
also run the earlier controls. The seven original cases use the exact
[step 1 selectors](README.md), including the malformed inputs and cleanup
assertions.

| Consumer | Evidence and result |
|---|---|
| Stream, schema, Arrow | The sizing tests above, `equal-prefixes-keep-their-own-tails`, `managed-values-register-on-consumption-and-unregister-on-close`, `borrowed-traversals-keep-cells-readable-until-scope-exit` and `field-transformations-require-no-reader` cover sampling, both reduction paths, scope exit and pure projection through nested handoff. |
| Slicer, fold, join | `flatten-preserves-deferred-source-columns` and `join-replays-deferred-key-and-value-columns` originally reopened a single-use list. Flatten now shares the finished list with the copied source column. Join stabilizes a deferred key before row serialization and index construction. Both sides open once and replay twice. The existing projection, ordering, fold, grouping, partition, collision and sibling tests run in core. |
| Mapper, enrich, stats | `mapper-copies-dependent-cells-before-lookahead` reads a cell before the reader expires. `enrich-reads-each-item-once` observes zero or two calls. `statistics-consume-logical-columns-once` matches a materialized control across absent, empty and aliased batches. Previously stats failed column lookup or reopened a single-use input. It now keeps the borrowed column buffers through the last metric. |
| Parallel tasks | `parallel-input-outlives-accepted-work` runs one row with one and five workers, then injects a real second submission rejection. The accepted worker exits before the sole close. The original blocked worker, interruption, sibling failure, pull failure and outstanding work tests still run. |
| Standalone, scratch, scheduled runtime | `result-shape-is-independent-of-batch-boundaries`, `field-rules-survive-composed-transforms`, `wide-iterator-output-is-replayable-and-evaluated-once` and `scheduled-iterator-retains-replay-and-validation` check shape, flags, lookup, replay and the final flush. A grouped list of 401 elements survives two reads. Both nested and late replacements report `[:tags 1]` and `:collet.error/arrow-schema-required`. |
| Parquet, artifacts, Store | The archived fixture test below reads both layouts. `nested-rules-stay-private-at-handoff` checks nested descriptors. `persistence-failure-stops-scheduling-and-fails-the-run` now injects the Store failure for both scalar and Parquet output. Neither output becomes visible. |
| File, S3 | Native-column, overwrite, EDN, sparse JSON, CSV and replay checks run in the file suite. `staging-validates-before-opening-the-upload-client` rejects a native type change and an inferred list error before upload, checks successful upload and removes staging on every exit. The separate multipart test checks abort. |
| HTTP | `pagination-spools-pages-before-fetching-the-next` and the reader lifetime tests check the request count, independent readers, a deferred lookup after the last page, replay of all 40 rows and cleanup. |
| JDBC | `jdbc-detaches-cells-before-advancing-the-result-set` checks 1, 2 and 3 rows at fetch size 2. `jdbc-cell-failure-precedes-statement-and-connection-cleanup` injects a cell failure and connection close failure in a test plan. The cell closes first, followed by the result, statement and connection. The primary exception keeps the cleanup failure suppressed. Driver tests cover spill, fallback and cancellation. |
| Queue, Lucene | `queue-stops-at-a-late-failure-across-absent-batches` and `index-ignores-absent-batches-and-keeps-empty-batch-numbers` fail on item three, verify the exact pull and effect order, and close once. Lucene keeps batch labels 0 and 2 across an empty batch. |
| Workbench, fixtures, Dash | `preview-then-export-grouped-lists` checks zero passive opens, one preview, one export and the full 401-element list. Closing scratch revokes an active reader and removes its files. The bounded preview, shared fixture assertion and offline Dash tests also run. |
| CLI and packaged app | `pod-artifact-startup-test` sends empty, populated and empty inputs through the pod and compares both the EDN reply and the saved context. `typed-handoff-across-packaged-restarts` uses the same typed fixtures in two app JVMs sharing one data directory. Reopening the Store finds both completed runs with counts 0 and 2, and no active output references. |

### Ownership and schema boundaries

Mapper takes its current field hints before one-row lookahead can cross
a batch. Only a whole-row return passes those hints to the next writer.
Previously a slicer map adding `:n` discarded the known nested `:group`
type during iteration. The writer then required a new schema at
`[:group :item]`. For that partial schema the runtime presents each
iteration as a single-row batch to the existing mapped resolver. This
preserves the source batch's replacement rules without pre-reading the
iterator. The ordinary output buffer still combines rows. A late
replacement can require its own flush. This adapter adds work only on
the mapped whole-row path.

Finishing a dependent list can require one complete cell. Mapper does
this before advancing a batch reader, JDBC before advancing a record,
flatten before copying the source column and join before using a key
twice. Already materialized vectors are reused. The sample cap applies
to discovery. It does not cap the size of one requested row, a returned
group, the ordered parallel results or the input columns held by stats.

The initial inline `reduce-kv` function in `detach-row` cost 16 bytes
per ordinary JDBC row. A named private reducer avoids creating that
function on each call. The same 200,000 two-field rows used 3,200,000
bytes with the inline function and zero with the final reducer in each
of five warmed passes. These are incremental calling-thread bytes for
the reducer alone. The driver, result maps and output writer still
allocate.

The caller audit found no remaining per-list validation flags, parallel
rule tree, runtime shape probes or separate writer replay table. The
reader opener still tests whether its release hook is identical to the
storage disposer. Registering that exact hook as a reader release would
revoke the backing store while siblings still use it. Cursor borrowing is
decided by the acquisition scope.

### Durable compatibility

An independent JVM with the frozen 9.4 sources wrote six records with
logical `:logical/id` stored as `item_id`, nullable `:label` stored as
`display_text`, and empty or Unicode lists stored as `items`. A second
JVM with step 6 read each artifact twice, compared schemas and logical
values, then changed a byte in a payload and checked
`:collet.error/artifact-corrupt`. A missing key in a sparse TMD row
represents the column's null. The fixtures have schema version 1. The
single-file manifest is version 1 and the three-part manifest is version 2.

Publication and Store completion are separate operations. A failed
private write cleans its staging area. A successful rename followed by
a failed Store transaction can leave an unreferenced published directory.
The test checks that no output reference is visible and dependants do
not run. The existing recovery policy for these directories is unchanged.

## Validation

Tests ran from the repository root with
`JAVA_TOOL_OPTIONS=-XX:TieredStopAtLevel=1`. Counts overlap across commands.

| Scope | Tests | Assertions | Failures | Errors |
|---|---:|---:|---:|---:|
| Seven original regressions, core and file selectors | 7 | 500 | 0 | 0 |
| Two prefix sizing tests | 2 | 36 | 0 | 0 |
| `bb test:module collet-core` | 313 | 3,121 | 0 | 0 |
| `bb test:module collet-action-jdbc` | 18 | 308 | 0 | 0 |
| `bb test:unit` including build tests | 661 | 6,666 | 0 | 0 |
| Final integration suite | 20 | 286 | 0 | 0 |

`bb test:integration` passed before the reducer extraction and the
extra Store assertions. After rebuilding the final artifacts with
`bb verify`, we reran its complete test stage with
`clojure -M:kmono run --M :test:integration -- -i :integration`.
The table gives the final counts. The app integration suite contributed
seven tests and 190 assertions.

The individual file, S3, HTTP, queue and Lucene module runs passed
67/613, 22/186, 41/236, 6/30 and 45/180 tests/assertions respectively
before the final reducer extraction. The full unit and integration
suites cover the same modules after that extraction.

The worktree REPL reloaded the affected sources with reflection
warnings enabled. No changed line introduced a warning. Formatting
passed for all 27 changed Clojure files. Root clj-kondo reported zero
errors and 21 warnings, down from 22 warnings on the same files at
step 5. The previously unused `testing` import is now used.

### Package verification

The core, app and pod JARs each matched all 26 core source hashes.
JDBC and file matched their owning JARs. `bb verify` rebuilt the
packages and stopped on the [existing LLM SDK snapshot](../../collet-action-llm/deps.edn).
Running the repository verifier's checks individually on those
artifacts passed 16 contracts, including both executables and the
Vega golden test. Only the LLM library POM failed. `bb release:plan`
completed and reported the same release blocker. This work does not
change the SDK pin or authorize publication.

## Retention and I/O

The [step 1 probes](README.md#resource-observations) use a 384 MiB
heap. These are post-GC observations and weak reference counts at known
positions. The process measurements below cover a different interval.

| Probe | Observation |
|---|---|
| Untagged nil prefix | 8,000,001 pulls including the final batch. Post-GC heap stayed at 40 MiB at 0, 2, 4, 6 and 8 million nils. |
| Standalone and iterator handoff | 512 batches of 16 rows, with a 256 KiB marker per batch. For plain, mapped and late-replacement input the live counts at 0, 128, 256, 384 and completion were 0, 1, 1, 1 and 0. Standalone used 113–114 MiB. The compiled mapper iteration used 107–110 MiB and read the complete scratch result twice. |
| Mapped singleton batches | Fresh and scratch held 128 then 199 source markers while collecting the sample. At 201, 256 and 384 the count was one, falling to zero at completion. Scratch fell from 157 MiB at 199 to 108 MiB at 201. Ordinary batches held one marker after starting. |
| Deferred lists | All 8,192 elements replayed in order. Chunked lazy and managed sources generated 224 at discovery, the eduction 200. One iterator supplied 65,536 strings. Plain, mapped and managed writers retained 200 at 4,096, 32,768 and 65,535 and zero after completion. |
| Partition | The single-batch [partition probe](../../dev/partition_replay_probe.clj) held one live tail and 63 MiB through 512 groups. The separate batched workload used 53 MiB. |
| Parallel, queue, JDBC, Lucene | Each opened once, pulled 512 batches and closed once. Post-GC heap was 107–118, 106–108, 106–109 and 97–99 MiB respectively. Parallel submissions remain bounded by the worker count. Ordered results still grow with requested output. |
| Slicer, join, Parquet | Slicer and mapper used 51–53 MiB. Join used 52–54 MiB. The detached Parquet probe saw one previous batch at both checkpoints across eight parts. |

Scratch flushed 200, 4,096, 4,096 and 3,896 rows, staged 263,738 bytes
and left no private files. Join, HTTP and Parquet staged 1,107,624,
39,528 and 9,985 bytes respectively. The HTTP probe recorded nine
requests and 17 local page reads. Fresh and overwrite pipelines each
produced 20,704 bytes with a source scan and a separate verification
read. Passive observation opened no readers. Explicit preview opened,
pulled and closed once. The stream probe closed all 65 readers. Staged
bytes and published file sizes do not measure peak disk use.

## Benchmark method

The [timings](step-6-timings.csv) and [process counters](step-6-process.csv)
use the [9.4 inputs, warmups and trial counts](README.md#reproduction).
All 71 production files matched their respective manifests for 9.4,
step 5 and step 6. The 13 benchmark inputs matched step 1. The final
production manifest SHA-256 is
`8df9aa1d91d119fb3fc671a807236f437e756e4d6a9dc6edaeb5f613e528fdce`
on the local `d91f9e3` worktree. This identifies the source contents
including uncommitted changes.

Three alternating pairs ran each of the 15 scripts in fresh JVMs,
starting with 9.4, then step 6, then 9.4. The 90 timing processes
and nine memory probes passed. Builds and tests ran concurrently.
Of 110 cases, 80 exceeded the historical time range in all three
runs. None exceeded the range of its concurrent 9.4 controls in all
three. For allocation, 44 exceeded the historical range and 49 the
paired range. Every script had a flagged measurement.

The largest observed pre-GC heap was 378 MiB in the consumer heap
probe. Peak process RSS reached 988.5 MiB in the second collection
JVM, versus a maximum 945.9 MiB for the paired controls. These readings
include JVM startup, warmup and all cases in a script. Pre-GC sampling
can miss a heap peak. RSS includes heap and native memory. We did not
isolate native allocations. Per-case bytes below cover the calling
thread and exclude worker allocations.

### Isolated measurements

After the builds and tests finished we repeated all 15 scripts, one
JVM at a time. This table shows the first isolated pair, with 9.4 on
the left. The [full results](step-6-timings.csv) include both the
concurrent pairs and this isolated repeat. The [additional pairs](step-6-pairs.csv)
compare selected workloads with both 9.4 and step 5.

| Case | Median µs | Calling-thread bytes |
|---|---:|---:|
| Partition, full declared input | 1,669 → 1,490 | 3,417,088 → 2,915,328 |
| Parallel, view | 13,745 → 14,444 | 455,680 → 455,680 |
| Single lazy list | 209 → 173 | 113,496 → 77,976 |
| Single managed list | 204 → 189 | 297,664 → 262,208 |
| Single eduction | 101 → 113 | 98,528 → 70,256 |
| Logical mapper | 3,448 → 3,020 | 11,346,944 → 10,845,184 |
| Join, declared handle staging | 79,128 → 78,893 | 45,009,920 → 44,937,216 |
| JDBC collection, 4,999 rows | 7,098 → 7,227 | 2,905,704 → 2,908,776 |
| Direct writer, handle, fresh | 6,242 → 6,203 | 1,378,304 → 1,429,504 |
| Direct writer, handle, overwrite | 6,146 → 6,312 | 1,376,256 → 1,416,192 |
| Direct writer, batch, fresh | 5,678 → 5,717 | 1,314,816 → 1,347,584 |
| Direct writer, batch, overwrite | 5,641 → 5,862 | 1,311,744 → 1,345,536 |

Of the 49 paired allocation increases, 42 were also positive in the
isolated pair. Eight exceeded 1%.

* Opening an in-memory reader and stopping early added 1,576 bytes.
  Opening 256 raw readers added 202,752 bytes. Early stop still measured
  5 µs. The [reader scope](step-2.md#allocation-by-input-size) pays
  setup costs even when a consumer reads very little. Keep the scope
  through the last dependent operation.
* The four direct writer cases above added 32–50 KiB. They still check
  each native batch, including typed empties, and hold the reader
  through the final flush. Keep those checks. The corresponding fresh
  and overwrite Parquet adapter allocations grew by 0.26% and 0.25%.
* The explicit-list and long-list cases landed in different JVM
  allocation ranges. With synchronous compilation (`-Xbatch`) the gaps
  fell from 294,112 and 1,571,336 bytes to 1,504 and 1,680 bytes,
  respectively. This reproduces the [step 5 observation](step-5.md#short-and-long-list-allocation).
  In that diagnostic run, staging the declared join added 1,024 bytes
  and collecting JDBC JSON added 5,576 bytes. The normal benchmark
  results use the default compiler settings.

### Three isolated pairs against 9.4

The medians below use the first isolated pair and two more alternating
pairs. The two many-list timing ranges overlap the 9.4 ranges. The
repeatable step 5 slowdown is gone on this workload. Allocation fell
by 3.68 MB for plain rows and 3.73 MB for mapped rows versus 9.4.

| Case | 9.4 µs | Step 6 µs | Change |
|---|---:|---:|---:|
| 200 lists, plain | 95,736 | 95,160 | −0.6% |
| 200 lists, mapped | 96,276 | 94,887 | −1.4% |
| End-to-end pipeline, fresh | 19,620 | 19,693 | +0.4% |
| End-to-end pipeline, overwrite | 15,369 | 15,436 | +0.4% |
| Parquet write, fresh | 15,634 | 15,426 | −1.3% |
| Parquet write, overwrite | 14,264 | 14,497 | +1.6% |
| Short inferred lists | 1,369 | 1,365 | −0.3% |
| Short explicit lists | 1,143 | 966 | −15.5% |
| Mapped lists | 1,518 | 1,285 | −15.3% |
| Long lists | 1,404 | 1,218 | −13.2% |
| Mapper, logical schema | 3,448 | 3,020 | −12.4% |
| Mapper, physical schema | 2,862 | 3,553 | +24.1% |
| Group, schema on reader | 7,356 | 7,785 | +5.8% |
| Full Parquet read | 15,559 | 16,028 | +3.0% |
| Single eduction | 102 | 112 | +9.8% |
| Managed reduction | 245 | 264 | +7.8% |
| 256 single-row reader scopes | 613 | 709 | +15.7% |

The reader setup cost reproduced in all three pairs. This is 96 µs
per 256 opens and closes, or 0.375 µs per traversal. The direct step 5
comparison was 706 → 701 µs. We retain the ownership checks introduced
earlier. For the separate 4,096-row slicer map, 9.4 measured 655–748 µs
and step 6 measured 691–726 µs. The step 5 comparison had medians of
589 → 691 µs, with overlapping ranges and identical median allocation
of 552,920 bytes. That test uses a materialized dataset without list
sampling.

### Longer warmup

Six cases had all three isolated times above their 9.4 ranges.
We repeated just those operations with more warmup in one additional
JVM per version for each group of scripts. The following diagnostics
use different trial counts and leave the three-pair results above intact.

| Case | Warmups | Trials | 9.4 µs | Step 6 µs |
|---|---:|---:|---:|---:|
| Mapper, physical schema | 125 | 101 | 2,610 | 2,578 |
| Group, schema on reader | 60 | 51 | 4,806 | 4,900 |
| Full Parquet read | 25 | 51 | 12,409 | 12,444 |
| Single eduction | 300 | 151 | 45 | 39 |
| Managed reduction | 300 | 151 | 261 | 264 |
| 256 single-row reader scopes | 300 | 151 | 173 | 188 |

The mapper and eduction differences reversed. The full read, grouping
and managed reduction gaps fell to 0.3%, 2.0% and 1.1%. Each Parquet
run closed all 305 opened readers. The extra setup for independent
reader scopes persisted, including 204,800 more bytes for 256 scopes.
Keep the lifetime guarantees even for short reads.

On the two-scalar-column mapper fixture, the longer step 5 run took
2,459 µs. To isolate the cost of checking for reader-dependent cells,
we alternated the step 6 check with an identity function in a separate
JVM using only that fixture. Across three pairs of 101 trials after
75 warmups, medians were 2,487 µs without the check and 2,546 µs with
it. This works out to about 7 ns per row. The full physical mapper
allocated 501,760 fewer bytes per 8,192 rows than 9.4 in every standard
pair. Keep the check before lookahead because a deferred cell can
become unreadable when its reader advances.

## Local reproduction

The ignored directory `target/batch-streaming/step-6-8df9aa1d/` holds
the 103 checked inputs, source and test diffs against step 5, manifests,
verification scripts and raw logs. The archived compatibility inputs
and their producer are in `raw.tar.gz` and `fixture.clj`. The same
directory contains the iterator marker probe, the nil-prefix probe and
the inline versus named reducer diagnostic.

To reproduce the tables in a separate directory, extract `raw.tar.gz`
beside the Python reporting scripts and `historical.csv`. Run
`python3 compare.py`, `python3 repeats.py` and `python3 pairs.py` in
that order. `python3 evidence.py` checks resource counters and suite
totals. `python3 sync.py` shows the synchronous compiler diagnostics.
`python3 diag.py` reports the longer warmup and mapper checks.
Extracting the archive into a clean directory and running the reporting
scripts reproduced all three CSV files byte for byte.
The [step 1 instructions](README.md#reproduction) describe the benchmark
commands and what each counter measures.
