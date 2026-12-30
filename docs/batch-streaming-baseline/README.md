# Batch streaming baseline for completion step 1

Captured on 2026-12-26 against the [completion plan](../batch-streaming.md#completion-plan).
The [seven regression cases](../batch-streaming.md#regression-cases)
fail on the same production sources as the benchmarks. **Two findings
matter for the next steps.** The partition heap probe exhausts a 384 MiB
heap. Keep it with the ownership and replay checks. A compatible native
Arrow file is readable with Apache Arrow but fails through the file action
when the first batch is empty. Keep that round trip with native discovery.

## Regression record

| Command | Tests | Assertions | Failed assertions | Errors |
|---|---:|---:|---:|---:|
| `bb test:unit` with the original test set | 610 | 5,518 | 0 | 0 |
| `bb test:module collet-core` with contracts | 279 | 2,650 | 85 | 0 |
| `bb test:module collet-action-file` with contracts | 64 | 583 | 14 | 0 |
| Six core regressions in isolation | 6 | 344 | 85 | 0 |
| Native columns in isolation | 1 | 94 | 14 | 0 |
| `bb test:integration` | 19 | 270 | 0 | 0 |

The suites overlap. The seven isolated tests passed 339 assertions and
failed 99. Failure locations, case labels, expected and actual values
matched the module runs after normalizing generated function IDs.
Only the seven new vars failed. Core and file each finished their
original unit run before the corresponding regression tests were added.

Run from the root with `JAVA_TOOL_OPTIONS=-XX:TieredStopAtLevel=1` for
tests. Both commands below return a nonzero exit code on 9.4.

```sh
bb test:module collet-core \
  -n collet.batch-contract-test -n collet.core-test -n collet.stream-test \
  -v collet.batch-contract-test/result-shape-is-independent-of-batch-boundaries \
  -v collet.batch-contract-test/failing-list-cells-release-once-before-return \
  -v collet.batch-contract-test/partitioned-lists-can-be-inspected-mapped-and-written \
  -v collet.batch-contract-test/field-rules-survive-composed-transforms \
  -v collet.core-test/parallel-reader-outlives-the-last-worker \
  -v collet.stream-test/borrowed-traversals-keep-cells-readable-until-scope-exit
bb test:module collet-action-file -n collet.actions.file-operations-test \
  -v collet.actions.file-operations-test/columnar-writes-respect-native-columns-before-publication
```

[Core boundary controls](../../collet-core/test/collet/batch_contract_test.clj)
in `discovery-and-sampling-share-one-traversal` passed 150 assertions.
Eighteen combinations cover each pair of layout, declaration location,
list length and byte budget for both direct and aliased names. Each
uses 4,098 rows, two single-use list cells, one reader and an independent
order check. The uneven layout cuts at 199–201 and 4,095–4,097. This
exercises discovery and replay. Actual flush behavior is measured
separately by the collection benchmark. The independent
[fixture](../../test-fixtures/src/collet/test_fixtures.clj) throws on a
second iterator acquisition.

All five changed Clojure files passed `bb fmt:check --file`. Compiling
the tests with reflection warnings enabled reported none on new lines.
The rebuilt core JAR, application uberjar and CLI pod JAR each matched
all 26 core source checksums. Scoped clj-kondo found the same two
unresolved macro bindings and four warnings
as on the snapshot. With the local `with-directory` binding vector
linted as `clojure.core/fn`, the result was zero errors and the same four
warnings. No lint configuration changed.

## Consumer coverage

These are representative test vars from the suites above. Each row
corresponds to the [target matrix](../batch-streaming.md#consumer-test-matrix).
The last column is work still needed for final sign-off. Passing an
existing test proves only the behavior it exercises.

| Consumer | Exercised on 9.4 | Remaining checks |
|---|---|---|
| Stream, schema, Arrow | `managed-reductions-own-each-traversal`, `close-waits-for-open-and-refuses-new-traversals`, `projections-follow-the-current-schema`, `deferred-lists-have-bounded-samples` and the 18 combinations pass. Borrowing fails. | Repeat resource registration counts on failed open, pull and close after the ownership change. Check pure transformations without I/O. |
| Slicer, fold, join | `eager-slicer-consumes-one-logical-traversal`, `physical-fold-decodes-before-grouping-and-aggregation`, `join-discovers-both-schemas-and-replays-only-the-stage` and `joined-readers-close-independently-on-early-exit` pass. Partition replay and field rules fail. | Repeat deferred reads after grouping, flattening and joining. Verify both sides and collision names. Resolve partition retention. |
| Mapper, enrich, stats | `mapper-consumes-untagged-batches-once`, `empty-mapper-stops-before-following-effects`, `mapper-iteration-inherits-only-whole-row-schemas`, `enrich-data-pipeline-test` and `test-calc-stats` pass. | Compare enrich calls and supported stats inputs to materialized controls across empty boundaries. |
| Parallel input | `parallel-limits-outstanding-work-and-preserves-order`, `parallel-branch-failure-stops-reading` and `parallel-waits-for-branches-when-input-realization-fails` pass. The last worker loses its borrow with handle metadata. | Repeat the lifetime checks with one worker and inject a submission failure. |
| Runtime | `wide-iterator-output-is-replayable-and-evaluated-once`, `failed-iteration-closes-and-deletes-the-open-arrow-output` and `scratch-close-drains-all-readers-before-deleting-once` pass. Shape fails through all three entry points. Both writers leak outside-scope cells. | Carry the composed field and replay failures through scheduled iterator output, result flags, lookup and final flush. |
| Parquet, artifacts, Store | `multipart-payload-preserves-logical-rows-and-rejects-corruption`, `failed-physical-write-releases-both-ends-before-aborting-publication` and `task-completion-registers-direct-artifacts-and-derived-lineage` pass. | Read fixed single and multipart v1 inputs, inspect nested public schemas and fail Store completion after writing. |
| File and S3 | `batches-write-one-csv-header-and-sparse-json`, `failed-sinks-release-only-the-current-reader-before-publication`, `parquet-batches-stage-once-and-clean-up-on-early-exit` and `multipart-batches-abort-on-part-failure` pass. Native columns fail locally. | Repeat native evidence, replay and inferred errors through S3 staging. Check EDN and failed publication. |
| HTTP | `pagination-releases-each-reader-and-revokes-pending-pages`, `paginated-arrow-pages-preserve-string-keys-and-empty-results` and `parallel-failure-keeps-http-pages-until-the-reader-finishes` pass. | Read a deferred cell after EOF and compare independent readers and request counts across heterogeneous pages. |
| JDBC | `expand-datasets-keeps-the-classifying-traversal`, `jdbc-fetch-boundaries-and-arrow-file-lifetime`, `jdbc-interrupted-query-releases-its-spill` and `jdbc-json-spill-closes-at-eof-on-error-and-on-abandonment` pass. | Inject a consumed managed cell failure at a fetch boundary and check close ordering with statement and connection failure. |
| Queue and Lucene | `queue-borrows-one-reader-and-stops-at-first-failed-write` and `index-borrows-one-reader-and-preserves-batch-numbers` pass. | Repeat with absent batches and a failure after successful effects. Compare exact labels and write counts. |
| Workbench, fixture I/O, Dash | `passive-preview-never-probes-a-counted-reader`, `preview-borrows-only-a-bounded-cursor`, `fixture-assertion-and-preview-share-a-traversal` and `generic-actions-preserve-dash-classification-and-replace-only-the-asset-graph` pass. | Preview then export the same grouped list. Close scratch while a preview reader is live. |
| CLI pod and packaged app | `runtime-context-uses-the-configured-data-directory` passes. Integration covers `pod-artifact-startup-test`, `packaged-action-catalogues-test` and `pipeline-execution-test`. | Send the same typed empty and populated results through supported transport operations and compare after context restart. |

## Performance and memory

[Timings and allocation](timings.csv) contain **110 measurements** from
15 benchmark modes. Each row keeps the three independent JVM medians
in run order. Time is in microseconds. Allocation covers the calling
thread only. The scripts reporting whole KiB were converted to bytes
at that precision. The process [memory counters](memory.csv) cover
startup, warmup and every case in each process. RSS is macOS maximum
resident set size. The GC column is the highest pre-collection heap
occupancy seen in the GC log. Neither counter isolates native memory.
A post-GC checkpoint measures live heap at that point. No continuous
heap peak or peak disk measurement was made.

| Selected case | Median time, µs | Median allocated bytes |
|---|---:|---:|
| 8,192 rows, handle declaration, fresh Parquet | 6,579 | 1,367,040 |
| Same, overwrite | 6,712 | 1,364,992 |
| Mapped, fresh Parquet | 8,637 | 5,751,808 |
| Mapped, scratch | 21,137 | 12,065,792 |
| Read, select, map, write fresh Parquet | 21,821 | 8,387,240 |
| Same, overwrite | 16,102 | 8,343,336 |
| Partition with handle declaration, full traversal | 1,530 | 3,414,016 |
| Parallel view, 1,024 rows, four workers | 19,331 | 455,680 |
| Inferred short lists | 1,342 | 2,162,408 |
| Mapped lists | 1,552 | 3,549,768 |
| Long lists | 1,405 | 1,613,232 |

These are medians of the three per-JVM medians. The first long-list
JVM allocated 3,183,168 bytes. The other two allocated 1,613,232.
Retain the full spread for comparison. Workspace test and packaging
processes overlapped parts of this run. Use the planned alternating
pairs for performance decisions.

### Resource observations

- **Partition failed three times** at 384 MiB, including two independent
  repeats after the timing series. Each reached 128 groups with 308–309
  MiB live after GC, then exhausted the heap before 256. At 1,536 MiB,
  the same input finished with 308, 566, 824 and 1,082 MiB live at groups
  128, 256, 384 and 512. The larger heap is diagnostic only. This shows
  retention during traversal. It does not identify which reference owns
  the prefix. Require the original 384 MiB probe to finish without growth
  across checkpoints.
- The writer `heap` probe processed 512 batches with 1 MiB markers.
  Each path retained one marker at intermediate checkpoints and zero at
  completion. With one-row batches, mapped writes retained 199 markers
  at row 199, one at 201 and zero at completion. The `rows` checkpoints
  were 38/124/1,204/3,804 live markers for lazy rows and
  30/124/1,204/3,804 for iterator rows at 230/4,420/5,500/8,100.
- Discovery generated 224 elements for lazy and managed inputs and 200
  for the eduction. Each replay verified all 8,192 elements in order.
  The three `lists` cases each opened one iterator, read 65,536 strings,
  held 201 source strings at each checkpoint and ended with zero.
  The 200 × 201 list workload opened its spill at 8,258,048 bytes of
  generated plain payload and 8,256,000 mapped bytes. Both read 40,200
  elements from 200 iterators. Payload and allocation are separate.
- With 512 marked inputs, the parallel, queue, JDBC and Lucene probes
  each opened once and closed once. Their post-GC ranges were 116–119,
  108–110, 105–107 and 105–108 MiB. Join stayed at 52–54 MiB and the
  slicer and mapper probe at 51–53 MiB. The stream benchmark closed all
  65 Parquet readers. The Parquet heap check saw one previous batch
  live at each of its two checkpoints.
- The scratch collection audit flushed 200/4,096/4,096/3,896 rows,
  staged 263,738 bytes and left zero files. The staged join, HTTP and
  Parquet ownership checks recorded 1,107,624, 39,528 and 9,985 bytes.
  The pipeline wrote 20,704 bytes on fresh and overwrite runs with one
  input scan and a separate verification read. Passive Workbench
  observation opened zero readers. Explicit preview opened, pulled and
  closed once.

### Reproduction

The local archive is under `target/batch-streaming/9.4-63c350a9/`
and is ignored by Git. Keep it through the comparison runs. It contains
`baseline.tar.gz` with 173 pre-edit inputs, the original status,
per-file SHA-256 manifests, `raw.tar.gz` with run logs, the resolved
classpath, queue JVM options and the script used to summarize results.
The archive includes untracked Collet sources and benchmarks. It is
specific to this worktree on `d91f9e3d65539548dc5856f9e814feb1a8c145d8`.
The base commit alone cannot reproduce the baseline. Extracting
`raw.tar.gz` in a fresh directory and running the archived `report.py`
there reproduced both CSV files byte for byte. It names the timing
output `results.csv`.

| SHA-256 manifest | Digest of the manifest |
|---|---|
| 71 production files | `63c350a9a76ff1704f1734740dfbd5a000b9a9366a18bf72d10526cd47a2a333` |
| 12 benchmark scripts and the portability fixture | `d0c005991c2e24a751dee917b198bde02581715dee0c986291cf53ce6de91f4c` |
| All 173 inputs | `5b790d231925c4cc6f011b93a0e1ca2df1aa305418a7bbe5717c4942b0a10737` |

The host was an Apple M4 Pro with 24 GiB RAM, macOS arm64, Temurin
25.0.1+8 and Clojure 1.12.8. Each command used a fresh JVM with normal
tiered compilation and a 384 MiB heap unless specified. The timing scripts
perform their own warmup and verification. Each process runs all cases
in that script. The memory CSV uses suffixes 1–3 for timing JVMs.
`repeat` and `again` are the two additional partition failures and
`larger` is the diagnostic run.

| CSV label | Script under [dev](../../dev) and optional argument | Warmup / measured trials |
|---|---|---:|
| writer | `writer_bench.clj` | 12 / 21 |
| pipeline, many, deferred | `writer_bench.clj pipeline`, `many-lists`, `deferred` | 5 / 11, 5 / 11, 30 / 31 |
| review | `review_bench.clj` | 30 / 31 |
| consumer | `consumer_bench.clj` | 4 / 7 |
| partition | `partition_bench.clj` | 1,000 / 151 early, 350 / 151 full |
| parquet, adoption, collection, ownership | `parquet_bench.clj`, `adoption_bench.clj`, `collection_bench.clj`, `ownership_bench.clj` | 5 / 11 |
| join, slicer_mapper | `join_bench.clj`, `slicer_mapper_bench.clj` | 5 / 9 |
| stream | `stream_bench.clj` | 3,000 / 1,001 memory, 5 / 11 Parquet |
| schema | `schema_bench.clj` | 15 / 31 |

For join, the unsuffixed case includes staging through the first full
read. For collection it includes collection and consumption. The
`/stage` and `/collect` rows isolate those phases. Use this Bash setup
in the workspace root to repeat a measurement, with a unique log name
for each invocation. For the frozen side, extract the snapshot separately
and use its source directories before the live ones on the classpath.
Check the source paths printed by the scripts before comparing runs.

```bash
unset JAVA_TOOL_OPTIONS
logs=$(mktemp -d)
cp_collet=$(clojure -Spath)
bb -e '(run! println (get-in (edn/read-string (slurp "collet-action-queue/deps.edn")) [:aliases :test :jvm-opts]))' > "$logs/queue.opts"
run_collet_probe() {
  local label=$1 script=$2 argument=${3:-} heap=${4:-384m} status=0
  local opts=--add-opens=java.base/java.nio=ALL-UNNAMED
  if [[ $script == consumer ]]; then
    opts="@$logs/queue.opts"
  fi
  /usr/bin/time -l java "-Xmx$heap" "-Xlog:gc:file=$logs/$label.gc" \
    "$opts" -cp "$cp_collet" clojure.main "dev/${script}_bench.clj" ${argument:+"$argument"} \
    > "$logs/$label.log" 2> "$logs/$label.err" || status=$?
  echo "$status" > "$logs/$label.status"
  return "$status"
}
run_collet_probe deferred1 writer deferred
run_collet_probe consumer1 consumer
run_collet_probe partitionheap partition heap
```

For the retained-memory series, run `writer` with `heap`, `single`,
`rows` and `lists`. Run `consumer`, `join`, `partition`, `parquet`
and `slicer_mapper` with `heap`. Only the diagnostic partition rerun
used `1536m`. Recheck every affected case against the frozen inputs using
the [final criteria](../batch-streaming.md#completion-criteria).
