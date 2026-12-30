# Final consumer review

[Completion criteria](../batch-streaming.md#completion-criteria) ·
[Consumer coverage](step-6.md) · [Frozen 9.4 controls](README.md)

## What changed after step 6

The additional cases first ran against the step 6 sources. The core
selection recorded 59 failed assertions and 31 errors across 44 tests.
Queue and Workbench each had one failed assertion. These counts include
multiple input shapes for the same defect.

| Boundary | Regression and control | Decision |
|---|---|---|
| Empty prefix | `actions-preserve-logical-rows-after-empty-prefixes` compares a dataset with a physical alias alone and after nils, a vector, an eduction or a shapeless batch. | Use the traversal that established the shape. Preserve untouched vectors, including EDN values. |
| Bounded lookahead | `nil-values-do-not-expand-mapper-lookahead` and `nil-values-do-not-expand-preview-lookahead` count pulls from unchunked producers. | Stop at two items for mapper and 100 for explicit preview. Use a [batch view](../actions.md#mapper) for ambiguous lazy batch sources. |
| Reader failure | `classification-failure-releases-standalone-reader`, `managed-rows-close-on-append-failure` and `preview-closes-standalone-rows` create their readers outside the task. | Transfer one hook with the traversal. Release on failed acquisition, failed append, failed assertion or early preview exit. A failing close stays suppressed on the original error. |
| Reusable output | `reusable-cells-outlive-their-source` reads each 401-element list twice after close, with and without a declaration, across seven consumers. | Finish each required deferred cell before its owner exits. Share unchanged columns. Partition finishes only the requested group. |
| Run lookup | `retained-dataset-replays-after-publication` reads short and long single-use cells twice. | Keep an artifact reference for datasets containing deferred object cells. Rebuild the dataset at explicit lookup. Ordinary stable datasets keep the existing fast path. |
| Mapped fields | `eager-operations-respect-mapped-batch-boundaries` covers an addition on row two and a replacement on row 201. | Merge sampled field descriptions before combining batches. Check each local replacement while its batch is identifiable. The invalid element reports `:mixed-values` at `[:tags 1]`. Unchanged declared strings still support conversion. |

The [core contracts](../../collet-core/test/collet/batch_contract_test.clj),
[mapper](../../collet-core/test/collet/actions/mapper_test.clj),
[queue](../../collet-action-queue/test/collet/actions/queue_test.clj) and
[Workbench](../../collet-app/test/collet/workbench_data_test.clj) own these
tests. The public action parameters, artifact layouts and schema version
remain unchanged.

The first eager implementation also read all 401 elements of an unrelated
list for sum and row count. The four failing cases in
`aggregates-leave-unused-cells-unopened` now read zero elements. Fold
and stats project the needed columns before sampling or copying cells.

## Retained memory

Run the [consumer probe](../../dev/consumer_boundary_probe.clj) with
`clojure -J-Xmx384m -M:dev dev/consumer_boundary_probe.clj`. It keeps
results reachable, calls GC at checkpoints and counts weak references.
Both the command above and a second run with the workspace classpath
and `-XX:TieredStopAtLevel=1` gave the same live counts.

* The first discovery change accidentally held a lazy head across the
  prefix loop. Eight million leading nils raised post-GC heap from 40 to
  95 MiB. Computing the limit before the call, initializing the vector
  reference before the moving tail and capturing only the release hook
  restored 40 MiB at every two-million-item checkpoint. Both short probes
  retained one of 256 nodes when the first row arrived.
* Fold and order each consumed 512 batches with a 1 MiB marker behind each
  list. Each had one live source marker after 128, 256 and 384 batches and
  zero at completion. Fold never opened the list. Order evaluated each
  list once and returned values that could be read twice.
* Eight live runs each had an 8 MiB marker behind a list on row 4,097.
  Zero markers remained before lookup and after two reads per run. Each
  lookup requested the complete dataset. Its memory scales with the
  returned rows.
* The [standalone writer](../../dev/standalone_writer_probe.clj) and its
  iterator variant each held one batch at intermediate checkpoints
  and zero after completion. The [partition probe](../../dev/partition_replay_probe.clj)
  kept one live tail at every checkpoint through 512 groups.

These are measurements of retained input. The [8 MiB target](../arrow.md#inference-and-ambiguity)
controls sampling and buffering. A complete row, list, group or sorted
result can exceed it. A producer can also allocate an entire chunk for one pull.

## Column traversal cost

The first correct fold projected columns by building a name sequence and
walked the dataset's map entries to find dependent cells. With 8,192
scalar rows split into 32 batches this took 642 KiB on the calling thread,
up from 557 KiB on 9.4. Holding rows constant and increasing the batch
count exposed the cost.

The [fold fixture](../../dev/slicer_mapper_bench.clj) groups by bucket,
counts rows and sums IDs. A diagnostic run used the reader declaration,
50 warmups and 51 trials per layout. These are medians in KiB.

| Batches | Original projection | Check the key set | Also walk the column values directly |
|---:|---:|---:|---:|
| 2 | 91 | 87 | 83 |
| 32 | 642 | 589 | 562 |
| 128 | 995 | 783 | 695 |

Use the existing TMD map views to check membership and scan columns.
Request ordered names only when selecting a subset. Read column metadata
when a field has a local rule or a changed column needs to be stored.
This keeps the same close scope and requires no cache.

In the standard three-pair run, median allocation was 566 KiB for
reader and logical fold, 9 KiB above 9.4. Physical fold added 8 KiB.
The small cost retains projection and checks every batch for deferred
object cells. All three mapper layouts saved 490 KiB each versus 9.4.

## Validation

The frozen worktree is based on `d91f9e3`. The SHA-256 digest of its
71-file production manifest is
`dbdbdcdac306147384496dcf67edd66f1f8762e3521876670c33a5c38121cf0c`.
All 13 [benchmark and fixture inputs](README.md#reproduction) matched
the original controls. Package commands used
`JAVA_TOOL_OPTIONS=-XX:TieredStopAtLevel=1`. Counts overlap across commands.

| Check | Tests | Assertions |
|---|---:|---:|
| [Original seven regressions](README.md#regression-record) | 7 | 500 |
| Core follow-up cases, shape controls and prefix sizing | 10 | 294 |
| `bb test:module collet-core` | 320 | 3,355 |
| `bb test:module collet-action-queue` | 7 | 32 |
| `bb test:module collet-app -n collet.workbench-data-test` | 13 | 70 |
| `bb test:unit` including build tests | 671 | 6,905 |
| `bb test:integration` | 20 | 286 |

All of the above passed with zero failures and errors. The worktree
REPL reloaded 21 namespaces with reflection warnings
enabled. The existing diagnostics in `artifact.clj` and Workbench
`wire.clj` were unchanged. All 14 edited Clojure files passed formatting.
Root clj-kondo reported zero errors and the same five warnings as before
this pass. The new probe added no warnings.

The 9.4 [artifact fixtures](step-6.md#durable-compatibility) included a
single file and a three-part result. Both returned the six expected rows
twice, including aliases, nulls and lists. Corrupting the first part of
each private copy raised `:collet.error/artifact-corrupt`.

### Package verification

The integration command rebuilt the two executables. Both included all
26 current core source files and the current Workbench data namespace.
It did not build the optional queue library. After the full build in
`bb verify`, all 26 core hashes matched again in core, app and pod. File,
JDBC and queue matched their respective library JARs. The Workbench data
namespace matched both executables.

The one open check remains the [LLM SDK snapshot](../../collet-action-llm/deps.edn).
`bb verify` rejects the LLM library POM. Running the repository verifier's
checks independently on the same packages passed 16 contracts, including
the app, pod and Vega golden check. The only failure was the LLM POM.
`bb release:plan` reports the existing requirement to publish the SDK
fix and replace `0.6.4-collet.1-SNAPSHOT`. This refactoring leaves the
dependency and the release gate unchanged.

## Benchmark method

The [9.4 commands and trial counts](README.md#reproduction) ran with a
384 MiB heap and normal tiered compilation. All 90 timing processes
and nine memory processes passed. Three alternating JVM pairs covered
110 cases. Builds and tests ran concurrently with the first three pairs.

The largest observed pre-GC heap was 378 MiB for the writer and consumer
memory probes. Peak process RSS reached 937.7 MiB on the final code and
961.2 MiB on the 9.4 controls. Heap samples can miss peaks. RSS covers
startup, warmup, heap and native memory for an entire process. Native
allocation was not measured separately. Per-case allocations cover the
calling thread and exclude worker threads.

* Each of parallel, queue, JDBC and Lucene opened one reader, read 512
  batches and closed once. Each early Parquet reduction left zero readers
  open. Each stream timing process opened and closed 65 readers.
* Single lists of 65,536 values retained 200 source strings at the three
  checkpoints and zero at completion. Discovery requested 200 elements
  from the eduction and generated 224 for the chunked inputs. All 8,192
  elements replayed in order.
* Join, HTTP and Parquet staged 1,107,624, 39,528 and 9,985 bytes
  respectively. Scratch wrote batches of 200, 4,096, 4,096 and 3,896
  rows, staging 263,738 bytes. All collection cases left zero private
  files after scope exit. These counters measure the staged files.
  Peak filesystem usage was not measured.

As in [step 6](step-6.md#isolated-measurements), the explicit and long
list fixtures showed different allocation regimes during JIT compilation.
In a separate pair with `-Xbatch`, the respective deltas fell from
294,112 and 1,571,336 bytes to 1,360 and 1,824 bytes. The synchronous
compiler run also saved 587,960 bytes for mapped lists. Keep the
standard measurements and use this diagnostic only to explain the gap.

### Isolated repeats

The [timings](final-timings.csv) include all three pairs and one isolated
pair for each affected script. The [process measurements](final-process.csv)
record the 99 initial JVMs and 26 isolated JVMs. A repeat was required
if all three medians exceeded the maximum historical or paired control.
This triggered 13 of the 15 scripts. Join and partition needed no repeat.

For elapsed time, 67 cases exceeded the historical range. Only three
exceeded the paired controls. None of those three was slower in the
isolated pair. The table gives medians from the isolated pair. Timings
in a single pair can vary. For example, parallel input was slower here
and faster in each of the three concurrent pairs.

| Workload | 9.4 µs | Final µs | 9.4 calling-thread bytes | Final bytes |
|---|---:|---:|---:|---:|
| Managed reduction | 278 | 254 | 658,064 | 658,200 |
| In-memory full read | 33 | 33 | 169,168 | 170,520 |
| Parquet early stop | 4,926 | 4,769 | 189,872 | 191,424 |
| 200 lists, plain | 96,403 | 94,391 | 279,866,136 | 276,183,152 |
| 200 lists, mapped | 93,261 | 89,270 | 280,297,560 | 276,566,992 |
| Single lazy list | 228 | 178 | 113,496 | 77,976 |
| Single managed list | 208 | 169 | 297,664 | 262,208 |
| Single eduction | 100 | 99 | 98,528 | 70,256 |
| Fold, reader declaration | 805 | 819 | 570,368 | 579,584 |
| Logical mapper | 3,121 | 3,417 | 11,346,944 | 10,845,184 |
| Parallel, view | 10,111 | 11,541 | 455,680 | 458,752 |
| Pipeline, fresh | 20,124 | 18,806 | 8,387,992 | 8,364,504 |
| Pipeline, overwrite | 15,727 | 15,725 | 8,343,952 | 8,320,592 |
| Parquet write, fresh | 15,168 | 15,795 | 5,261,536 | 5,275,024 |
| Parquet write, overwrite | 14,438 | 14,367 | 5,252,352 | 5,265,592 |

For allocation, 46 cases exceeded the paired range. Of these, 45 still
allocated more in isolation and 11 exceeded 1%. They cover fold, explicit
lists, JDBC JSON collection, direct writers and short reader lifetimes.
The [column checks](#column-traversal-cost) account for the fold cost.
The four direct writers added 28–53 KiB to check native columns and
keep readers alive through the final flush. An early read added 1,504
bytes. Opening 256 independent readers added 202,752 bytes, or 792 bytes
each. Keep those [ownership guarantees](step-2.md#allocation-by-input-size).

JDBC JSON collection added 125,688 bytes in the isolated pair. With
synchronous compilation that fell to 5,768 bytes (0.2%). The full JSON
operation including consumption saved 114,224 bytes in that diagnostic.

With 300 warmups and 151 trials in three additional alternating pairs,
managed reduction had a median of 265 µs on both versions. Opening 256
independent readers took 177 → 195 µs. A longer stream run measured
31 → 32 µs for a full memory read (10,000 warmups and 3,001 trials)
and 3,898 → 3,970 µs for early Parquet stop (25 warmups and 51 trials).
Both JVMs closed all 305 Parquet readers. Retain the reader scope even
when the caller reads a single item.

## Local reproduction

The ignored directory `target/batch-streaming/final-dbdbdcda/` holds
the manifests, `inputs.tar.gz`, the raw logs in `raw.tar.gz` and the
reporting scripts. Extract the raw archive beside the scripts in a fresh
copy of that directory. Run `python3 compare.py` and `python3 repeats.py`
to regenerate both CSVs. The join and partition repeat columns are blank
because neither script crossed the repeat threshold. Run `python3 evidence.py`,
`python3 resources.py`, `python3 totals74.py` and `python3 sync.py` to
check the counters, test totals and synchronous compilation diagnostics.
