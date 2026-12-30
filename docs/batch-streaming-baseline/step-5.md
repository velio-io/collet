# Completion step 5 — field validation

[Completion plan](../batch-streaming.md#completion-plan) ·
[9.4 controls](README.md) · [Step 4](step-4.md)

All seven original regression cases now pass. Step 4 reproduced eight
failures in `field-rules-survive-composed-transforms`. A map added an
unrelated field after partition. It kept the group descriptor but lost
the root metadata that told the writer to reject numbers in an inferred
string list. In both standalone and scratch output, new and replaced
fields at group sizes 100 and 128 returned `["ok" "42"]`. All eight
now report `:mixed-values` at `[:tags 1]`.

## One rule per field

- [Schema](../../collet-core/src/collet/schema.clj) attaches
  `:collet.schema/rule` to an inferred string or string-list field in
  the traversal description. Declared fields retain the codec's normal
  conversions. Projection and mapping reuse unchanged fields. Replacement
  preserves the reserved physical name and invalidates the old type.
  Partition wraps the child fields unchanged. Join renaming and
  nullability updates keep the rule with the corresponding field.
- [Arrow](../../collet-core/src/collet/arrow.clj) freezes the description
  from the same bounded sample. A key-only hint after freezing can
  require a stricter check on a previously declared string field.
  Only that batch gets the replacement rule. The writer keeps its
  prepared types, nullability and nested names. It checks strings as it
  writes them. Inferred records still reject unexpected keys.
- [Partition](../../collet-core/src/collet/actions/slicer.clj) checks
  late replacements while forming the group, before the input batch
  boundary disappears. One-shot lists finish on the current reader.
  A stored vector keeps its identity. The persistent inferred rule
  travels with the nested field through later transformations.
- [Runtime](../../collet-core/src/collet/runtime.clj) flushes any pending
  ordinary rows before emitting a late replacement in bounded chunks.
  This can add a flush at a change of rules. It keeps declared siblings
  and subsequent batches eligible for conversion. Explicit output
  columns control writing. The input declaration still controls decoding.
- [Parquet](../../collet-action-file/src/collet/actions/file.clj) passes
  the batch description through IPC staging. Spills export a public v1
  schema without internal rules. A materialized task result reuses
  that public schema when the writer preserved its shape.

The root `strict-lists` tree, per-value `strict?` markers, list metadata
transfer and checking eductions are gone. The existing pending-list table
continues to own unfinished reads. Validation never changes its keys.

## Regression evidence

The [core contract tests](../../collet-core/test/collet/batch_contract_test.clj)
exercise both writers with the same fixture shapes.

| Test | Observation |
|---|---|
| `field-rules-survive-composed-transforms` | Select, partition again and unrelated map agree. Declared and explicit string controls convert as before. |
| `late-validation-leaves-values-alone` | Late vectors and single-use lists keep their identity. A marker on the input value cannot override a declaration. |
| `late-validation-is-local-to-the-replaced-field-and-batch` | Direct and grouped writes check one changed cell. Both neighboring batches and an untouched sibling retain their conversions. The managed list produces two items and closes once. Valid input runs the mapper 202 times for 202 rows. |
| `partition-validates-late-values-before-losing-batch-boundaries` | A group spanning the change rejects the bad item even without a writer. |
| `joined-group-keeps-its-child-rules-after-rename` | A nullable right-side group renamed after a collision still rejects the invalid inner list at its logical field and index. |
| `nested-rules-stay-private-at-handoff` | Compare the task description, IPC readback, scratch artifact and scratch reader with the expected v1 descriptors. |
| `retained-dataset-has-only-the-public-schema` | A scheduled task returns a materialized dataset directly. Its nested fields equal the public description. |
| `pending-mapped-list-keeps-its-tail` | A row pushed outside the sample by the byte limit still writes all 401 values. |

The [file tests](../../collet-action-file/test/collet/actions/file_operations_test.clj)
cover scalar replacements and late or nested list failures in Parquet.
They verify the path and reason, directory contents and existing
destination bytes.

The first expanded run exposed value replacement and a metadata flag
affecting declared data. A later test caught a separate leak of the
internal rule through the in-memory result. This path bypasses the
artifact reader, so checking the manifest alone missed it.

## Writer retention

An intermediate Parquet loop held the lazy head in a closure. With
128 batches still reachable the writer reached 362 MiB live and then
exhausted the 384 MiB heap. Restoring `run!` released the consumed
prefix. All nine memory workloads were rerun after the fix.

The same experiment on standalone results exposed retention already
present in step 4. Using `run!` alone there still held the head.
Standalone and scratch now share `advancing-reducer`. Its callback
captures an advancing iterator instead of the original lazy sequence.
The matching comparison used 512 batches of 16 rows and a 256 KiB
marker per batch. Both plain and mapped datasets gave these counts
after explicit GC.

| Checkpoint | 128 | 256 | 384 | After close |
|---|---:|---:|---:|---:|
| Step 4 live batches | 128 | 256 | 384 | 0 |
| Step 5 live batches | 1 | 1 | 1 | 0 |

At batch 384 the live heap fell from 203 MiB to 107 MiB. The
[standalone probe](../../dev/standalone_writer_probe.clj) also exercises
a late list replacement. The [partition probe](../../dev/partition_replay_probe.clj)
detects retention of completed lists within one dataset.

```sh
clojure -J-Xmx384m -M:dev dev/standalone_writer_probe.clj
clojure -J-Xmx384m -M:dev dev/partition_replay_probe.clj
```

With development instrumentation, the standalone probe held one batch
at each intermediate checkpoint and none after close across all three
modes. The partition probe held one completed list and 63 MiB live at
all six checkpoints through group 512.

## Validation

Use the [step 1 settings](README.md#reproduction) for tests.
The focused run combines the [25 checks from step 4](step-4.md#validation)
with the original field-rule case and six new core tests above. Counts across commands overlap.

| Command | Tests | Assertions | Failures | Errors |
|---|---:|---:|---:|---:|
| Focused core checks | 32 | 863 | 0 | 0 |
| `bb test:module collet-core` | 303 | 3,017 | 0 | 0 |
| `bb test:module collet-action-file` | 67 | 613 | 0 | 0 |
| `bb test:unit` | 645 | 6,503 | 0 | 0 |
| `bb test:integration` | 19 | 270 | 0 | 0 |

All 26 core source checksums matched the core, app and CLI JARs.
The file adapter matched its owning JAR. The first workspace test
and integration builds overlapped an edit to `runtime.clj` and failed
while generating the action catalogue. The counts above come from
rerunning both commands on the frozen sources.

The final runtime and file adapter were reloaded with reflection warnings
enabled. No changed line produced a reflection warning. Eight files passed
`bb fmt:check --file`. Formatting copies of `file.clj` showed only the
existing differences outside the change. Root clj-kondo checks found the
same four warnings and two unresolved test macro bindings as before.
Supplying the binding form for `with-directory` with `:lint-as` left the
four warnings and zero errors. The new standalone probe linted cleanly.

## Late-replacement comparison with step 4

Each trial mapped and wrote 4,296 rows through `handle-task-result`.
The first 200 kept their declared list. The remaining 32 batches each
replaced 128 values with lists of four elements, including a null.
Each trial checked 4,296 mapper calls, exactly 16,384 produced elements
for the eduction and all decoded rows in order. Decoding took place
outside the measurement. Each side ran 12 warmups and 21 trials in
three alternating JVM pairs. Other work overlapped the runs.

| Replacements | Step 4 µs | Step 5 µs | Median calling-thread bytes | Change |
|---|---:|---:|---:|---:|
| Vector | 6,567 / 9,190 / 6,445 | 6,122 / 7,327 / 6,483 | 5,915,584 → 5,430,992 | −8.2% |
| Eduction | 6,756 / 13,329 / 6,542 | 5,705 / 6,538 / 5,963 | 9,412,504 → 7,578,424 | −19.5% |

Allocation fell in every pair. A vector keeps its original identity.
An eduction no longer needs a second checking eduction. The writer
applies a batch's field rules to the already prepared Arrow types.

## Resource observations against 9.4

- The 384 MiB partition workload held 53 MiB live at groups 128, 256,
  384 and 512. The 9.4 run exhausted the same heap before group 256.
- Parquet and scratch kept one previous payload in the multi-row batch
  probe and zero after completion. For single-row mapped batches they
  kept 199 at row 199, one at 201 and zero at completion. The lazy and
  iterator row counts matched [step 1](README.md#resource-observations).
- Each 65,536-value list opened one iterator. Plain, mapped and managed
  inputs held 200 strings at the three checkpoints, then zero. The
  8,192-item workload generated 224 elements for lazy and managed
  inputs and 200 for eductions before replay. It checked the full
  sequence in order. With 200 lists of 201 elements, payload bytes at
  writer open were 8,258,048 plain and 8,256,000 mapped.
- Parallel, queue, JDBC and Lucene each opened and closed once for 512
  inputs. Live heap ranged over 115–117, 112–115, 98–100 and 98–101 MiB.
  Join held 52–54 MiB. Slicer and mapper held 51–53 MiB. The Parquet
  probe retained one previous batch at each checkpoint.
- The stream workload closed all 65 readers. Passive observation
  opened none. Preview opened, pulled and closed once. Scratch flushed
  200/4,096/4,096/3,896 rows, staged 263,738 bytes and left no files.
  Join, HTTP and Parquet staged 1,107,624, 39,528 and 9,985 bytes.
  Fresh and overwrite pipelines each wrote 20,704 bytes. The source
  scan and verification read were separate. These counts measure
  staging and published sizes. Peak disk use was not sampled.

## Comparison with 9.4

The [110 cases](step-5-timings.csv) use the
[step 1 inputs and settings](README.md#reproduction). All 90 timing
JVMs and nine heap probes completed on the frozen inputs. The three
pairs ran 9.4 first, step 5 first, then 9.4 first. Benchmarks and
builds overlapped. All three new medians exceeded the historical range
in 69 timing cases and 42 allocation cases. Against the concurrent
controls the counts were three and 44 respectively. Every script had
at least one such case, so we repeated all 15 scripts after the builds
and tests finished, one JVM at a time.

The [process counters](step-5-process.csv) cover JVM startup through
measurement. Partition reached 316 MiB before a logged collection and
542.0 MiB maximum resident memory. The single-list probe reached
195 MiB and 666.7 MiB respectively. Live heap at the post-GC checkpoints
is reported above. We did not continuously measure peak live heap or
isolate native allocation.

Each entry shows 9.4 → step 5. Paired values are the medians of the
three per-JVM medians. The isolated column shows the first isolated
pair. Allocation covers the calling thread only.

| Case | Paired µs | Isolated µs | Paired bytes |
|---|---:|---:|---:|
| partition handle/full | 2,690 → 1,771 | 1,623 → 1,501 | 3,417,088 → 2,917,376 |
| consumer view/parallel | 24,921 → 20,523 | 14,881 → 12,045 | 456,704 → 454,656 |
| deferred lazy | 473 → 348 | 229 → 162 | 113,496 → 82,568 |
| deferred managed | 460 → 305 | 209 → 167 | 297,664 → 266,800 |
| deferred eduction | 162 → 149 | 98 → 104 | 98,528 → 70,224 |
| many plain | 114,175 → 122,990 | 96,331 → 102,301 | 279,866,288 → 276,953,176 |
| many mapped | 109,850 → 127,368 | 95,428 → 106,724 | 280,304,296 → 278,099,088 |
| partition untyped/full | 3,038 → 1,792 | 1,662 → 1,594 | 3,614,720 → 3,113,984 |
| review managed | 281 → 350 | 238 → 259 | 658,056 → 658,216 |
| review raw | 698 → 961 | 592 → 661 | 1,164,376 → 1,383,512 |
| stream memory/early | 5 → 7 | 5 → 5 | 6,992 → 8,328 |
| stream memory/full | 35 → 35 | 32 → 32 | 169,184 → 170,696 |
| review lists | 1,477 → 1,498 | 1,373 → 1,308 | 2,162,544 → 2,164,232 |
| review explicit-lists | 1,270 → 1,615 | 1,156 → 1,059 | 2,153,272 → 2,218,152 |
| review mapped-lists | 1,726 → 1,869 | 1,474 → 1,291 | 3,549,648 → 3,034,472 |
| review long-lists | 1,529 → 1,532 | 1,199 → 1,180 | 1,613,232 → 3,182,288 |
| writer handle/fresh | 10,007 → 8,977 | 6,139 → 6,154 | 1,358,848 → 1,402,880 |
| writer handle/overwrite | 10,955 → 9,978 | 6,220 → 6,263 | 1,356,800 → 1,400,832 |
| writer mapped/scratch | 23,175 → 23,160 | 20,182 → 19,033 | 12,066,816 → 12,050,432 |
| pipeline fresh | 33,067 → 36,033 | 20,310 → 19,817 | 8,388,752 → 8,382,384 |
| pipeline overwrite | 34,818 → 25,213 | 15,562 → 15,298 | 8,344,664 → 8,339,776 |
| writer batch/fresh | 7,898 → 7,976 | 5,679 → 5,566 | 1,323,008 → 1,335,296 |
| writer batch/overwrite | 8,295 → 8,112 | 5,653 → 5,679 | 1,320,960 → 1,333,248 |
| parquet fresh | 23,729 → 23,650 | 16,868 → 16,662 | 5,262,200 → 5,275,008 |
| parquet overwrite | 24,803 → 24,050 | 14,363 → 14,149 | 5,252,920 → 5,265,608 |

### Checking the outliers

Two of the three paired timing increases repeated on the first isolated
run. The mapped workload with 200 lists took 11.8% longer and reading
4,096 structs took 4.4% longer. Stopping an in-memory stream early
took 5 µs on both sides. Fresh and overwrite pipelines were faster
in that pair, by 2.4% and 1.7% respectively.

Of the 44 paired allocation increases, 40 repeated in the first
isolated pair. Five of those exceeded 1%.

- Stopping an in-memory stream early added 1,432 bytes. Opening 256
  raw readers for one item each added 204,800 bytes. Both pay the
  [ownership setup cost](step-2.md#allocation-by-input-size) even
  when there is very little data. Keep the scope through the last
  dependent read.
- Fresh and overwrite Parquet writes with a declaration on the batch
  added 14 and 15 KiB over 9.4. Compared with the isolated results
  from [step 4](step-4-timings.csv), both were within 2 KiB. Keep
  validation of every native batch, including empties, and the
  pending-read scope. A declaration on the handle cost an extra
  27 and 42 KiB over 9.4 in isolation. Those paired ranges overlapped.
- Explicit lists added 294,112 bytes in the first isolated pair. We
  repeated the short and long lists together with the timing outliers.

The next table shows the medians across three alternating isolated
pairs, including the first one above.

| Case | 9.4 → step 5 µs | Calling-thread bytes |
|---|---:|---:|
| many plain | 97,121 → 105,652 | 279,867,000 → 276,953,008 |
| many mapped | 95,428 → 111,269 | 280,297,640 → 278,097,144 |
| review read-struct | 1,696 → 1,771 | 4,477,264 → 4,477,824 |
| review lists | 1,349 → 1,357 | 2,162,408 → 2,164,224 |
| review explicit-lists | 1,149 → 964 | 2,153,272 → 2,447,384 |
| review mapped-lists | 1,486 → 1,291 | 3,559,240 → 3,263,864 |
| review long-lists | 1,420 → 1,221 | 1,613,376 → 3,184,704 |
| review raw | 592 → 665 | 1,164,376 → 1,367,128 |
| stream memory/early | 5 → 5 | 6,992 → 8,424 |

The struct read changed direction across pairs. The early-stop timing
was unchanged at this resolution. Raw readers took 73 µs more per
256 opens and closes, consistent with the extra setup described above.
For 200 single-use lists with 201 strings each, scratch output took
8.8% longer for plain input and 16.6% longer for mapped input.
Both were slower in all three pairs. Calling-thread allocation fell
by 2.91 and 2.20 MB respectively. Each trial verified 200 opens,
40,200 values and all 200 output rows.

### Separating steps 4 and 5

For the list and struct cases we ran three more alternating isolated
pairs with the [step 4](step-4.md) sources. All 71 control source
checksums matched that snapshot. The table shows the medians across
the three pairs.

| Case | Step 4 → step 5 µs | Calling-thread bytes |
|---|---:|---:|
| many plain | 103,573 → 106,307 | 276,952,848 → 276,953,096 |
| many mapped | 110,944 → 111,581 | 278,147,128 → 278,096,784 |
| review read-struct | 1,815 → 1,678 | 4,477,792 → 4,477,824 |
| review lists | 1,425 → 1,291 | 2,163,496 → 2,164,232 |
| review explicit-lists | 1,163 → 1,058 | 2,154,360 → 2,447,520 |
| review mapped-lists | 1,516 → 1,308 | 2,972,456 → 3,264,008 |
| review long-lists | 1,336 → 1,248 | 3,183,968 → 3,184,704 |
| review raw | 659 → 703 | 1,363,032 → 1,383,512 |

The mapped 200-list workload was faster in two pairs and slower in
one. Its median rose 0.6% and allocation fell 50,344 bytes. The plain
workload was slower in three pairs with a 2.6% higher median and a
248-byte allocation increase. That workload has no mapper or replacement
fields. The much larger difference from 9.4 is already present in the
step 4 control.

### Repeated prefix sizing

In 9.4, `SampledList` cached its estimated width alongside the unread
iterator. Since step 4, `sample-list` counts bytes as it reads. The
batch or row buffer then calls `estimated-bytes` on the immutable
prefix. That walks its strings again, once for each buffer that sizes
the row. It does not advance the source or run the mapper again.

The diagnostic `width.clj` runs only the 200-list workload. Its strings
are all 512 ASCII bytes. For a sampled vector of those strings the
diagnostic uses the equivalent size `8 + 520 × count` and leaves other
estimates unchanged. Three fresh JVMs used the usual warmup and trial
counts. Plain and mapped samples still generated 16,129 and 16,125
elements before writer open. All output and traversal checks passed.

| Input | Step 5 median µs from the step 4 comparison | Fixed-width diagnostic µs | Diagnostic median thread bytes |
|---|---:|---:|---:|
| Plain | 106,307 | 76,850 / 79,307 / 78,384 | 274,276,168 |
| Mapped | 111,581 | 74,927 / 77,066 / 97,184 | 274,649,008 |

The diagnostic isolates substantial work in prefix sizing. It ran
separately, so the exact speedup on arbitrary data is unknown. Keep
the general byte estimate and the 8 MiB target. Step 6 should check
whether the sampler can pass its measured width directly to the
buffer without attaching state to a value or expanding the pending
read lifetime. Reject any change that alters the sample boundary,
including two columns sharing the remaining budget.

### Short and long list allocation

The 4,096 explicit short lists took less time but allocated about
294 KB more than 9.4 in all three isolated pairs. Both allocation
levels also appeared in the step 4 comparison on the same step 5
sources. Long lists varied between 1.61 and 3.18 MB, including on
9.4. We checked JVM sensitivity with two diagnostic pairs on the
unchanged [review workload](../../dev/review_bench.clj). Each column
shows 9.4 → step 5 calling-thread bytes.

| Case | Escape analysis disabled | Synchronous compilation |
|---|---:|---:|
| Explicit lists | 2,543,560 → 2,544,920 | 2,153,416 → 2,154,920 |
| Mapped lists | 3,996,168 → 3,404,824 | 3,559,264 → 2,971,256 |
| Long lists | 3,183,784 → 3,185,592 | 1,613,376 → 1,614,920 |

The difference for explicit and long lists fell below 2 KiB in both
diagnostics. This is consistent with differences in JVM optimization.
The higher allocation on default settings is real and remains in the
reported medians. Keep the single encoder pass and the default JVM
settings. The diagnostic flags `-XX:-DoEscapeAnalysis` and `-Xbatch`
were applied separately to `review1` and `review2` in the archived
`jit-*` directories.

## Local reproduction

The ignored directory `target/batch-streaming/step-5-4597a7dc/` holds
the input snapshot, manifests, diagnostic probes, logs and reporting
scripts. The production manifest SHA-256 is
`4597a7dcbfcfc071fa8c1c331bb89099c2a289db03b69de88ce7e7f3a6da20cf`.
All 88 production, test and benchmark inputs matched the worktree.
The benchmark manifest matches [step 1](README.md#reproduction).

Extract `raw.tar.gz` alongside `historical.csv`, `report.py`, `compare.py`
and `repeats.py`. Running `python3 compare.py` followed by
`python3 repeats.py` reproduced both CSV files byte for byte. They
include the first isolated pair for every script. Run `python3 extra.py`
and `python3 compare4.py` for the additional pairs against 9.4 and
step 4 respectively. The directory also contains `late.clj` and
`standalone.clj` for the step 4 comparisons.
