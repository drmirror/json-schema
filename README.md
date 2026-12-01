# json-schema

A small Java toolkit for adapting standard JSON Schema and JSON documents to
shapes that MongoDB's `$jsonSchema` validator and Java BSON drivers expect.

Built on the [networknt json-schema-validator](https://github.com/networknt/json-schema-validator)
library (for `$ref` resolution and schema walking) and the official
[mongodb-driver-sync](https://www.mongodb.com/docs/drivers/java/sync/current/).

## Requirements

- Java 25 (the pom pins `--release 25`)
- Maven 3.8+
- A local MongoDB on `mongodb://localhost:27017` — only needed for `SchemaValidator`

## Build and run

```bash
mvn compile
```

To launch the bundled `Demo` (showcases `JsonSchemaTypeConverter` and `BsonSchemaConverter`):

```bash
mvn exec:java
```

To launch one of the other `main` classes, either change the `<mainClass>` in the
exec-maven-plugin block of `pom.xml`, or assemble the classpath once and use plain `java`:

```bash
mvn dependency:build-classpath -Dmdep.outputFile=/tmp/cp.txt
CP="target/classes:$(cat /tmp/cp.txt)"
java -cp "$CP" jsonschema.SchemaValidator sample-schema.json sample-document.json
```

## Classes

### `BsonSchemaConverter`

Converts a standard JSON Schema into a MongoDB-flavoured `$jsonSchema`
document. The conversions it performs:

| Input schema fragment | Output |
|---|---|
| `{"type":"string","format":"date-time"}` | `{"bsonType":"date"}` |
| `{"type":"string","format":"decimal"}`   | `{"bsonType":"decimal"}` |
| `{"type":"string","format":"boolean"}`   | `{"bsonType":"bool"}` |
| `{"type":"integer"}`                     | `{"bsonType":"int"}` (32 bit) |
| `{"type":"integer","format":"int64"}`    | `{"bsonType":"long"}` (64 bit) |
| `{"type":"string","format":"date"}`      | `{"type":"string","pattern":"^\\d{4}-\\d{2}-\\d{2}$"}` |
| `{"type":"string","format":"non-decimal"}` | `{"type":"string","minLength":1,"not":{"pattern":DECIMAL_PATTERN}}` |

`anyOf` branches are converted like any other subschema, so the multi-type
field from the guidelines

```json
{ "anyOf": [ { "type": "string", "format": "decimal" }, { "enum": [ "FULL" ] } ] }
```

becomes `{"anyOf": [{"bsonType": "decimal"}, {"enum": ["FULL"]}]}`. The
`non-decimal` format is meant for the open-ended text branch of such an
`anyOf`, when the possible text values are not known. MongoDB has no `format`
keyword, so it becomes a string that must be non-empty and must **not** look
like a number. `DECIMAL_PATTERN` is

```
^[+-]?([0-9]+(\.[0-9]*)?|\.[0-9]+)([eE][+-]?[0-9]+)?$
```

which matches exactly what a `decimal` field parses (checked against
`BigDecimal` for all short ASCII strings). This catches applications that
skip the conversion and store every value as a string: `"25.00"` as a string
fails the decimal branch (not a BSON decimal) and the non-decimal branch (looks
like a number), so MongoDB rejects the document. Text such as `"WAIVED"` and
real decimals are accepted. If the schema already has a `not` of its own, the
exclusion is added under `allOf` instead.

Plus these structural behaviours:

- `$ref` is resolved via internal JSON Pointer (only `#/...` form supported); `$defs` / `definitions` blocks are dropped from the output.
- Recursive `$refs` are inlined to **3 levels by default** (configurable via `toBsonSchema(JsonNode, int)`). The next would-be expansion is replaced with `{}` (the empty schema, matches any value) so the tree terminates. A one-line `WARNING: cyclic $ref ...` is printed to `stderr` per affected ref.
- Meta keywords `$schema`, `$id`, `$comment`, `$anchor`, `$dynamicAnchor`, plus `example` and (after conversion) `format`, are stripped — MongoDB's `$jsonSchema` doesn't accept them.
- An empty `"required": []` is dropped. JSON Schema allows it since draft-06 (it constrains nothing), but MongoDB's draft-04 based validator rejects it at collection-creation time with `keyword 'required' cannot be an empty array`. Non-empty `required` arrays pass through unchanged.
- `pattern` is dropped from any field whose `type` becomes a non-string `bsonType` — once the value is a `Date` / `Decimal128` / `Boolean` / `int`, a regex would never match anyway.
- `format: int64` is only accepted on `{"type":"integer"}` or `{"type":["integer","null"]}`; on any other (or a missing) type it is rejected with an `IllegalArgumentException`.
- Nullable variants like `{"type":["string","null"],"format":"decimal"}` are accepted and emit `{"bsonType":["decimal","null"]}`. Mixed arrays such as `["string","integer"]` are rejected with an `IllegalArgumentException` — the BSON equivalent would be genuinely ambiguous.
- If the top-level schema declares `"additionalProperties": false` but does not mention `_id`, a permissive `"_id": {}` is auto-injected so MongoDB inserts (which always materialise an `_id`) aren't rejected by the validator.

**API**

```java
JsonNode bson  = BsonSchemaConverter.toBsonSchema(schema);            // default depth 3
JsonNode bson5 = BsonSchemaConverter.toBsonSchema(schema, 5);          // explicit depth
JsonNode bson  = BsonSchemaConverter.toBsonSchema(schemaJsonString);   // String overload
```

**CLI**

```bash
java jsonschema.BsonSchemaConverter <schema.json> [output.json]
```

Pretty-prints the BSON schema to stdout, or writes it to the second-argument file (with a trailing newline so the file is well-formed).

### Absent and empty values

An absent value on a format field is expressed as **`null`**, declared in the
schema as a nullable type:

```json
{ "type": ["string", "null"], "format": "date-time" }
```

This works for all four formats. The BSON schema becomes
`{"bsonType": ["date", "null"]}` (or `["decimal", "null"]`, `["bool", "null"]`;
for `date` the type array is kept and the strict `YYYY-MM-DD` pattern added),
`JsonSchemaTypeConverter` leaves `null` untouched, and MongoDB stores a BSON null.

**Empty strings are never accepted for format fields.** For `date-time`,
`decimal` and `boolean` the `JsonSchemaTypeConverter` rejects `""` before the
insert; for `date` the injected pattern rejects it in MongoDB.

A regex with an empty branch on a format field, such as
`{"type": "string", "format": "date", "pattern": "^(\\d{4}-\\d{2}-\\d{2}|)$"}`,
is therefore a **conversion error**: `BsonSchemaConverter` throws an
`IllegalArgumentException` asking for `["string", "null"]` instead. Without
that check the empty branch would be silently dropped (the value becomes a
non-string `bsonType`) or would let `""` into the collection. Empty branches
on plain, format-less strings are untouched and work as written.

### `JsonSchemaTypeConverter`

Walks a JSON document against its schema and, where the schema declares one of
the three string-formats above, replaces the document's string value with a
native Java instance **in place** on the `Map<String,Object>`:

| Schema | Java type produced |
|---|---|
| `{"type":"string","format":"date-time"}` | `java.util.Date` (RFC 3339 — must carry `Z` or a numeric offset; fractional digits beyond the third are dropped, never rounded, however many there are) |
| `{"type":"string","format":"decimal"}`   | `java.math.BigDecimal` |
| `{"type":"string","format":"boolean"}`   | `java.lang.Boolean` |

In addition, where the schema declares `{"type":"integer","format":"int64"}`,
integral numbers are widened to `java.lang.Long`, even when they fit into 32
bits. A JSON or EJSON parser yields an `Integer` for a value such as `5`, which
the driver would write as BSON `int` and the `{"bsonType":"long"}` validator
would reject. Values outside the 64-bit range are rejected with an
`IllegalArgumentException`; plain `{"type":"integer"}` values are left alone.

**anyOf.** A string value under an `anyOf` is decided across all branches at
once, not branch by branch:

1. Branches that convert (`date-time`, `decimal`, `boolean`) are tried in
   order; the first one that parses wins. So `"25.00"` becomes a `BigDecimal`.
2. Otherwise the value stays a `String` if a branch accepts it as one: an
   `enum` that lists it, a `non-decimal` branch, or any other branch that
   admits strings (MongoDB checks the details).
3. Otherwise the value is rejected with an `IllegalArgumentException` that
   lists why each branch did not match.

Branches given as internal `$ref`s are followed. Non-string values (objects,
arrays, numbers, `null`) under an `anyOf` are walked as usual, so conversions
inside object branches still happen.

A `{"type":"string","format":"non-decimal"}` value is never converted. It is
rejected if it is empty or matches `BsonSchemaConverter.DECIMAL_PATTERN`, the
same regex the BSON schema uses, so the converter and MongoDB agree. Note that a malformed number
such as `"1,250.00"` or `"$25.00"` does not parse as a decimal, so under
`decimal` + `non-decimal` it silently stays a string. That is why the
guidelines recommend listing the allowed text values in an `enum` instead.

The document and any nested `List`s must be mutable; `Map.of(...)` /
`List.of(...)` cannot be modified. Values that are already typed (e.g. a `Date`
parsed from EJSON's `{"$date":...}`) are left alone — the converter only acts
on textual values.

**API**

```java
JsonSchemaTypeConverter.convert(document, schema);                       // mutates in place
Map<String,Object> doc = JsonSchemaTypeConverter.convertJson(docJson, schemaJson);
```

#### Performance test

`JsonSchemaTypeConverterPerfTest` measures what a `convert()` call costs and
where the time goes, on a synthetic document (default 100 rows, 801 string
values, a quarter each of date-times, decimals, booleans and plain text):

1. **Full `convert()` per document**, with no formats in the schema (pure
   walking, nothing converted) and then with each format switched on in turn.
   The difference to the walk-only run is the cost the conversions add,
   reported per converted value.
2. **Stages of the walk-only call**, timed separately: building the JsonNode
   shadow, creating the `JsonSchema` object, and walking (with a new schema
   object per document, as `convert()` does, and with a reused one).
3. **Raw parse cost** per value for date-time, decimal and boolean, with no
   schema or walking involved, to show how much of the added cost is parsing
   and how much is bookkeeping.

```bash
java -cp "$CP" jsonschema.JsonSchemaTypeConverterPerfTest [rows] [docsPerRound] [warmupRounds] [measuredRounds]
```

Takes about 6 seconds with the defaults. Scenarios within a part take turns
round by round, and figures are medians, so runs are comparable; absolute
numbers still depend on the machine and JDK.

### `JsonSchemaDateTruncator`

Same walker pattern, applied to `{"type":"string","format":"date"}` fields:
if the document value is a full RFC 3339 timestamp (contains `T`), the
time-of-day is stripped, leaving just `YYYY-MM-DD`. Already-date-only strings
and values that don't look like timestamps are left untouched.

Useful as a preprocessing step before `BsonSchemaConverter`'s
`format: date` → `pattern: ^\d{4}-\d{2}-\d{2}$` validator: callers that
supply full timestamps for date-only fields will pass validation rather than
get rejected.

**API**

```java
JsonSchemaDateTruncator.convert(document, schema);   // mutates in place
```

**CLI**

```bash
java jsonschema.JsonSchemaDateTruncator <schema.json> <document.json>
```

Prints the converted document as pretty JSON.

### `SchemaGuidelineChecker`

Schema-level checks against the CVS data-modelling guidelines, run on the
standard JSON schema before any BSON translation (the translation itself is
unchanged).

- **Rule 1:** a field declaration must not carry both `format` and `pattern`.
- **Rule 2:** a `type` array must not list more than one non-null type (e.g. `["string","number"]`); values of several types must be clauses of an `anyOf`.
- **Rule 3:** `const` must not be used — MongoDB does not support it. Use a one-element `enum`.
- **Rule 4:** an `enum` that is a branch of an `anyOf` must list only non-empty strings (`null` goes in a separate `{"type":"null"}` branch).
- **Rule 5:** in an `anyOf` with a `decimal` branch, every other string branch must list its values in an `enum` or use `"format": "non-decimal"`. A bare `{"type":"string"}` would compete with the decimal branch for the same values.
- **Rule 6:** `"format": "non-decimal"` is only allowed as a branch of an `anyOf` that also has a `decimal` branch, or as a `$defs` / `definitions` entry that such a branch references.

For rules 4 and 5, `anyOf` branches that are internal `$ref`s are resolved to
classify them; the violation is reported at the branch.

The walker covers `properties`, `patternProperties`, `additionalProperties`,
`items` / `prefixItems`, `contains`, `allOf` / `anyOf` / `oneOf`, `not`,
`if` / `then` / `else`, `dependentSchemas`, `propertyNames`, `$defs` and
`definitions`. Data-carrying keywords (`enum`, `const`, `default`, `examples`)
are not descended into. One error is reported per offending field and rule, as
its JSON pointer plus a message naming the rule, e.g.
`both "format" and "pattern" are set; use one or the other (guideline rule 1)`.

**API**

```java
List<SchemaGuidelineChecker.Violation> v = SchemaGuidelineChecker.check(schema);  // empty = clean
```

**CLI**

```bash
java jsonschema.SchemaGuidelineChecker <schema.json>
```

Prints `OK` or one line per violation, exit status 1 if any were found.
`SchemaValidator` runs this check as its second step and stops with the same
listing if the schema violates a rule.

### `SchemaValidator`

End-to-end pipeline against a local MongoDB. Each step is logged as it runs:

1. Parse the JSON schema.
2. Check it against the modelling guidelines via `SchemaGuidelineChecker`; stop with a per-field listing if it fails.
3. Convert it to a BSON schema via `BsonSchemaConverter`.
4. Drop and recreate the collection `bson_schema_check.validation_target` on `mongodb://localhost:27017`, installing the BSON schema as a `$jsonSchema` validator.
5. Read the sample document — parsed as **Extended JSON**, so EJSON syntax such as `{"$numberDecimal":"123.45"}` or `{"$oid":"…"}` is honoured.
6. Run `JsonSchemaTypeConverter` to upgrade any remaining plain-string fields to native Java types.
7. Insert the document, which triggers MongoDB's validator.

On success: `SUCCESS: document was accepted by the MongoDB validator.`. On
rejection: a pretty-printed multi-line version of MongoDB's
`schemaRulesNotSatisfied` detail is written to stderr, pinpointing the failing
property and rule.

Relative paths are resolved against `/Users/andre.spiegel/Downloads/cvs`
(this base directory is a `private static final` in the source — adjust to
your own root if you fork). Absolute paths starting with `/` are used verbatim.

**CLI**

```bash
java jsonschema.SchemaValidator <schema.json> <document.json>
```

### `Demo`

The main class wired to `mvn exec:java`. Runs `JsonSchemaTypeConverter` over a
hard-coded sample document, prints the upgraded values, then runs
`BsonSchemaConverter` over the same schema and prints the resulting BSON form.

## Sample inputs

`sample-schema.json` and `sample-document.json` in the project root drive the
`Demo` and are good starting points for `SchemaValidator`. `date-schema.json`
and `date-document.json` are larger realistic samples used in performance
checks of `JsonSchemaDateTruncator`.
