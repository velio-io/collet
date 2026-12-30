# Batch streaming in Collet

Use this guide when an action reads more data than fits in memory, a transform
changes the columns of a dataset, or a task passes results to another task.
The running example follows sales rows from a source to a consumer. It shows
where a reader opens, when the schema becomes available, and what must stay
alive until the last value has been used.

**For most consumers**, open one `stream/with-cursor`, discover the
input once, and consume the returned `:batches` inside that scope.
If all you need is a running total over a known column, use
`stream/reduce-batches` directly.

| I want to… | Start here |
| --- | --- |
| Read Parquet, select columns and export CSV | [A pipeline example](#a-pipeline-example) |
| Understand what lives where | [Mental model](#mental-model) and [architecture](#architecture) |
| Read a few rows or compute an aggregate | [Traversal](#traversal) |
| Adapt a reader or manage temporary files | [Ownership](#ownership) |
| Infer columns, handle aliases or preserve nulls | [Schema discovery and replay](#schema-discovery-and-replay) |
| Add a transform or group rows for bulk requests | [Transforming batches](#transforming-batches) |
| Implement a sink or return a task result | [Writing and publication](#writing-and-publication) |
| Investigate high memory use or missing data | [Memory budget](#memory-budget) and [troubleshooting](#troubleshooting) |
| Verify a change | [Testing](#testing), [benchmarks](#benchmarks) and [completion criteria](#completion-criteria) |

## A pipeline example

This task assumes `sales.parquet` has columns named `id` and `units`.
It opens the file for batch reads, selects the two columns in that order
and writes a CSV with a header. Run it in a directory where the destination
is safe to write.

```edn
{:name :export-sales
 :actions
 [{:name :load
   :type :collet.actions.file/read
   :params {:path "./sales.parquet" :as :batches :batch-size 512}}
  {:name :project
   :type :slicer
   :selectors {sales [:state :load]}
   :params {:sequence sales :apply [[:select {:columns [:id :units]}]]}}
  {:name :export
   :type :collet.actions.file/sink
   :selectors {rows [:state :project]}
   :params {:input rows :file-name "./sales.csv" :format :csv :csv-header? true}}]}
```

The selectors pass the batch handles between actions. The sink drives
the read. Changing `:batch-size` changes how many rows the Parquet reader
can return at once. It leaves the CSV's logical records unchanged.

* For one remote object, use [S3 batch reads](actions.md#reading-large-parquet-files).
  Collet stages the object once. Budget local disk for that copy.
* For one action call per row, open the source in the task's `:setup` and
  pass it to [mapper](actions.md#mapper). Opening it inside the iterator's
  `:actions` can repeat the download on each iteration.
* For one request per group of rows, put `[:partition {:size 100 :as :items}]`
  after the projection and feed that result to mapper. [Group size](#partition-across-batches)
  is independent of the file reader's batch size.
* For a downstream task, return the projected handle and declare the
  dependency in `:inputs`. The [runtime](#task-results) owns the handoff.

## Mental model

A **dataset** is a column-oriented `tech.v3.dataset` (TMD) value. A **batch**
is a unit of delivery, usually one dataset. A **source** is a handle that
knows how to open a reader. A **cursor** advances one reader through one
traversal. An open reader may depend on a file, network response, native
buffer or another cursor.

```text
source handle                       lifetime of the input or staged copy
  ├─ traversal A → reader A → batch 1 → stop early → close A
  └─ traversal B → reader B → batch 1 → batch 2 → finish values → close B
close source → release any remaining readers → dispose of owned storage
```

A view can be read twice only if its opener can produce two independent
readers. Wrapping the same iterator in a function leaves it single-use.
A cursor has one position. Taking its first batch, then handing the cursor
to another consumer, gives that consumer the remainder. A lazy sequence
over a cursor can also hold the head of everything realized so far.

A **schema** describes the ordered fields of the current data. It can be
known on the handle, discovered when the reader opens, or carried by a batch.
A list inside a row can itself be lazy. The reader may still be needed after
the last batch has been pulled.

### Architectural invariants

1. **One traversal per input per read.** Classify and discover on the
   traversal you will consume. Forward the returned data, including any
   prefix already inspected. A different batch layout must give the same
   logical rows for a row-wise operation.
2. **The acquiring scope owns the final close.** A nested consumer borrows
   a scoped cursor. Finish dependent cells, workers and the final write
   before releasing its reader. Release readers before their storage.
3. **Sampling preserves replay.** Inference sees a bounded prefix. Every
   sampled row and list element must reach the consumer exactly once and
   in order. A value advertised as reusable must survive a second read.
4. **Fields describe the current output.** Carry unchanged descriptors,
   including aliases and nullability. Project removed columns away and
   resolve new or replaced fields. Validate late data against the chosen
   output contract.

## Architecture

The diagram traces a columnar task result. A pipeline can also end at a
row consumer or a file sink without publishing a dataset artifact.

```text
file / S3 / HTTP / JDBC / artifact
              │
              ▼
        source → cursor + schema → transform → derived source
                                                  │
                           ┌──────────────────────┼─────────────────┐
                           ▼                      ▼                 ▼
                     row consumer           file / S3 sink      task result
                                                                    │
                                                           temporary Arrow IPC
                                                                    │
                                                           published artifact
                                                                    │
                                                             Store reference
```

| Owner | Put this responsibility here |
| --- | --- |
| [`collet.schema`](../collet-core/src/collet/schema.clj) | Pure schema grammar, normalization, inference over evidence, projection, reconciliation and field rules. |
| [`collet.stream`](../collet-core/src/collet/stream.clj) | Shape classification, readers, cursors, scoped release, sampling and replay, byte estimates, buffering and spill lifecycle. Keep format and action policy outside this layer. |
| [`collet.arrow`](../collet-core/src/collet/arrow.clj) | Bind discovery to inference, decode physical keys and values, prepare fields, validate and read or write Arrow IPC. |
| [`collet.parquet`](../collet-core/src/collet/parquet.clj) | DuckDB scans, external Parquet types and conversion between IPC and Parquet. Call this layer with paths and format options. |
| [`collet.artifact`](../collet-core/src/collet/artifact.clj) | Run-owned paths, parts, manifests, integrity checks, scalar EDN, atomic publication and removal. |
| [`collet.runtime`](../collet-core/src/collet/runtime.clj) | Interpret task results, choose retention, coordinate scratch and scheduled output, and complete tasks in the Store. |
| [Slicer](../collet-core/src/collet/actions/slicer.clj), [join](../collet-core/src/collet/actions/join.clj), [mapper](../collet-core/src/collet/actions/mapper.clj) and optional actions | Domain transformations, transport, staging policy, codec-specific checks and external effects. |
| [Workbench](workbench.md) | Explicit previews, fixtures and inspection of scratch results. Passive observation leaves sources unopened. |

For example, the file action decides whether a local path is safe to scan
directly. Parquet knows how to scan it. Stream coordinates readers and invokes
the supplied disposal function. Only the artifact layer knows how a run's
published directory is laid out. This separation lets a standalone file
read reuse the codec without constructing a pipeline or a Store.

## Traversal

Run the Clojure examples in order in the [worktree REPL](repl-workflow.md).
The examples use logical keys, including the namespaced key `:sale/id`.
The two batches contain one and two rows respectively.

```clojure
(require '[collet.actions.slicer :as slicer]
         '[collet.arrow :as arrow]
         '[collet.schema :as schema]
         '[collet.stream :as stream]
         '[tech.v3.dataset :as ds])

(def sales-schema
  (schema/normalize
   {:version 1
    :fields [{:key :sale/id :name "sale_id" :type :int64}
             {:key :units :name "units" :type :int64}]}))

(defn sales-batches []
  [(ds/->dataset [{:sale/id 1 :units 4}])
   (ds/->dataset [{:sale/id 2 :units 2}
                  {:sale/id 3 :units 5}])])

(def sales
  (stream/view sales-batches (stream/schema-meta {:rows-count 3} sales-schema)))
```

### Reduce without collecting

For a known logical column, reduce each batch directly. This avoids
constructing a row map for every sale. The initial value defines the result
for empty input. Return `(reduced result)` to stop at a batch boundary.

```clojure
(defn total-units [source]
  (stream/reduce-batches
   (fn [total batch] (reduce + total (:units batch)))
   0 source))

(assert (= 11 (total-units sales)))
```

`stream/reduce-batches` acquires and releases its traversal. Its two-argument
form uses the first batch as the initial accumulator and calls the reducing
function with zero arguments for empty input. Prefer an explicit initial
value for a summary. For a multi-step read, scope the entire operation
with `stream/with-cursor`.

### Read one logical value and stop

A physical column named `sale_id` can represent the application key
`:sale/id`. Prepare the decoder once per description. `stream/rows`
flattens datasets lazily and returns the dataset's own row maps, which
can be sparse. Decoding applies the schema's names and value conversions.

```clojure
(defn first-sale-id [source]
  (stream/with-cursor [cur source]
    (let [{:keys [columns physical? batches]} (stream/discover-batches cur)
          decode (or (arrow/input-decoder columns physical?) identity)]
      (some-> (stream/rows batches) first decode :sale/id))))

(def physical-sales
  (stream/view #(vector (ds/->dataset [{:sale_id 7 :units 3}]))
               (stream/declared-meta sales-schema)))

(assert (= [1 7] (mapv first-sale-id [sales physical-sales])))
```

This consumer needs only an ID. It returns the scalar while the cursor is
open. For rows with deferred lists, finish the required values in the
scope. Returning `(take 10 (stream/rows cur))` would postpone work until
after close. A vector of row maps can still contain lazy cells.

### Choose the entry point

| Input or operation | Use | Important detail |
| --- | --- | --- |
| Known dataset or batch source | `stream/with-cursor` or `stream/reduce-batches` | An already scoped cursor is borrowed at its current position. |
| Untagged task result | `stream/classify-input` | Dispatch on `:shape` (`:value`, `:rows` or `:batches`) and consume **the returned `:data`**. |
| Adapter that only needs the prepared data | `stream/writer-input` | Returns the data from classification. Avoid inspecting the original again. |
| Dataset batches to rows | `stream/rows` | Its optional second argument converts one batch to rows. Use it for batch-local work before flattening. |
| Reader metadata without pulling a batch | `stream/reader-meta` on a cursor | Opening the underlying reader can perform I/O. |
| Passive inspection | `stream/batch-source?`, `stream/schema` on a handle, `(:rows-count (meta source))` | Unknown counts and schemas are valid. `count` on a view counts batches and may read every one. |
| Java iterator interop | `stream/open-cursor` | Releases on exhaustion. Explicitly close on early exit. Use a scoped cursor when values can depend on the reader after exhaustion. |

A tagged view advertises `:ds-seq` even when empty. Writers can scan an
ambiguous prefix of nils on an untagged sequence to determine its shape.
A nil **batch** is absent. A nil **record** inside a record batch reaches
validation. Nil and false **values** in a scalar sequence are data.
Do not globally remove nils to make a source look tabular.

Mapper limits ambiguous lazy lookahead to two items, and explicit Workbench
preview to 100. If the shape is still unclear at that limit, they preserve
the values. Give a lazy producer of datasets a `stream/view` so even a long
empty prefix has an unambiguous meaning. Producers that realize chunks
can do more work internally than the consumer requests.

### Handle empty input

| What the consumer receives | Where to find the shape |
| --- | --- |
| An external Parquet file with no rows | A zero-row dataset carries the native names and types. |
| An empty published dataset | The handle carries the schema and zero row count. The traversal yields no batches. A CSV sink can still write a header. |
| Empty HTTP pagination | An empty tagged collection identifies batch input without inventing fields. |
| A typed partition with no groups | Read the declaration from the handle if known there, otherwise from its cursor. |
| An empty sequence with no declaration | There is no evidence for inferring fields. Supply a declaration if the output needs a schema. |

Test a row count or reduce rows when you need to know whether any records
exist. One empty dataset is still one batch.

## Ownership

### Pick a lifetime

| Need | Constructor or scope | Release responsibility |
| --- | --- | --- |
| Pure in-memory batches or a borrowed source | `stream/view open metadata` | Each cursor releases the reader returned by `open`. Any shared storage belongs to the caller. |
| A handle with active readers or private storage | `stream/managed-view open metadata dispose` | Closing the handle drains outstanding readers, then runs the optional `dispose`. Closing one cursor leaves sibling readers usable. |
| A single lazy sequence of values, such as a deferred list | `stream/managed-seq open metadata dispose` | Shares a memoized traversal. Exhaustion, reduction or explicit close releases it, subject to a borrowing consumer's scope. Holding its head can retain the realized prefix. |
| A standalone operation creating managed values | `stream/with-resources` | Releases registrations made inside the body in reverse order. A task normally supplies this scope. |
| A single read, including lookahead and flush | `stream/with-cursor [cur source]` | Releases the traversal it acquires. A nested call on the same scoped cursor leaves release to the outer owner. |
| An already acquired object you own | `stream/call-with-close` or `stream/close!` | Uses the `:collet/close` hook when present, otherwise `AutoCloseable`. Prefer `call-with-close` when consumption and cleanup can both fail. |

Creating a new resource scope around a previously acquired handle does
not register that handle retroactively. Its owner still needs to close it.
Conversely, do not return a newly created managed handle from a
`with-resources` body that is about to release it. Create it in the
caller's scope, or finish the operation and return independent values.

### Adapt a reader

Supply a zero-argument opener. Make the *reader* responsible for its own
native or file resources. Give the *handle* the disposal function for a
private staged copy. The event log below stands in for those two resources.

```clojure
(let [events (atom [])]
  (stream/with-resources
    (let [source (stream/managed-view
                  (fn []
                    (swap! events conj :open)
                    (with-meta (sales-batches)
                      {:collet/close #(swap! events conj :reader)}))
                  (stream/schema-meta {} sales-schema)
                  #(swap! events conj :storage))]
      (assert (= 1 (first-sale-id source)))
      (assert (= [:open :reader] @events))
      (assert (= 11 (total-units source)))))
  (assert (= [:open :reader :open :reader :storage] @events)))
```

The first cursor stops in the first batch. Its close releases just that
reader. A second cursor can still read all three rows. Leaving the outer
scope releases the shared storage once. A real opener can return a dataset,
an iterable of batches, or a Java iterator. Use a fresh iterator each time
the handle promises replay.

When a reader's metadata is only known after opening, attach it to the
returned reader. Use `stream/schema-meta` for logical data or
`stream/declared-meta` for physical data. Bind `:collet/close` to the
reader's release function. Avoid copying this hook onto a batch, a derived
handle, or the result passed to another task.

### Handle acquisition and failure

* When acquisition has several steps, use `stream/open-resources`.
  Its callback receives `own!` and `close!`. Register each `AutoCloseable`
  with `own!` immediately. The finished reader or writer takes `close!`
  on success. A failed build unwinds already registered resources in
  reverse order. See [Parquet readers](../collet-core/src/collet/parquet.clj).
* Use `stream/on-failure` for a temporary path that must be removed if
  staging fails. On success, transfer disposal to its owner. Only delete
  paths the operation created. `stream/delete-tree!` is for a private tree.
* Preserve the primary error. `stream/call-with-close` and
  `stream/close-and-rethrow!` keep cleanup failures as suppressed exceptions.
  Making close idempotent protects against cancellation racing normal exit.
* A raw one-shot reader handed to a cursor transfers its close hook, even
  if consumption stops before the first pull. A handle stays with its owner.
  Pass the scoped cursor to helpers. Reopening its handle starts another
  traversal.
* The cursor synchronizes pulls with release. Keep a single producer and
  give workers the data they need. The [parallel executor](../collet-core/src/collet/core.clj)
  bounds outstanding work by `:threads`, collects completed branches into
  input order and waits for workers before the reader scope exits. Reaching
  the end of the producer alone is insufficient.

### Why cursor release is synchronized

An action can stop while a different thread is pulling a batch. Each
cursor serializes its own pull and release so the reader cannot disappear
mid-read. Independent cursors have independent locks. A closing scope
detaches its registrations atomically and runs the cleanup functions once
in reverse order, outside the atom update. An acquisition that loses the
race must unwind its partial resources.

Keep effects out of `swap!` functions. Reuse the scope machinery for
reader lifetime and keep ordinary transformations pure. If a reader
needs a cache or accumulator, create it inside the opener so sibling
traversals never share it.

### Know who owns the files

| Source | What can be replayed | Final release |
| --- | --- | --- |
| [Local Parquet](../collet-action-file/src/collet/actions/file.clj) | A regular, directly scannable path is reopened per traversal. Keep the original unchanged. Capped, non-seekable or glob-sensitive input can require a staged copy. | Close readers and remove only the private copy, if any. |
| [S3](../collet-action-s3/src/collet/actions/s3.clj) Parquet | A single download produces a local copy. Readers reopen that copy. | Close the response and client after staging. Delete the copy when the handle closes. |
| [Paginated HTTP](../collet-action-http/src/collet/actions/http.clj) | Spooled pages can be read again without making the requests again. A known page count can be returned without loading pages. | Close active readers before deleting the spool. |
| [Staged join](../collet-core/src/collet/actions/join.clj) | Each input is staged on its own traversal. Readers reuse the staged data and emit left rows in source order. Strict validation finishes before the first output batch. | The join result owns its private directory. Closing a cursor keeps the directory available to siblings. |
| [Scratch output](../collet-core/src/collet/runtime.clj) | `read-scratch-output` uses the scratch reader factory. | `close-scratch-output!` drains readers and releases the scratch result. |
| [Published task output](development.md#how-task-outputs-are-published) | Downstream readers open the published reference. | The runtime releases artifacts according to run and Context retention. A reader never deletes a published artifact. |

## Schema discovery and replay

### Follow one row through the boundary

The running schema maps application key `:sale/id` to physical name
`"sale_id"`. A physical TMD row can contain `{:sale_id 7 :units 3}`.
A logical consumer expects `{:sale/id 7 :units 3}`. Use the encoding
alongside its schema. Guessing from names fails when one field's physical
name is another field's logical key.

1. **Declare what is known.** Normalize the ordered version 1 descriptor
   once with `schema/normalize`. On a handle, `stream/schema` reads metadata
   without opening it. `nil` means unknown. A typed empty result can have a
   complete schema and zero rows.
2. **Open one cursor.** `stream/reader-meta` combines handle and reader
   information. A handle declaration takes precedence. An exact
   `:rows-count` may come from either level. `stream/schema` on the cursor
   can look at one pending non-nil batch and leave it available to consume.
   It won't search past an untyped first batch for a later declaration.
3. **Choose one discovery entry point.** For a reader,
   `(stream/discover-batches cur)` returns `:columns`, `:physical?`, `:rows-count`
   and `:batches`. In the absence of a complete handle or reader declaration
   it skips untyped empty prefixes, accepts a typed empty batch and keeps
   native column evidence when all datasets are empty. A codec can pass a
   checked traversal as the second argument to validate before skipping.
   For a writer handling mapped fields, start with `(arrow/batch-input cur
   output-columns)`. It performs discovery itself and resolves mapped fields
   when `output-columns` is nil. Calling both entry points in succession
   on the same cursor risks losing the inspected prefix.
4. **Resolve only what the operation needs.** Pass the returned map to
   `arrow/infer-batches` if the consumer needs types for untyped input.
   A projection or plain row reader that already has the required
   information can avoid sampling.
5. **Consume the returned `:batches`.** It contains the inspected prefix
   and the continuation. Continuing directly on the original cursor can
   lose rows. Reopening the source can repeat reads or side effects.

### Infer and read the same rows

This small diagnostic deliberately collects IDs to check the result.
A production sink would reduce or write the returned batches incrementally.

```clojure
(defn inspect-untyped [source]
  (stream/with-cursor [cur source]
    (let [{:keys [columns batches]}
          (arrow/infer-batches (stream/discover-batches cur))]
      [(mapv :key (:fields columns))
       (mapv :id (stream/rows batches))])))

(let [opened (atom 0)
      source (stream/view
              (fn []
                (swap! opened inc)
                [(ds/->dataset [])
                 (ds/->dataset [{:id 1}])
                 (ds/->dataset [{:id 2}])])
              {})]
  (assert (= [[:id] [1 2]] (inspect-untyped source)))
  (assert (= 1 @opened)))
```

Inference takes immutable evidence. During sampling, stream keeps enough
information to replay the prefix and resume each pending list. Two lists
with equal prefixes can have different tails. The pending read and the
measured size are local to the traversal and keyed by identity. Neither
belongs in persisted metadata or on every returned value.

For a writer that drains deferred cells once, keep sampling **and** the
write inside `stream/call-with-writer-samples`. Pass the supplied `tails`
to the corresponding `arrow/batch-input` or `arrow/infer-batches` arity.
Keep the cursor alive through the final flush. For a reusable result,
finish each required cell before its owner exits. See the [Parquet sink](../collet-action-file/src/collet/actions/file.clj)
and [partition reader](../collet-core/src/collet/actions/slicer.clj) for
the two cases.

### Choose a schema deliberately

* Declare `:arrow-columns` on a task for ordered output, non-default
  nullability, ambiguous nested values, decimals or fields with only
  nulls. The input declaration still drives decoding. The output
  declaration can deliberately omit fields.
* For a known physical dataset, `arrow/batch-decoder` prepares a
  column-wise decoder. Reuse it for that schema. External Parquet readers
  already yield logical values. Avoid decoding them twice.
* A consumer that reads values directly, such as a queue or a text format,
  can use `arrow/batch-reader` with the cursor's `stream/reader-meta`. The
  returned function restores one batch at a time, passes logical batches
  through and owns nothing. Create it once per traversal. With `:text? true`
  it leaves strings and UUIDs in their stored form, which prints the same.
* `stream/schema-meta` preserves an existing encoding. When changing
  physical rows to logical rows, start with fresh metadata or call
  `stream/without-schema` before attaching the new description. Strip
  stale counts and ownership hooks independently.
* Once inferred fields are fixed, a new top-level key can raise
  `:unexpected-field`. An inferred string or string list rejects a later
  non-string with `:mixed-values`. A declared string permits conversion.
  An error path such as `[:tags 1]` refers to the second list element.
* Keep internal rules until validation is finished. `schema/public` strips
  traversal-specific rules recursively for handoff. The persisted
  `:version` describes the schema representation. Adding a transform or
  changing a sampling strategy leaves it unchanged.

See the [type contract](arrow.md#type-contract) and [inference rules](arrow.md#inference-and-ambiguity)
for supported values, when declarations are required and example schemas.

## Transforming batches

### Partition across batches

Use the built-in slicer when its operations fit. Here the first group
contains the last row of one batch and the first row of the next. The
assertion also checks that the partial final group survives.

```clojure
(stream/with-resources
  (let [groups (slicer/prep-dataset
                {:sequence sales
                 :apply [[:select {:columns [:sale/id]}]
                         [:partition {:size 2 :as :items}]]})]
    (stream/with-cursor [cur groups]
      (assert (= [[1 2] [3]]
                 (mapv (fn [group] (mapv :sale/id (:items group)))
                       (stream/rows cur)))))))
```

A partition reader discovers and, if necessary, infers the input fields
before building groups on that traversal. With known fields, `:items` is
a list of structs. Each emitted dataset holds one group row. Deferred
lists needed by a group are finished as that group is built. A typed empty
reader yields no groups and still exposes the nested schema on its cursor.
When the exact input count is known, the output count is the ceiling of
rows divided by group size.

Choose group size from the receiving API's limits **and** the size of a
complete group. See [bulk request examples](actions.md#partition-rows-with-slicer)
for obtaining `:items` from a mapper.

### Write a batch-local transform

`stream/derive-batches` is useful when each incoming dataset yields one
outgoing dataset and no state has to cross readers. It takes two functions.

* `describe` projects the handle and reader metadata. It must work before
  a reader opens, when the schema may be unknown. Stream removes the parent
  close hook before calling it.
* `prepare` runs for each reader and returns the function applied to its
  batches. Prepare decoders and any traversal-local state here. The batch
  function is responsible for the metadata on its own output.

For this example the contract is deliberately narrow. The reader supplies
the complete logical sales schema, and every `:units` value is numeric.
The filter changes cardinality, so the exact row count must disappear.

```clojure
(defn large-sales [source]
  (stream/derive-batches
   source
   #(dissoc % :rows-count)
   (fn [reader-meta]
     (let [columns (stream/metadata-schema reader-meta)]
       (fn [batch]
         (let [indices (keep-indexed (fn [i units] (when (> units 2) i))
                                     (:units batch))]
           (with-meta (ds/select-rows batch indices)
             (stream/schema-meta {} columns))))))))

(stream/with-resources
  (let [result (large-sales sales)]
    (assert (nil? (:rows-count (meta result))))
    (assert (= sales-schema (stream/schema result)))
    (assert (= 9 (total-units result)))))
```

For general inputs use [slicer's implementation](../collet-core/src/collet/actions/slicer.clj)
as the reference. It also handles physical columns, missing declarations,
batch-specific hints and zero-row datasets. Use a reader over the parent
cursor for operations such as partition that need to carry a partial result
from one batch into the next. Keep per-read state inside that opener.

### Decide which metadata survives

| Operation | Output contract |
| --- | --- |
| Select or drop columns | `schema/project` follows the requested order and removes dropped keys. Keep an exact row count if rows are unchanged. |
| Filter or select rows | Preserve fields and remove any count that is no longer exact. A zero-row result can still be typed. Row positions count across the whole input, so keep the running offset inside `prepare`. |
| Slicer `:map` | TMD merges columns. `schema/reconcile` uses column identity to keep untouched descriptors, including all-null columns. A replacement reserves the old physical name while its type is unresolved. |
| Flatten or change shape | Drop invalid declarations with `stream/without-schema`. Provide the new shape when known. |
| Group, fold, order or concatenate | Project needed columns first. Resolve mapped hints across the sample and validate local replacements before merging boundaries. Derive fields for the resulting dataset. |
| Join | Resolve both inputs independently. Keep the output names and descriptors in sync when collisions rename columns. Account for missing right-hand values. |
| Mapper iteration | Preserve field hints for the exact whole-row return, such as `[:state :item :current]`. A derived row or selected value needs its own output contract. |

An unresolved mapped schema can contain just a key and a reserved name.
Use `schema/complete` before treating a description as ready to encode.
A column added on row two can still be in the sample. A change first seen
on row 201 may already be outside it. A late replacement of a declared
string field must be checked on the affected batch, without changing the
conversion rules of an untouched sibling. See [typed slicer output](arrow.md#slicer-output-from-typed-batches).

### Return data that outlives the cursor

When producing reusable rows, select what you need first. Copy a TMD row
view with `(into {} row)` and apply `stream/detach-row` to finish deferred
sequential cells on that row. For eager dataset output, `stream/detach-batch`
can share unchanged columns. Neither helper is a general deep copy of
arbitrary resources. Handle nested, format-specific values according to
their field descriptors.

For example, summing `:units` should read zero elements of an unrelated
lazy `:tags` column. Sorting and returning both columns must leave `:tags`
readable after close. Test a second read of that result. A successful
first read can hide an exhausted iterator.

## Writing and publication

### Build a sink

Here is a sink for the numeric ID column of the two sales sources. The
caller owns the writer and can append a second input. The sink owns its
read and flushes before returning. Only the test buffers the text in memory.

```clojure
(defn write-ids! [source ^java.io.Writer out]
  (stream/with-cursor [cur source]
    (let [{:keys [columns physical? batches]} (stream/discover-batches cur)
          decode (or (arrow/input-decoder columns physical?) identity)]
      (run! (fn [row] (.write out (str (:sale/id (decode row)) "\n")))
            (stream/rows batches))
      (.flush out))))

(with-open [out (java.io.StringWriter.)]
  (write-ids! sales out)
  (write-ids! physical-sales out)
  (assert (= "1\n2\n3\n7\n" (str out))))
```

For a sink that has to create a file or validate a schema, extend the same
pattern with these steps.

1. Decide which input forms the sink accepts. Classify once at an
   untagged boundary. Keep an already marked source unopened until needed.
2. Open one scoped cursor. Validate native batches as they arrive, including
   evidence in zero-row columns. Discover on that checked traversal.
   Resolve aliases before applying an explicit output projection.
3. Prepare conversion and validation once per schema. Consume the returned
   batches, respecting batch-local replacement rules. Keep sampling, writes
   and the final flush inside the lifetime of the required readers.
4. Close the writer before transferring its output. For a replacing file
   sink, stage privately, then publish only after validation and close
   succeed. On failure check both a fresh path and an existing destination.
5. For external effects such as queue appends or index updates, stop at
   the first failure. Count attempted and completed effects. A pipeline
   retry may run the action again, so design for repeatable writes.

The [file action](../collet-action-file/src/collet/actions/file.clj) checks
native column names, order, datatypes and decimal metadata for columnar
writes. An empty native `:id` int64 column followed by `:id` float64 is a
mismatch even though the first batch contributed no records. A shapeless
empty dataset supplies no such evidence. Check before skipping empty data.
For an entirely empty typed input, retain the column information required
by the format, such as a CSV header or an empty Arrow batch.

Do not keep the start of a lazy batch sequence in a local while another call
consumes it. The local pins every batch until that call returns. Build the
sequence in its own function and pass the result straight to the writer.

A Parquet sink can need intermediate IPC storage. A raw codec helper such
as `collet.actions.file/write-dataset` writes the path it is given. Use the action's
staged publication path when overwrite safety is part of the contract.

### Collect small results and spill large ones

A **spill** is a private file used to finish a result without holding all
of it in memory. [Runtime](../collet-core/src/collet/runtime.clj) and
[JDBC](../collet-action-jdbc/src/collet/actions/jdbc.clj) share the mechanism
and choose different policies.

| Call | Responsibility |
| --- | --- |
| `stream/collect! open consume` | Calls `consume` with `emit!`. The first emission calls `open` with the batch. An empty emission can establish a typed empty file. |
| `stream/buffered-rows! emit! limits reduce-rows` | Gives `reduce-rows` an append function and initial accumulator. Emits bounded vectors and returns the unflushed rows. Use `:first-limit`, `:batch-limit` and `:eager?` for threshold policy. |
| `stream/open-spill! prefix suffix open write!` | Creates a private file, opens its writer and removes the file if opening fails. The writer callback accepts the writer and a batch. |

With no emission, `collect!` returns the value from `consume`. Once opened,
it writes any pending rows returned by `consume`, closes the writer and
transfers the file and its description to the caller. A failed operation
closes the writer and deletes the private spill. The new owner must dispose
of a successfully transferred file.

JDBC uses its fetch threshold and eager flushing. It can choose a JSON
spill when inference cannot describe the data. A retained runtime dataset
with Arrow enabled uses a schema for handoff. Ambiguity there can require an
explicit declaration. Keep that decision in the consumer.

### Task results

* **Standalone use** leaves release of any acquired handle with the caller.
  A file explicitly created by a pipeline belongs to its destination.
* **Scratch use** applies task output conversion in a transient artifact
  area. It supplies a reader factory and a close operation without a Store
  transaction. Scope each read independently.
* **Scheduled use** retains results needed by downstream tasks or marked
  `:keep-state`. For durable outputs, the artifact layer stages the payload,
  records integrity information and atomically moves the directory. Store
  completion makes its reference visible. A failure between move and Store
  completion can leave an unreferenced directory. See [publication and cleanup](development.md#how-task-outputs-are-published).

A stable in-memory dataset can remain available for run lookup. If it has
deferred cells in an object column, the runtime can keep the artifact
reference and rebuild the **entire dataset on each lookup**. Consume the
artifact's batch view for bounded reads. Scalar sequences and explicitly
materialized results can also require the full output in memory.

## Memory budget

Start with the largest unit that has to survive a pull. Then include the
producer, the current batch, pending sample, group or worker inputs, writer
buffers and any output kept by the caller. These lifetimes can overlap.

| Limit or cost | What it controls | What can still grow |
| --- | --- | --- |
| File and S3 Parquet `:batch-size` | Default 256 rows, range 1–4,096 for `:as :batches` | Row width, Arrow native buffers and DuckDB memory. `:as :dataset` loads the full result. |
| `schema/sample-limit` | Up to 200 records and up to 200 elements per sampled list | Chunked producers may compute ahead. A 200-element sample over a chunked range can produce 224 values. |
| `stream/byte-target` | Shared 8 MiB estimate for an applicable sampling or buffering operation | A wide element, a complete row, lookahead and the source's own batch can exceed it. This is a soft target. |
| `stream/row-limit` | 4,096 rows for standard write chunks | Initial consumer thresholds can differ. The writer can also hold native data. |
| `:partition` size and `:parallel` threads | A group in progress and the number of outstanding branches respectively | One complete group, each worker's state and the ordered result vector. |
| Eager output | The result requested by the caller | Sort, grouping, dataset concatenation and a fully retained result can scale with total rows. |

To reduce memory, project unused fields before decoding or sampling,
decrease the batch or group size for wide rows, and bound concurrency.
Prefer reducing over a moving cursor. Avoid holding a lazy head in a
closure, cleanup hook, diagnostic log, REPL var or accumulator. A second
traversal for a count is especially costly on remote or single-use inputs.
Measure retained input separately from the result the caller requested.

## Troubleshooting

| Symptom | First check | Usual correction |
| --- | --- | --- |
| First rows disappear or appear twice | Log opens and pulls around discovery and inference. | Consume the returned `:data` or `:batches` exactly once. |
| A null-only column disappears or keys change | Compare handle, reader and first batch schemas, including encoding. | Decode once and preserve descriptors through projection. A sparse row cannot reconstruct a full schema. |
| An empty export loses its columns | Distinguish an untyped empty sequence, named native empty columns and a typed empty dataset. | Preserve the declaration even if no record reaches the writer. Validate native columns before discarding empty batches. |
| A list works in preview but fails during export | Observe the order of the last cell read and reader close. Try a second read of the value. | Keep final consumption in scope or finish the cell before returning it. |
| `:unexpected-field` or `:mixed-values` appears late | Inspect the reported field path and the first row that introduces or replaces it. | Supply the intended output schema or correct the transform. Preserve local replacement rules until checked. |
| Memory grows with the number of input batches | Keep the result reachable and count live source markers after GC. | Release the moving prefix, remove captured heads and project unused columns early. Check materialized output separately. |
| Temporary files outlive a failed write | Record acquisition, flush, close, move and ownership transfer in order. | Cover partial open and failed close. Distinguish a private spill from a published, unreferenced artifact. |

## Testing

Test the public consumer as well as the stream primitive. A vector is a
useful control but can conceal a second traversal or a late read. The
[shared fixtures](../test-fixtures/src/collet/test_fixtures.clj) provide
`single-use-input` to reject reopening and `tracked-reader` to count pulls
without producer chunking. This check uses the earlier sales example.

```clojure
(require '[collet.test-fixtures :as tf])

(let [events (atom [])
      source (stream/view (tf/tracked-reader events (sales-batches))
                          (stream/schema-meta {} sales-schema))]
  (assert (empty? @events))
  (assert (= 1 (first-sale-id source)))
  (assert (= [:open :read :close] @events)))
```

Use the same records as a single dataset, uneven batches and a single-use
producer where accepted. Vary declaration location, aliases and empty
prefixes independently. Split at rows 199–201 and 4,095–4,097. Try short
and long single-use lists with equal prefixes and different tails. Force
the byte target to end the sample early. Compare logical values, field
order, exact counts, call counts and cleanup separately.

### Regression cases

The [seven original reproductions](batch-streaming-baseline/README.md#regression-record)
have exact test selectors. Keep each negative case beside a valid control.

| Boundary | Observation that must hold |
| --- | --- |
| Shape | Leading nils, empty batches and aliases produce the same result in standalone, scratch and scheduled output. Invalid records still fail. |
| Native columns | Both Arrow and Parquet reject incompatible columns before publication. A pre-existing destination keeps its bytes. |
| Borrowed cursors | Sequence, iterator, reduction and eduction consumers can finish dependent cells after the last batch, inside the scope. |
| Workers | A blocked worker survives producer exhaustion. Sibling failure, interrupted coordination and failed submission still wait for accepted work. |
| Managed cells | The original error survives a failed cell read plus a failed close. Each acquired resource releases once. |
| Replay | Inspecting, mapping and writing a partition preserves every sampled element and the unsampled tail. |
| Field rules | Selection, mapping, grouping and handoff preserve rules for changed and unchanged siblings independently. Public metadata contains only the persisted schema. |

### Consumer test matrix

| Owning tests | Exercise through the real entry point |
| --- | --- |
| [Stream](../collet-core/test/collet/stream_test.clj), [schema](../collet-core/test/collet/schema_test.clj), [Arrow](../collet-core/test/collet/arrow_test.clj) and [cross-consumer contracts](../collet-core/test/collet/batch_contract_test.clj) | Both reduction arities, passive inspection, cancellation, byte accounting, identity of equal prefixes, nested field rules and replay. |
| [Slicer and join](../collet-core/test/collet/actions/slicer_test.clj), [mapper](../collet-core/test/collet/actions/mapper_test.clj) | Projection, partition, last partial group, strict join failure, sibling replay, zero iterations on empty input, lookahead and unused cells. |
| [Parallel execution](../collet-core/test/collet/core_test.clj) and [runtime](../collet-core/test/collet/runtime_test.clj) | Outstanding workers, iterator returns, scalar retention, final flush, scratch release and repeated run lookup. |
| [Parquet](../collet-core/test/collet/parquet_test.clj) and [artifacts](../collet-core/test/collet/artifact_test.clj) | Single-file and multipart output, checksums, corrupt payload, failed publication and Store completion. |
| [File](../collet-action-file/test/collet/actions/file_operations_test.clj) and [S3](../collet-action-s3/test/collet/actions/s3_operations_test.clj) | Typed empty input, headers, fresh and overwrite paths, one download, staging cleanup and failed uploads. |
| [HTTP](../collet-action-http/test/collet/actions/http_test.clj) and [JDBC](../collet-action-jdbc/test/collet/actions/jdbc_test.clj) | Independent page readers, no repeat requests, fetch thresholds, spill selection, cancellation and connection release. |
| [Queue](../collet-action-queue/test/collet/actions/queue_test.clj) and [Lucene](../collet-action-lucene/test/collet/actions/lucene_test.clj) | Append and index counts, labels, failed callbacks and absence of duplicate effects. |
| [Workbench](../collet-app/test/collet/workbench_data_test.clj), [Dash](../collet-app/test/collet/dash_pipeline_test.clj) and [CLI](../collet-cli/test/pod/collet/core_test.clj) | Passive inspection, bounded preview, export after preview, fixture replay and transport round trips. |

Run focused checks from the workspace root, then the owning module and
the wider suites required by the [development workflow](development.md#repository-commands).
Docker-backed tests need Docker.

```sh
bb test:module collet-core -n collet.stream-test -n collet.batch-contract-test
bb test:module collet-action-file -n collet.actions.file-operations-test
bb test:module collet-core
bb test:unit
bb test:integration
```

## Benchmarks

Start with the [retained-input probe](../dev/consumer_boundary_probe.clj).
It uses weak references and post-GC checkpoints while keeping results live.
Look for a rising number of retained **source** markers as input grows.
A stable heap reading alone cannot tell you which objects remain reachable.

```sh
clojure -J-Xmx384m -M:dev dev/consumer_boundary_probe.clj
```

For [consumer timing and retention](../dev/consumer_bench.clj), use the
queue module's JVM flags for Chronicle. Run the two modes in separate JVMs
from the repository root. The second command with `heap` stresses retention
under a fixed heap limit.

```bash
logs=$(mktemp -d)
cp_collet=$(clojure -Spath)
bb -e '(run! println (get-in (edn/read-string (slurp "collet-action-queue/deps.edn")) [:aliases :test :jvm-opts]))' > "$logs/queue.opts"
java -Xmx384m "@$logs/queue.opts" -cp "$cp_collet" clojure.main dev/consumer_bench.clj
java -Xmx384m "@$logs/queue.opts" -cp "$cp_collet" clojure.main dev/consumer_bench.clj heap
```

Use the [benchmark inventory and runner](batch-streaming-baseline/README.md#reproduction)
to select the affected writer, reader, partition, join or collector. Keep
the fixture, heap, JVM options, warmup and trial count fixed. Compare
before and after in alternating JVMs. Repeat a consistent slowdown in
isolation. Record a trade-off when less retained data costs more time.

Report elapsed time, calling-thread allocation, peak and post-GC heap,
native memory and peak temporary disk separately where measured. Count
source reads separately from reads of staged data. Test fresh and
overwrite destinations. A smaller allocation count can coexist with a
larger live set. See the [benchmark method](batch-streaming-baseline/final.md#benchmark-method)
and [retention measurements](batch-streaming-baseline/final.md#retained-memory)
for examples of interpreting results.

## Completion criteria

Before merging a streaming change, check the following on the same revision.

- [ ] The affected consumer reproduces the failure on the old code and
      passes with valid, empty, single-use and failing inputs.
- [ ] Schema, logical values, ordering and side effects agree across
      supported input layouts. A returned reusable result survives two reads.
- [ ] Early stop, failed open, pull, flush, close and cancellation release
      acquired resources exactly once. Borrowed handles remain usable.
- [ ] Input retention and outstanding work stay bounded at fixed width and
      concurrency. Account separately for intentionally materialized output,
      native buffers and staged files.
- [ ] Compare the normal entry point with the baseline. Explain any
      reproducible cost. Prefer bounded memory over a small timing gain.
- [ ] Run affected package and workspace checks, review callers, check
      formatting, reflection warnings and lint, and run `git diff --check`.
      Include `bb verify` and `bb release:plan` for packaging or public
      artifact changes. Record any checks that could not run.

## Completion plan

The original refactoring's measurements and decisions are kept separately
from this guide. Follow the [baseline](batch-streaming-baseline/README.md)
through [ownership](batch-streaming-baseline/step-2.md),
[discovery](batch-streaming-baseline/step-3.md),
[replay](batch-streaming-baseline/step-4.md),
[field validation](batch-streaming-baseline/step-5.md) and
[consumer verification](batch-streaming-baseline/step-6.md).
The [final review](batch-streaming-baseline/final.md) records the follow-up
cases, benchmark comparisons and package checks for that revision.
