# Arrow record-batch boundary

Collet uses Arrow IPC for temporary task-result interchange. This document
defines the boundary owned by issue #46. It is separate from immutable Parquet
artifacts in issue #48 and optional DuckDB/DuckTape execution in issue #47.

The [batch streaming developer guide](batch-streaming.md) describes schema
propagation, reader ownership and validation across actions.

## Explicit schema metadata

Declare the schema in the task's `:arrow-columns` option. Supply an
EDN map with a version and an ordered vector of fields.

~~~clojure
{:version 1
 :fields
 [{:key :id :name "id" :type :int64}
  {:key :address
   :name "address"
   :type :struct
   :fields [{:key :line :name "line" :type :string}
            {:key :zip :name "zip" :type :int32 :nullable? false}]}
  {:key :attributes :name "attributes" :type :map}
  {:key :events
   :name "events"
   :type :list
   :element {:type :struct
             :fields [{:key :kind :name "kind" :type :string}
                      {:key :score :name "score" :type :int32}]}}
  {:key :embedding
   :name "embedding"
   :type :fixed-size-list
   :size 768
   :element {:type :float32 :nullable? false}}
  {:key :amount
   :name "amount"
   :type :decimal
   :bit-width 128
   :precision 18
   :scale 2}
  {:key :external-id
   :name "external_id"
   :type :decimal
   :bit-width 256
   :precision 76
   :scale 0
   :logical-type :big-integer}]}
~~~

Every field has an application key, a physical Arrow name, a type, and an
optional nullable flag. Nullable defaults to true. Struct fields use the same
shape and are ordered. List elements are descriptors rather than named fields.

Column triplets are no longer accepted. For example, replace
`[[:id "id" :int64]]` with
`{:version 1 :fields [{:key :id :name "id" :type :int64}]}`.

In Clojure, use `(collet.stream/schema-meta metadata columns)` for logical
rows or `(collet.stream/declared-meta columns)` for physical rows requiring
key and value restoration. Supply normalized columns. The description lives
under `:collet.schema/schema` and the encoding under `:collet.stream/encoding`.
The task option `:arrow-columns` applies to the output. Collet uses the
input schema to decode physical rows first. A field with application key
`:app/id` can therefore be read from `source_id` and written to `target_id`.
A reader can supply its schema even when it yields no batches. Such a
result stays empty and keeps its field types across task handoff.

Scalar IPC batches carry physical names. The IPC reader for nested data
and the typed Parquet reader produce logical keys. A consumer can keep
one batch and still determine which conversion it needs. Physical names
may overlap other fields' logical keys. For example, when `:b` maps to
`"a"` and `:a` maps to `"b"`, Collet reads both from the original batch.
A missing logical field writes null even if another key matches its
physical name. The same rule applies inside structs. Supply only the
declared logical keys when writing a struct. A missing required child
raises a validation error at the child's path.

When decoding physical rows and batches, nested fields and Arrow map
entries accept both string and keyword spellings. For example, a child
named `"external"` can arrive as `{"external" 42}` or `{:external 42}`.
Physical names take precedence if a struct uses swapped aliases.

## Reading and preparing schemas in Clojure

Use `(collet.stream/schema source)` to look up a description without opening
the input. If a reader discovers columns on read, use the same accessor on a
batch already in hand or inside a [scoped cursor](batch-streaming.md#traversal).
On a cursor the lookup may read one batch. The next pull returns that batch,
including an empty typed dataset. A missing description returns nil.
`collet.schema/complete` returns nil for mapped columns awaiting inference.

`collet.schema/normalize` validates and fills in defaults on a schema map.
`collet.schema/infer` accepts an already bounded record sample.
`collet.arrow/infer-schema!` handles sampling an input sequence. For
repeated conversion of physically named rows, prepare
`(collet.arrow/row-decoder normalized-schema)` once and reuse the returned
function. External Parquet batches already contain logical values.
Persisted version 1 schema maps are unchanged.

## Type contract

| Shape | Arrow representation | Clojure value |
| --- | --- | --- |
| Scalar | Existing Arrow scalar types | Boolean, integer, floating point, String, UUID, Java Time, Duration |
| Struct | Fixed ordered fields | Map with declared keys only |
| Map | Non-null UTF-8 keys and nullable UTF-8 values | Map from String to String or nil |
| List | Nullable element descriptor | Sequential value, read as vector |
| Fixed embedding | FixedSizeList<Float32> | Vector of exactly the declared size |
| Decimal | Decimal128 or Decimal256 | BigDecimal, or BigInteger with logical type |

Struct is not Map: a Struct rejects extra keys and checks every non-nullable
child. Arrow Map is intentionally limited to dynamic UTF-8 keys and values.
Nil parent values, empty collections, nil list elements, and nil children are
distinct and round-trip separately.

## Inference and ambiguity

Without metadata, Collet infers only unambiguous scalars, Java Time values, and
homogeneous lists of scalars. Task output samples up to 200 records in
encounter order. The byte limit can end the sample sooner.
Struct-versus-Map values, fixed-size lists, all-null fields, empty/all-null
lists, mixed nested values, BigInteger, and BigDecimal require metadata.

On a batch stream, a nil batch is skipped. A nil record inside a batch
still reaches record validation. Writers skip leading untyped empty batches
when looking for a declaration. A typed empty batch can supply the schema,
including the physical column names and the encoding used to read values.

For an untagged lazy sequence, writers can scan a run of nils to
distinguish scalar values from absent batches. Discovery keeps a count
of those nils. Mapper and Workbench preview have shorter lookahead
limits of two and 100 items respectively. If the prefix is still
ambiguous, they preserve its values. Use a
[batch view](actions.md#mapper) for lazy producers of datasets.

Once an inferred spill has a schema, a new top-level key raises
`:unexpected-field`. Replacing an inferred string with a non-string value
raises `:mixed-values`. This also covers elements of inferred string lists.
For example, `[:tags 1]` identifies the second element of `:tags`.
Both errors include the field path. This applies
to plain rows, iterator results, untyped mapped batches and JDBC Arrow
spills. An explicit `:arrow-columns` schema defines the output projection,
so extra input fields can be omitted deliberately.

Inference inspects up to 200 elements per list. Lazy sequences, managed
sequences and eductions share a bounded prefix with the writer. Each
sampled element counts toward the same 8 MiB target as the surrounding
rows. Estimating the size of the prefix leaves the tail untouched.
A chunked source may generate the rest of its current chunk. For example,
`map` over a range can produce 224 values for a 200-element sample.
A wide row, an element that crosses the target or one pending row can
exceed it. The target does not bound a source dataset, Arrow buffers or
total heap.

Each traversal keeps the measured byte size of a sampled list alongside
its pending read. Two identical prefixes can have different tails. The
writer reuses each measurement for buffering, then discards the entry
when it takes the list. Neither the size nor the pending read travels
with a returned value. A later Parquet write measures its own physical
rows.

Task handoff, mapped writers and slicer partition all replay the sampled
prefix and continue on the same iterator. Writers keep the reader open
through the final flush. When consuming batches directly, use
`stream/with-cursor` and finish reading deferred cells inside that scope.
An independent `stream/open-cursor` releases its reader on exhaustion.

Inferred string lists reject non-string elements during writing, including
inside partition groups. The error path identifies the original list field
and element index. These checks belong to the current write and are absent
from the schema handed to the next task. An explicit string projection
still allows conversion with `str`.

At the core task-result boundary, a pipeline with :use-arrow true raises
:collet.error/arrow-schema-required instead of silently retaining ambiguous
data in memory. Setting :use-arrow false keeps the legacy in-memory behavior.
The JDBC action retains its best-effort JSON fallback when it has no explicit
schema.

### Slicer output from typed batches

`:select` projects the schema in the requested column order. Slicer's
`:map` merges the returned columns into each input dataset. Untouched
columns keep their source types, including columns containing only nulls.
Replacing a column keeps its physical name reserved while Collet infers
its new type, even if another column uses its logical key as a physical name.
For example, mapping `(fn [row] {:total (* 3 (:id row))})` over `id INTEGER`
and `label VARCHAR` preserves both fields and adds `total`.

When writing those mapped batches to Parquet or handing them to the next
task, Collet infers added and replaced fields from a bounded sample of up
to 200 records. Sampling uses the same traversal as writing. A later batch
that introduces an unexpected column fails before publication. A numeric
replacement for a column already fixed as a string also fails, so a number
cannot silently turn into text.
For lists of strings, an untouched declared column keeps its conversion
rules when another column changes. A replacement must match the inferred
element type, even if the mapper first replaces the column after sampling.
For task handoff, declare the full output in the task's `:arrow-columns`
when a field can first appear late or its type is ambiguous.

Before combining mapped batches, concat, order, group and fold merge
the field descriptions from the bounded sample. Each batch checks its
own late replacements while the original boundaries are still known.
Unresolved fields can still be projected out before writing. Fold and
statistics select the requested columns before reading deferred cells.

For an iterator that returns the exact mapper row, such as
`[:state :item :current]` for a mapper named `:item`, the runtime keeps
each input batch's field descriptions through lookahead. For example, a
map that adds `:n` beside a partition's `:group` keeps the group’s nested
fields while the writer infers `:n`. Returning just a field or computing
a different row does not inherit the input schema.

## Numeric and temporal rules

All signed and unsigned integer widths are checked before writing. Decimal128
supports precision through 38 and Decimal256 through 76. BigDecimal must fit
the declared precision and scale exactly; required rounding and overflow fail.
Logical BigInteger uses decimal scale zero and Arrow field metadata.

For local timestamps, `:local-date-time` stores microseconds and
`:local-date-time-nanos` stores nanoseconds. Both use LocalDateTime without
a time zone. Parquet batch reads choose the precision from the source.
Use `:binary` for byte arrays such as Parquet BLOB values.

Use Instant, LocalDate, LocalDateTime, or LocalTime. java.util.Date and all
of its subclasses are rejected rather than normalized implicitly.

## Parquet and Arrow IPC

[The Parquet adapter](../collet-core/src/collet/parquet.clj) reads local
files and converts Arrow IPC to ZSTD Parquet. `read-dataset` materializes
one TMD dataset. `open-batches` opens one scan using the file's column
names and types. Use `collet.stream/with-resources` for direct calls.
The [file action](actions.md#reading-large-parquet-files) wraps scans in
a replayable view and owns any temporary copy.

Call `collet.parquet/arrow-ipc->parquet!` for standalone IPC conversion.
Use `collet.parquet/default-batch-size` and `collet.parquet/check-batch-size!`
for the external reader limit. All standalone Parquet APIs live in
`collet.parquet`.

Durable results keep their logical schema in the artifact manifest. The
adapter stores high-precision decimals and big integers as strings when
needed, and nanosecond times, nanosecond instants and microsecond durations
as integers. `open-typed-batches` uses the declared schema to restore keys
and types. Use `collet.artifact/read-artifact` to verify the checksum and
read the complete result in part order.

## Batching and TMD views

Flat lazy results are written as private 4,096-row Arrow record batches.
Already batched output, including TMD dataset sequences, is written while
retaining its non-empty batch boundaries. No whole-result counting or random
sampling is used.

Scalar-only schemas retain the memory-mapped tech.ml.dataset reader. A schema
with nested or extended values is read one Arrow batch at a time into TMD
object columns: Struct and Map become Clojure maps, Lists become vectors, and
decimal values become BigDecimal or logical BigInteger. That view copies only
the requested bounded batch into heap; it does not make the complete IPC file
resident. The schema metadata stays attached so prep-record can restore
top-level nil keys that TMD omits from row maps.

Use `collet.stream/reduce-batches` to release a managed reader on completion,
early reduction or failure. For partial sequence or iterator reads, consume
the result inside `collet.stream/with-cursor`. Closing the cursor leaves the
source available for replay. Close the source with `collet.stream/close!`
when finished, or let its enclosing `collet.stream/with-resources` scope do so.

Eager operations finish reader-dependent lists before the reader closes.
An operation that returns a complete list needs memory for that list.
If a retained task returned a TMD dataset with deferred list cells in an
object column, the run keeps the published artifact reference. Looking
up that task on the run rebuilds a complete dataset on every read. This
avoids keeping the exhausted source alive. For bounded reads of a large
result, consume the artifact's batch view inside a cursor scope.

Paginated HTTP pages, staged joins and Parquet batch sources use the same
[ownership rules](batch-streaming.md#ownership).
A source closes its active readers before deleting its temporary storage.
An independent cursor can stop early without interfering with another read.

## Errors

Conversion failures are ExceptionInfo values with a short, path-aware payload:

- :collet.error/type identifies schema, value, legacy-date, or schema-required
  failure.
- :path identifies a row, field, list index, and nested child.
- :expected, :reason, and :actual-class explain the failed conversion.

The error payload deliberately excludes complete rows and batches.
