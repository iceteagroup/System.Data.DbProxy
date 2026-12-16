# DbProxy wire protocol — version 1

Status: **normative**. Three server implementations (ASP.NET Core, Java, Node.js) and one
client (the .NET ADO.NET provider `System.Data.DbProxy`) implement this document. A server is
correct when the conformance suite (`conformance/`) passes against it; where this document and
the suite disagree, the suite is the tie-breaker and this document is fixed.

Key words MUST, SHOULD, MAY are used as in RFC 2119.

Contents

1. [Model](#1-model)
2. [Choice of encoding](#2-choice-of-encoding)
3. [Transport](#3-transport)
4. [Binary encoding](#4-binary-encoding)
5. [Sessions: connection id, token, lifetime](#5-sessions)
6. [Operations](#6-operations)
7. [Readers and row buffering](#7-readers-and-row-buffering)
8. [Errors](#8-errors)
9. [Versioning and capabilities](#9-versioning-and-capabilities)
10. [Value semantics and the .NET type contract](#10-value-semantics-and-the-net-type-contract)
11. [Per-database type mapping](#11-per-database-type-mapping)
12. [Parameters and SQL text](#12-parameters-and-sql-text)
13. [Schema information](#13-schema-information)
14. [Limits](#14-limits)

---

## 1. Model

DbProxy is a tunnel for ADO.NET. Every ADO.NET call that would talk to the database becomes one
HTTPS request to the service, which performs the same call on the real database with a real
driver and returns the outcome.

* **Session = connection.** `open` creates one real database connection on the server and
  returns its id. Every later request carries that id. `close` (or the idle timeout) ends it.
  There is no connection pooling inside a session; a server MAY pool real connections underneath
  exactly as the driver itself would (the driver's own pooling setting is honoured).
* **Security = the database's own.** User id and password from the client are handed to the
  real database. The service stores no credentials and has no accounts of its own.
* **Fixed targets.** The server configuration names the databases (targets). The client picks
  a target by name; it can never supply a host, port or file name.
* **The reader is the server's reader.** A data reader stays open on the server connection; the
  client fetches blocks of rows from it (§7).

The client is the source of truth for the ADO.NET behaviour the application sees; servers are
the source of truth for *values*. The contract between them is §10–§11: whatever the server's
driver stack, the client must surface the same .NET values and types that the reference .NET
driver for that database would surface.

## 2. Choice of encoding

The protocol uses a **compact, self-describing binary encoding** (§4) for every request and
response body. Typed JSON was considered and rejected:

| Criterion | Typed JSON | Chosen binary encoding |
|---|---|---|
| 64-bit integers | JavaScript `JSON.parse` loses precision above 2^53, so `Int64`/`UInt64` must become strings | 8 raw bytes, read with `BigInt` in JS, `long` in Java |
| `decimal` full precision (SQL Server 38 digits, PostgreSQL 131072 digits) | must be a string, then re-parsed and its scale reconstructed | unscaled two's-complement big integer + scale; maps 1:1 to Java `BigDecimal` and .NET `BigInteger` |
| float/double exactness | decimal text round-trip depends on each runtime's formatter | raw IEEE-754 bits |
| binary data | base64, +33 % size and a decode pass | raw bytes |
| per-value type (SQLite dynamic typing, `sql_variant`, NULL) | a `{type, value}` object per value, large | one tag byte per value |
| size of a 10 000 × 5 integer result | ≈ 400 KB (objects) | ≈ 250 KB (tag + 4 bytes) |
| implementable identically in C#, Java, JS | yes | yes: little-endian fixed-width numbers, LEB128 varints and UTF-8 only; `BinaryPrimitives`, `ByteBuffer`, `DataView` |
| human readability | good | poor — mitigated by `tools/dbpx-dump` decoders in each implementation's tests |

Type fidelity decides it: with JSON, every type-sensitive value needs an escape hatch, and the
escape hatches are where three independent implementations would diverge. The binary encoding
is also self-describing (every value carries its tag; envelopes are `field id → value` maps),
so unknown fields can be skipped and the protocol can grow without a new major version.

## 3. Transport

### 3.1 Endpoints

Given the service base URL `B` (from the connection string, e.g. `https://db.example.com/dbproxy`):

| Method | URL | Purpose |
|---|---|---|
| `GET` | `B/` | Discovery. Returns JSON `{"protocol":"dbproxy","versions":[1],"server":"<impl>/<version>"}`. No authentication, no target list. |
| `POST` | `B/v1/{op}` | One protocol operation. `{op}` is one of the names in §6. |
| `OPTIONS` | `B/v1/{op}` | CORS preflight (§3.4). |

`{op}` is lowercase ASCII with `-`. Unknown ops → HTTP 404 with an error body (`kind = protocol`), checked before
anything else.

### 3.2 Bodies and headers

* Request: `Content-Type: application/vnd.dbproxy`, body = one encoded **Struct** (§4.4).
* Response: `Content-Type: application/vnd.dbproxy`, body = one encoded Struct. Both success and
  failure responses use this body; a failure response contains field `1 = error` (§8).
* HTTP status: `200` for every response that is a protocol answer, including database errors.
  Non-200 codes are used only when the request could not be processed as a protocol request:
  `400` malformed body, `403` plain HTTP refused (§3.3), `404` unknown op, `405` wrong method,
  `413` request larger than the limit, `415` wrong content type, `429` a per-client limit was
  hit, `500` unexpected server failure, `503` server shutting down. Non-200 responses SHOULD
  still carry an error body; a client MUST cope with a missing or non-DbProxy body.
* Compression: standard HTTP `Content-Encoding` (gzip, br) MAY be applied by the server or a
  reverse proxy when the client advertises it. It is transparent to the protocol.
* Caching: servers MUST send `Cache-Control: no-store` on every response.

### 3.3 TLS

Servers MUST refuse requests that did not arrive over TLS, with `403`, unless the request's
remote address is a loopback address **and** the server was explicitly configured to allow
insecure loopback for development. Behind a TLS-terminating reverse proxy the server MAY trust
`X-Forwarded-Proto: https` only from proxy addresses listed in its configuration.

Clients MUST refuse an `http://` base URL unless the host is `localhost`, `127.0.0.1` or `[::1]`.

### 3.4 CORS

Browser clients on another origin trigger a preflight (the content type is not a "simple" one).
Servers MUST support configuring an allow-list of origins; for an allowed origin they answer the
preflight with `Access-Control-Allow-Origin: <origin>`, `Access-Control-Allow-Methods: POST`,
`Access-Control-Allow-Headers: Content-Type`, `Access-Control-Max-Age: 600`, and add
`Access-Control-Allow-Origin` and `Vary: Origin` to the actual responses. Credentials mode is not
needed (the protocol uses no cookies). The default allow-list is empty (same-origin only).

### 3.5 Concurrency on the wire

A client MAY have several requests in flight for one connection (for example `cancel` while
`execute` runs). The server serialises operations per connection in arrival order, except
`cancel`, which MUST be processed immediately without waiting for the connection.

## 4. Binary encoding

### 4.1 Primitives

* Fixed-width integers and IEEE-754 floats are **little-endian**.
* `varint` is unsigned LEB128 (7 bits per byte, high bit = continuation), at most 10 bytes,
  value range 0 … 2^64−1. Encoders MUST use the shortest form.
* `zigzag` is a signed varint: `(n << 1) ^ (n >> 63)`.
* `bytes` is `varint length` followed by that many bytes.
* `utf8` is `bytes` holding UTF-8. Encoders MUST replace unpaired UTF-16 surrogates with U+FFFD
  (an unpaired surrogate cannot be represented in UTF-8; this is the only lossy case of the
  protocol and is listed in §10.5).

### 4.2 Tagged values

Every value is one **tag byte** followed by a payload. Tags `0x00–0x1F` are data values, which may
appear in rows, parameters and tables. Tags `0x20–0x2F` are structural and appear only in
envelopes.

| Tag | Name | Payload | .NET type on the client |
|---|---|---|---|
| `0x00` | Null | — | `DBNull.Value` |
| `0x01` | False | — | `bool` |
| `0x02` | True | — | `bool` |
| `0x03` | Byte | u8 | `byte` |
| `0x04` | SByte | i8 | `sbyte` |
| `0x05` | Int16 | i16 | `short` |
| `0x06` | UInt16 | u16 | `ushort` |
| `0x07` | Int32 | i32 | `int` |
| `0x08` | UInt32 | u32 | `uint` |
| `0x09` | Int64 | i64 | `long` |
| `0x0A` | UInt64 | u64 | `ulong` |
| `0x0B` | Single | f32 bits | `float` |
| `0x0C` | Double | f64 bits | `double` |
| `0x0D` | Decimal | `zigzag scale`, `bytes unscaled` | `decimal` (§10.2) |
| `0x0E` | DecimalSpecial | u8: 0 = NaN, 1 = +∞, 2 = −∞ | see §10.2 |
| `0x0F` | String | `utf8` | `string` |
| `0x10` | Char | u16 UTF-16 code unit | `char` |
| `0x11` | Guid | 16 bytes, RFC 4122 order | `Guid` |
| `0x12` | Binary | `bytes` | `byte[]` |
| `0x13` | DateTime | i64 ticks, u8 kind | `DateTime` (§10.3) |
| `0x14` | DateTimeOffset | i64 ticks of the local clock time, i16 offset in minutes | `DateTimeOffset` |
| `0x15` | TimeSpan | i64 ticks | `TimeSpan` |
| `0x16` | DateOnly | i32 day number (0 = 0001-01-01) | `DateOnly` |
| `0x17` | TimeOnly | i64 ticks since midnight | `TimeOnly` |
| `0x18` | Array | u8 element tag, u8 flags, u8 rank, rank × `varint` lengths, elements | `T[]` (§10.4) |
| `0x19` | ValueError | u8 error kind, `utf8` message | throws on access (§10.6) |
| `0x1A` | TypeRef | `utf8` CLR type name | `System.Type` (schema tables only, §13) |
| `0x20` | List | `varint count`, values | — |
| `0x21` | Struct | repeated (`varint field id ≥ 1`, value), then `varint 0` | — |
| `0x22` | RowBlock | `varint columns`, `u32 rows`, rows × columns data values | — |
| `0x23` | Table | §4.5 | `DataTable` |

Notes:

* *Ticks* are 100-nanosecond units, as in .NET. Day numbers and ticks count from
  0001-01-01T00:00:00 in the proleptic Gregorian calendar.
* *Guid byte order*: the 16 bytes are the hex digits of the canonical text form
  `xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx` in order (big-endian, RFC 4122). This is **not**
  `Guid.ToByteArray()` order; .NET implementations use `Guid.TryWriteBytes(span, bigEndian: true, out _)`.
* *Decimal*: `unscaled` is the two's-complement big-endian encoding of the unscaled integer in the
  minimum number of bytes (Java `BigInteger.toByteArray()`, .NET
  `BigInteger.ToByteArray(isUnsigned: false, isBigEndian: true)`). Value = unscaled × 10^(−scale).
  Scale may be negative. Zero is one byte `0x00`. Trailing zeros are significant: `1.50` is
  unscaled 150, scale 2 and MUST stay so.
* *DateTime kind*: 0 = Unspecified, 1 = Utc, 2 = Local. For kind 2 the ticks are **UTC** ticks and
  the client converts them to its own local time zone (§10.3).
* An Array's elements are full tagged values (Null allowed). Elements of one array all have the
  element tag or Null. The element tag names the .NET element type; `0x02` (True) stands for `bool`, and `0x00`
  (Null) means a heterogeneous `object[]` whose elements carry their own tags (Null stays `DBNull`). Flags bit 0
  set means the element type is `Nullable<T>` (for example `int?[]`). Elements are written in row-major order;
  rank is 1 to 3.
* The RowBlock row count is a fixed u32 so that a server can patch it after streaming the rows.

### 4.3 Data values inside rows

A RowBlock carries only data tags (`0x00–0x19`). Rows are written row-major. The column count
MUST equal the field count of the result set it belongs to.

### 4.4 Struct

A Struct is the envelope type: a map from small positive integers (field ids) to tagged values,
written as `0x21`, then pairs `varint id, value`, then `varint 0`. Field ids may appear in any order
and MUST NOT repeat. A decoder MUST skip fields it does not know (every value is
self-delimiting). A field that is absent has its documented default. A request or response body
is exactly one Struct and nothing after it.

### 4.5 Table

```
0x23
utf8   table name
varint column count
  per column: utf8 column name, utf8 CLR type name of the column (DataColumn.DataType)
varint row count
  rows × columns data values (Null allowed, TypeRef allowed)
```

CLR type names are full names (`System.String`, `System.Int32`, `System.Type`, …). §13 lists
the names a client must understand.

## 5. Sessions

### 5.1 Identity

`open` returns:

* `connectionId` — 16 random bytes from a cryptographically secure generator. It identifies the
  session in diagnostics (servers log at most its first 4 bytes in hex).
* `token` — 32 random bytes from a cryptographically secure generator. It is the bearer secret of
  the session. The server keeps only its SHA-256 hash and compares hashes in constant time.

Every later request carries both (fields 1 and 2 of the request Struct). A request with an
unknown id, or a token that does not match, gets error `kind = session` and is otherwise
indistinguishable (no oracle for valid ids). Servers MAY additionally bind a session to the
client address that opened it (configuration `bindToClientAddress`, default off because mobile
clients change address).

### 5.2 Lifetime

* A session ends on `close`, on the idle timeout, on server shutdown, or when the database drops
  the connection.
* **Idle timeout.** A session with no request for `idleTimeout` seconds (server configuration,
  default 300; reported in the `open` response) is closed by the server: open readers are closed,
  an open transaction is **rolled back**, the real connection is closed — exactly what a database
  does when a client vanishes. A session is never idle while a request is being processed.
* After the end, requests get `kind = session`. The client then reports the connection as
  `Broken`, and further commands fail until the application closes and reopens it.

### 5.3 What a session holds

One real connection; at most one transaction (with its id); zero or more open readers (ids); and
the command currently executing (for `cancel`). Ids for transactions and readers are positive
`Int32` values unique within the session; they are not secrets (the session token protects them).

### 5.4 Numbered requests (capability `replay`)

HTTP gives no answer to "did my request arrive?" when a connection drops: the request may have been lost before the
server saw it, or the server may have run it and the response was lost. Resending blindly could run an `INSERT`
twice; never resending turns every network hiccup into a broken connection. With the optional capability `replay`
the client resends and the server guarantees that **each request runs at most once**.

* **Negotiation.** The client lists `replay` in `open` (field 9). A server that supports it answers with `replay` in
  its capabilities. Without that answer the client MUST NOT resend anything but `open` (below) and the server ignores
  fields 100–101.
* **Open.** The `open` request carries `openNonce` (field 102, Binary(16), random per `Open()` call, the same for
  every resend of that call). A server that supports `replay` remembers the response of each nonce for at least
  2 minutes; an `open` with a known nonce gets the stored response (the same session) instead of opening a second
  one, and if the first is still running it waits for it. A server without `replay` ignores the nonce; a resent open
  then creates a second session, which the idle timeout ends — harmless, so the client MAY resend `open` either way.
* **Sequence numbers.** Every later request except `cancel` carries `seq` (field 100, Int64, 1, 2, 3, … per session,
  assigned when the request is first built and kept for its resends) and `ack` (field 101, Int64: the highest `seq`
  such that the client has received the responses of it and of every lower `seq`).
* **Server.** For a session with `replay`, the first request with a given `seq` is processed normally and its
  complete response (HTTP status and body) is stored. A request with a `seq` already seen is **not processed again**:
  it gets the stored response, waiting for it while the original is still running. Responses with `seq ≤ ack` are
  discarded when a request carrying that `ack` arrives. A server MAY bound the cache (the ASP.NET Core server keeps
  the 8 most recent unacknowledged responses); a correct client has at most one request in flight besides `cancel`.
* **When the client resends.** Only when the failure leaves the outcome unknown and the service may be reachable: the
  connection could not be made or was reset, the response was cut off, or a gateway answered HTTP 502, 503 or 504
  without a DbProxy body. Not after an HTTP timeout (the command's own timeout has then expired) and not after any
  DbProxy response, including error responses. Resends back off (100 ms doubling to 2 s; a client that cannot wait,
  such as a synchronous call in a browser, MAY instead resend at once a bounded number of times) and stop when the
  connection-string `Retry Window` (seconds, default 30, `0` disables) has elapsed; then the original transport error
  is raised and the connection is broken as after any network failure (§5.2).
* **Security.** The cache is per session and reached only with the session token; the open-nonce cache answers only
  someone who knows the 16 random bytes the client generated, which travel over TLS like the password.

## 6. Operations

Every request Struct has:

| Id | Name | Type | Notes |
|---|---|---|---|
| 1 | connectionId | Binary(16) | absent only for `open` |
| 2 | token | Binary(32) | absent only for `open` |
| 100 | seq | Int64 | only with capability `replay`; absent for `open` and `cancel` (§5.4) |
| 101 | ack | Int64 | only with capability `replay` (§5.4) |

Every response Struct may have:

| Id | Name | Type | Notes |
|---|---|---|---|
| 1 | error | Struct | present ⇔ the operation failed (§8) |
| 2 | notices | List of Struct | informational messages raised during the operation (§8.3) |

Operation-specific fields start at id 3. In the tables, "Int32" means tag `0x07`, "Bool" tags
`0x01/0x02`, "String" tag `0x0F`, and so on.

### 6.1 `open`

Request:

| Id | Name | Type | Notes |
|---|---|---|---|
| 3 | target | String | target name from the server configuration; required |
| 4 | user | String | passed to the database; absent ⇒ none |
| 5 | password | String | passed to the database; never logged |
| 6 | options | List of Struct {1 key: String, 2 value: String} | pass-through connection-string keywords (§6.1.1) |
| 7 | connectTimeout | Int32 | seconds; server caps it |
| 8 | protocolVersion | Int32 | highest minor version the client speaks (currently 0) |
| 9 | capabilities | List of String | capabilities the client supports (§9) |
| 10 | clientName | String | informational, e.g. `DbProxy.Client/1.0 (browser)` |
| 102 | openNonce | Binary(16) | random per `Open()` call, repeated by resends (§5.4) |

Response:

| Id | Name | Type | Notes |
|---|---|---|---|
| 3 | connectionId | Binary(16) | |
| 4 | token | Binary(32) | |
| 5 | serverVersion | String | `DbConnection.ServerVersion` of the real connection |
| 6 | database | String | `DbConnection.Database` |
| 7 | dataSource | String | `DbConnection.DataSource`; servers return the target name unless configured to reveal the real one |
| 8 | protocolVersion | Int32 | negotiated minor version = min(client, server) |
| 9 | capabilities | List of String | the subset of the client's capabilities the server will use |
| 10 | idleTimeout | Int32 | seconds |
| 11 | provider | String | `sqlite`, `postgresql`, `sqlserver`, `mysql` or `oracle` |
| 12 | dialect | Struct | §6.1.2 |
| 13 | limits | Struct | §14 |
| 14 | serverName | String | implementation and version, e.g. `DbProxy.Server.AspNetCore/1.0` |

#### 6.1.1 Pass-through options

The client sends every connection-string keyword it does not consume itself (§ client guide) as
an option. The server applies an option to the real connection string **only if its key is in
the target's allow-list** (configuration; matched case-insensitively after the driver's own
keyword normalisation). Any other key is rejected with `kind = target` and the message
`Connection string keyword '<key>' is not allowed for target '<name>'.` Keys that select the
host, port, file, pipe, or any credential source other than user/password (Kerberos, key files,
certificates) MUST NOT be allow-listed by default; servers SHOULD refuse to start with such keys in
an allow-list unless explicitly forced.

#### 6.1.2 Dialect

| Id | Name | Type | Example (SQL Server) |
|---|---|---|---|
| 1 | quotePrefix | String | `[` |
| 2 | quoteSuffix | String | `]` |
| 3 | parameterMarker | String | `@` — prefix of a named parameter in SQL text |
| 4 | supportsNamedParameters | Bool | true |
| 5 | supportsSavepoints | Bool | `DbTransaction.SupportsSavepoints` of the real driver |
| 6 | canCreateBatch | Bool | `DbProviderFactory.CanCreateBatch` of the reference driver |
| 7 | catalogSeparator | String | `.` |
| 8 | schemaSeparator | String | `.` |

### 6.2 `close`

Request: common fields only. Response: empty. Closes readers, rolls back an open transaction,
closes the real connection. Closing an unknown or already closed session succeeds (idempotent).

### 6.3 `ping`

Request: common fields. Response: empty. Resets the idle timer. The client does **not** ping on
its own; idleness is meant to end sessions.

### 6.4 `change-database`

Request: 3 `database` String. Response: 3 `database` String (the new `DbConnection.Database`).
Servers MUST refuse when the target's configuration does not allow it (`kind = target`).

### 6.5 `begin`

Request: 3 `isolationLevel` Int32 (`System.Data.IsolationLevel` numeric value; `-1` =
Unspecified). Response: 3 `transactionId` Int32, 4 `isolationLevel` Int32 (the value the real
`DbTransaction.IsolationLevel` reports), 5 `supportsSavepoints` Bool (`DbTransaction.SupportsSavepoints` of the real
transaction — false for SqlClient even though it implements Save).

### 6.6 `commit`, `rollback`

Request: 3 `transactionId` Int32; for `rollback` optionally 4 `savepoint` String (rollback to that
savepoint, keeping the transaction). Response: empty.

### 6.7 `savepoint`

Request: 3 `transactionId`, 4 `name` String, 5 `action` Int32 (1 = Save, 2 = Release).
Response: empty.

### 6.8 `execute`

Request:

| Id | Name | Type | Notes |
|---|---|---|---|
| 3 | transactionId | Int32 | 0 or absent = the command has no transaction |
| 4 | commandText | String | |
| 5 | commandType | Int32 | `System.Data.CommandType`: 1 Text, 4 StoredProcedure, 512 TableDirect |
| 6 | commandTimeout | Int32 | seconds, 0 = infinite |
| 7 | parameters | List of Struct | §6.8.1 |
| 8 | mode | Int32 | 1 NonQuery, 2 Scalar, 3 Reader |
| 9 | behavior | Int32 | `System.Data.CommandBehavior` flags (Reader mode) |
| 10 | maxRows | Int32 | first block size in rows (Reader mode, §7) |
| 11 | maxBytes | Int32 | first block size in bytes (Reader mode) |
| 12 | prepare | Bool | the application called `Prepare()`; the server calls `Prepare()` on the real command |

The server associates the real command with the session's transaction when `transactionId`
matches it, and with no transaction when it is 0 — so the driver's own rule about commands and
pending transactions (for example SqlClient's "ExecuteReader requires the command to have a
transaction…") applies unchanged. A `transactionId` that is not the session's current
transaction is an `exception` error with type `System.InvalidOperationException`.

#### 6.8.1 Parameter

| Id | Name | Type | Notes |
|---|---|---|---|
| 1 | name | String | as the application set it, prefix included or not |
| 2 | direction | Int32 | `ParameterDirection`: 1 Input, 2 Output, 3 InputOutput, 6 ReturnValue |
| 3 | dbType | Int32 | `System.Data.DbType` value, **absent if the application never set it** |
| 4 | size | Int32 | absent ⇒ 0 |
| 5 | precision | Int32 | absent ⇒ 0 |
| 6 | scale | Int32 | absent ⇒ 0 |
| 7 | isNullable | Bool | |
| 8 | value | data value | absent ⇒ the parameter's Value is `null` (not `DBNull`) |
| 9 | dataTypeName | String | database type name, e.g. `jsonb`, `nvarchar(max)`; optional |

The server MUST NOT set the real parameter's `DbType` when field 3 is absent: drivers infer
differently from the .NET value, and the reference behaviour is the driver's inference.

Response:

| Id | Name | Type | Notes |
|---|---|---|---|
| 3 | recordsAffected | Int32 | NonQuery: the return value; Reader: `RecordsAffected` so far |
| 4 | outputs | List of Struct {1 index: Int32, 2 value: data value} | Output/InputOutput/ReturnValue parameters, by index in the request list. NonQuery/Scalar: final values. Reader: the values right after `ExecuteReader` (Npgsql has filled them already; SqlClient has reset them to `null`); the final values come with `next-result`/`close-reader`. An absent `value` means `null`, Null means `DBNull`. |
| 5 | scalar | data value | Scalar mode; absent ⇒ `null` (no rows), Null ⇒ `DBNull` |
| 6 | readerId | Int32 | Reader mode |
| 7 | result | Struct ResultSet | Reader mode: the first result set (§7.2) |

### 6.9 `fetch`

Request: 3 `readerId`, 4 `maxRows` Int32, 5 `maxBytes` Int32. Response: 3 `rows` RowBlock,
4 `endOfResult` Bool, 5 `pendingError` Error Struct (§7.4).

### 6.10 `next-result`

Request: 3 `readerId`, 4 `maxRows`, 5 `maxBytes`. Response: 3 `hasResult` Bool; if true,
4 `result` ResultSet; if false the server has also **closed the reader** and the response carries
5 `recordsAffected` Int32 and 6 `outputs` (as in §6.8).

### 6.11 `close-reader`

Request: 3 `readerId`. Response: 3 `recordsAffected` Int32, 4 `outputs`. Closing a reader the
server already closed (after `next-result` returned false) is a no-op that returns the same values.

### 6.12 `reader-schema`

Request: 3 `readerId`, 4 `kind` Int32 (1 = `GetSchemaTable()`, 2 = `GetColumnSchema()`).
Response: 3 `table` Table (kind 1; Null when the driver returned null) or 4 `columns` List of
Struct DbColumn (kind 2, §13.2). Refers to the reader's current result set.

### 6.13 `get-schema`

Request: 3 `collection` String (absent ⇒ `GetSchema()`), 4 `restrictions` List of String/Null.
Response: 3 `table` Table.

### 6.14 `cancel`

Request: 3 `mode` Int32: 1 = `DbCommand.Cancel()` semantics (the server calls `Cancel()` on the
command running on the session or owning its open reader); 2 = cancellation-token semantics (the
server cancels the `CancellationToken` it passed to the running async call). Response: empty.
Cancel never fails because nothing is running; it is then a no-op. The result of the cancelled
operation arrives on the cancelled operation's own response.

### 6.15 `execute-batch` (capability `batch`)

Only when the capability `batch` was negotiated in `open` (the server offers it when the target's driver supports
`DbBatch`: SqlClient, Npgsql and MySqlConnector do, Microsoft.Data.Sqlite does not). Request: the fields of `execute`
except 4, 5 and 7, plus 13 `commands`: List of Struct {1 `commandText` String, 2 `commandType` Int32, 3 `parameters`
List of Parameter}. The server builds one `DbBatch` with one `DbBatchCommand` per entry and runs it in the requested
mode. Response: as `execute`; `outputs` entries carry 3 `command` (index in `commands`); and 8
`batchRecordsAffected` List of Int32 — `DbBatchCommand.RecordsAffected` of every command — in NonQuery/Scalar mode,
**also in a failure response** (the drivers report counts of the commands that ran), and in the `next-result` (field 7)
or `close-reader` (field 5) response that closes a batch's reader.

## 7. Readers and row buffering

### 7.1 Blocks

One HTTP request per `Read()` would be unusable, so rows travel in blocks. A request that may
return rows (`execute` in Reader mode, `fetch`, `next-result`) carries `maxRows` and `maxBytes`.
The server reads rows from the real reader and stops after the row that makes either limit
reached — so a block holds at least one row when any remain, and may exceed `maxBytes` by at most
one row. `endOfResult = true` means the real reader's `Read()` returned false for this result
set; the client then never fetches again for it.

Servers cap both values by their own limits (§14). The client decides the sizes; the reference
client starts at `Fetch Size` rows (default 100) and 256 KiB, multiplies by 4 on each further fetch
of the same result up to `Max Fetch Size` rows (default 16 384) and 4 MiB, and starts at the
maximum when it knows the whole result will be read (`DbDataAdapter.Fill`, `DataTable.Load`).
`CommandBehavior.SingleRow` uses 1 row.

### 7.2 ResultSet

| Id | Name | Type | Notes |
|---|---|---|---|
| 1 | fields | List of Struct Field | empty for a result with no columns |
| 2 | rows | RowBlock | first block |
| 3 | endOfResult | Bool | |
| 4 | hasRows | Bool | `DbDataReader.HasRows` |
| 5 | schemaTable | Table | present when `behavior` has `KeyInfo` or `SchemaOnly` |
| 6 | recordsAffected | Int32 | `RecordsAffected` at this point |
| 7 | visibleFieldCount | Int32 | absent ⇒ equal to the field count |
| 8 | pendingError | Error Struct | §7.4 |

Field:

| Id | Name | Type | Notes |
|---|---|---|---|
| 1 | name | String | `GetName(i)` |
| 2 | dataTypeName | String | `GetDataTypeName(i)` as the reference driver reports it |
| 3 | fieldType | String | CLR full name of `GetFieldType(i)` per §11 |
| 4 | dynamicType | Bool | true when the type is per value (SQLite only): on a row, `GetFieldType(i)` returns the type of that row's value; on a NULL value it returns the type it last returned for the column, else `fieldType` |
| 5 | fieldTypeError | String | the reference driver cannot name a CLR type for the column (Npgsql: unmapped enum): `GetFieldType(i)` and every value access of the column, NULL included, throw `InvalidCastException` with this message; `IsDBNull` works |
| 6 | dataTypeFromValue | Bool | SQLite: the column has no declared type (an expression), so on a row `GetDataTypeName(i)` is the storage class of that row's value (`INTEGER`, `REAL`, `TEXT`, `BLOB` for NULL and binary), `BLOB` after the last row, and `dataTypeName` (the first row's) before the first `Read` |
| 7 | precision | Int32 | Oracle INTERVAL columns: the leading-field precision (`DAY(n)`, `YEAR(n)`), which ODP.NET's `GetString` uses |
| 8 | scale | Int32 | Oracle INTERVAL DAY TO SECOND columns: the fractional-second precision |

### 7.3 Lifecycle

The reader stays open on the server until `close-reader`, until `next-result` returns false, or
until the session ends. While it is open, the real connection is busy exactly as it would be for
a native driver (most drivers refuse a second command; SQL Server with MARS accepts it). Fetching
a block must not be observable as reading ahead:

* values are copied; the real reader is positioned after the last row sent and `GetSchemaTable` still refers
  to the same result set until `next-result`;
* metadata that the reference driver derives from the *current row* is captured when the result set starts
  and reported from that capture (SQLite: `DataTypeName` of columns without a declared type, in `fields`, the
  schema table and `GetColumnSchema`);
* errors raised while reading ahead are not raised early (§7.4).

### 7.4 Errors while reading ahead

When reading a row for a block fails (for example SQL Server raises *Divide by zero* while producing the
second row), the server stops the block before that row, sets `endOfResult`, and returns the exception as
`pendingError` beside the rows read so far. The client raises it from the `Read()` call that moves past the
last delivered row — the call that raises it with the native driver. A value-level failure of one cell is
not such an error; it is a ValueError (§10.6). Cancellation of the fetch itself is the fetch's own error.

## 8. Errors

### 8.1 Error Struct

| Id | Name | Type | Notes |
|---|---|---|---|
| 1 | kind | String | see 8.2 |
| 2 | message | String | the exception message, unchanged |
| 3 | exceptionType | String | full name of the original exception type |
| 4 | errorCode | Int32 | `DbException.ErrorCode` |
| 5 | sqlState | String | `DbException.SqlState` |
| 6 | number | Int32 | provider error number: SqlClient `Number`, MySqlConnector `Number`, Sqlite `SqliteErrorCode`, ODP.NET `Number` (ORA-nnnnn); absent for PostgreSQL |
| 7 | state | Int32 | SQL Server `State` |
| 8 | class | Int32 | SQL Server `Class` (severity) |
| 9 | server | String | SQL Server `Server` |
| 10 | procedure | String | SQL Server `Procedure` |
| 11 | lineNumber | Int32 | SQL Server `LineNumber` |
| 12 | isTransient | Bool | `DbException.IsTransient` |
| 13 | errors | List of Struct | the individual errors (SqlClient `Errors`), same layout minus 12–13 |
| 14 | properties | List of Struct {1 name String, 2 value data value} | other provider fields (PostgreSQL: `Severity`, `InvariantSeverity`, `MessageText`, `Detail`, `Hint`, `Position`, `InternalPosition`, `InternalQuery`, `Where`, `SchemaName`, `TableName`, `ColumnName`, `DataTypeName`, `ConstraintName`, `File`, `Line`, `Routine`; SQLite: `SqliteExtendedErrorCode`) |

### 8.2 Kinds

| kind | Meaning | Client throws |
|---|---|---|
| `database` | the driver raised a `DbException` (or the Java/Node equivalent mapped per §11) | `DbProxyException` carrying all fields |
| `exception` | the driver or ADO.NET raised a non-database exception | the same BCL type when it is one of `InvalidOperationException`, `ArgumentException`, `ArgumentOutOfRangeException`, `InvalidCastException`, `OverflowException`, `FormatException`, `NotSupportedException`, `IndexOutOfRangeException`, `TimeoutException`, `OperationCanceledException`; otherwise `DbProxyException` |
| `canceled` | the operation was cancelled through cancellation-token semantics | `OperationCanceledException` bound to the caller's token |
| `session` | unknown/expired session or wrong token | `DbProxyException`; connection becomes `Broken` |
| `target` | unknown target, option not allowed, operation not allowed for the target | `DbProxyException` |
| `limit` | a server limit was exceeded (§14) | `DbProxyException` |
| `protocol` | malformed request, unsupported version | `DbProxyException` |
| `rejected` | a server-side hook refused the operation (docs/HOOKS.md); carries the hook's message and optionally `number` and `sqlState` | `DbProxyException` |
| `server` | any other failure of the service; carries the exception's message and `exceptionType` (servers MAY send a generic message instead, by configuration) | `DbProxyException` |

No exception may escape a server: every failure — of the database, the driver, a hook or the service itself — is
answered with an Error Struct. Servers MUST NOT put stack traces, configuration values or credentials into errors
themselves. The message of `database` and `exception` errors is the driver's message unchanged — it is what the
database itself returns. The message of a `server` error is the exception's own message, which the server does not
control: an unexpected failure (a DNS or socket error, a hook's exception) can name a host, port or file. Servers
MUST therefore offer a setting that replaces it with a generic message (`HideServerErrorDetails` in ASP.NET Core,
`hideServerErrorDetails` in Node.js, see each server's documentation), and deployments that must not reveal their
internals SHOULD turn it on.

### 8.3 Notices

`notices` (response field 2) carries informational messages the database produced during the
operation (SQL Server `PRINT`/`RAISERROR` with severity ≤ 10 → `SqlConnection.InfoMessage`;
PostgreSQL notices; MySQL warnings when the driver raises them as `InfoMessage`). Each entry uses
the Error Struct layout with `kind = notice`. The client raises
`DbProxyConnection.InfoMessage` with them, in order, before the operation returns.

## 9. Versioning and capabilities

* **Major version** is the `/v1/` path segment. An incompatible change gets `/v2/`; a server MAY
  serve several majors side by side. `GET B/` lists them.
* **Minor version** is negotiated in `open` (min of both sides). Minor versions only add fields,
  ops and capabilities, never change meanings.
* **Capabilities** are strings. The client lists what it supports; the server answers with the
  subset it will use. A server MUST NOT send a tag, field or behaviour gated by a capability that
  was not negotiated. Defined in v1.0: `batch` (§6.15, optional), `replay` (§5.4, optional). Reserved: `stream` (streamed fetch responses),
  `compress-rows`.
* Unknown **fields** are skipped. Unknown **tags** are fatal (they cannot be skipped safely), which
  is why new tags are always capability-gated.

## 10. Value semantics and the .NET type contract

### 10.1 Principle

For every database supported, a reference .NET driver is fixed (§11). For a given SQL statement
and database, the client MUST surface to the application:

* the same `GetFieldType(i)`, `GetDataTypeName(i)` and `GetName(i)`,
* `GetValue(i)` returning a value of the same type and equal value
  (with `decimal` scale, `DateTime.Kind`, float bits and array element types all equal),
* the same exception type (§8.2) from typed getters that the reference driver would throw,

as the reference driver would when used directly. A server whose own driver stack returns other
types (JDBC, Node drivers) MUST convert per §11. The ASP.NET Core server uses the reference
driver and therefore converts nothing except where §11 says so.

Typed getters on the client (`GetInt32`, `GetString`, `GetFieldValue<T>`, …) convert from the
wire value with the rules of §10.7.

### 10.2 Decimal

The wire carries full precision. On the client, `GetValue`/`GetDecimal` produce a `decimal` with
the same scale when it fits (.NET `decimal`: 96-bit unscaled, scale 0–28). When it does not fit,
they throw `OverflowException` (that is what SqlClient, Npgsql and MySqlConnector do).
`GetFieldValue<BigInteger>` returns the value when the scale is ≤ 0 or all fractional digits are
zero. `GetDouble` converts. Scale > 28 that fits after removing trailing zeros is rounded exactly
as the reference driver does (rounding to 28 places toward the nearest, ties away from zero).
`DecimalSpecial` (PostgreSQL `NaN`, `Infinity`): `GetDouble` returns NaN/±∞; `GetValue` and
`GetDecimal` throw `InvalidCastException` (Npgsql's behaviour).

### 10.3 Date and time

* `DateTime` kind 0 (Unspecified) and 1 (Utc) are surfaced as is.
* Kind 2 (Local): the server sends the UTC instant; the client surfaces
  `utc.ToLocalTime()` — the value the reference driver would have produced running on the client.
* PostgreSQL `infinity`/`-infinity` are sent as `DateTime.MaxValue`/`MinValue` (Npgsql's default
  mapping). Values outside .NET range are sent as `ValueError` (InvalidCast).
* `DateTimeOffset` offsets are whole minutes; a database offset with seconds is rounded the way
  the reference driver rounds it.

### 10.4 Arrays

`Array` with rank 1 → `T[]` where `T` is the .NET type of the element tag; with rank > 1 →
`T[,…]`. A Null element in an array whose element type is a value type is not allowed (the server
sends `ValueError` InvalidCast instead, which is Npgsql's behaviour); in a `string[]` or `byte[][]`
it becomes `null`.

### 10.5 Strings

Strings are UTF-8 on the wire. An unpaired UTF-16 surrogate in a .NET string is replaced by U+FFFD
(databases that store such strings are SQL Server `nvarchar` and SQLite; this is a documented
deviation).

### 10.6 ValueError

When reading a value fails in the reference driver (out-of-range date, numeric too large for the
target type, interval with months read as `TimeSpan`…), that failure belongs to the value, not to
the row. The server sends `ValueError` with kind 1 InvalidCast, 2 Overflow, 3 NotSupported,
4 Format, 5 Argument, 6 InvalidOperation and the reference driver's message. The row is still
delivered; accessing that column (any getter, `GetValue`, `GetValues`, `IsDBNull` excepted) throws
the corresponding BCL exception. `IsDBNull` returns false.

### 10.7 Typed getters

Typed getters (`GetInt32`, `GetString`, `GetFieldValue<T>`, …) convert the wire value on the client with the
reference driver's rules for the session's `provider` (§11.2). They include which getters accept which column
types, checked versus unchecked numeric conversions, the exception for NULL (SqlClient `SqlNullValueException`,
Npgsql and MySqlConnector `InvalidCastException`, Microsoft.Data.Sqlite `InvalidOperationException`) and, for
`GetFieldValue<Nullable<T>>`, whether NULL yields null.

## 11. Per-database type mapping

The reference drivers are fixed per database; their measured behaviour is the contract:

| Database | Reference .NET driver | Version |
|---|---|---|
| SQLite | Microsoft.Data.Sqlite | 11.0.0 |
| PostgreSQL | Npgsql | 11.0.0 |
| SQL Server | Microsoft.Data.SqlClient | 7.1.2 |
| MySQL / MariaDB | MySqlConnector | 3.0.0 |
| Oracle | ODP.NET, fully managed (Oracle.ManagedDataAccess.Core) | 23.26.401 |

The type tables — `GetDataTypeName`, `GetFieldType` and the CLR type of `GetValue` for every column type of the
five conformance tables and for literal expressions — are generated from the reference traces into
[TYPE-MAPPING.md](TYPE-MAPPING.md). The complete observed behaviour of the reference drivers for every conformance
scenario (values, getters, errors, schema tables) is committed in `conformance/reference/<database>/*.native.txt`.
A server implementation reads those files as its specification and the conformance suite checks it.

### 11.1 Server obligations that are easy to miss

Values (`fields` and row values):

* **SQLite**: `dataTypeName` is the declared type as written (`INT`, `VARCHAR`, `DECIMAL`), else the storage class of
  the first row's value; `fieldType` follows the declared type's affinity (INTEGER→Int64, REAL/FLOAT/DOUBLE→Double,
  NUMERIC/BOOLEAN/DECIMAL-with-integer-affinity→Int64 or Double as listed, TEXT/DATE/DATETIME/GUID→String,
  BLOB→Byte[]), every field is `dynamicType`, values are Int64 / Double / String / Byte[] by storage class.
* **PostgreSQL**: `date` → DateOnly, `time` → TimeOnly, `timetz` → DateTimeOffset, `timestamp` → DateTime
  (Unspecified), `timestamptz` → DateTime (Utc), `interval` → TimeSpan (with months/years: ValueError
  InvalidCast), `infinity`/`-infinity` → MaxValue/MinValue of the CLR type, `numeric` → Decimal exactly as stored
  (scale kept; values beyond System.Decimal or NaN/±Infinity travel as Decimal/DecimalSpecial, never as errors),
  `money` → Decimal, `"char"` → Char, `oid` → UInt32, arrays → typed arrays with `fieldType` `System.Array`, arrays
  with NULL elements of a value type → ValueError InvalidCast, `json`/`jsonb`/`xml`/`citext`/`name`/enums →
  String, unmapped enums → `fieldTypeError`. Npgsql's `dataTypeName` spelling is used (`integer`,
  `character varying(20)`, `timestamp with time zone`, `integer[]`, the enum's own name).
* **SQL Server**: `decimal`/`numeric` beyond System.Decimal travel exactly (the client throws OverflowException on
  read); `sql_variant` → `fieldType` Object and each value with its own type; `time` → TimeSpan; `date` → DateTime;
  `datetimeoffset` → DateTimeOffset; `rowversion` → Byte[]; `xml` → String.
* **MySQL**: `TINYINT(1)` → Boolean (`dataTypeName` `BOOL`), `BIT(n)` → UInt64, `YEAR` → Int32, `CHAR(36)` → Guid,
  `BINARY(16)` → Byte[], unsigned types → unsigned CLR types, `DECIMAL` beyond System.Decimal → ValueError Format
  (MySqlConnector fails parsing it), `TIME` → TimeSpan, `JSON`/`ENUM`/`SET` → String.
* **Oracle**: `dataTypeName` is the `OracleDbType` name. `NUMBER(p,s)` → by precision and scale: scale ≤ 0 with
  p − s < 5 → Int16 (`Int16`), < 10 → Int32, < 19 → Int64, else Decimal; scale > 0 with p ≤ 7 → Single, p ≤ 15 →
  Double, else Decimal; unconstrained `NUMBER` → Decimal; `FLOAT(b)` → Double when ⌈b·0.30103⌉ ≤ 15, else Decimal.
  NUMBER values beyond System.Decimal travel exactly as Decimal (the client throws OverflowException on read, as
  ODP.NET's `GetValue` does). `BINARY_FLOAT`/`BINARY_DOUBLE` → Single/Double, `CHAR`/`NCHAR`/`VARCHAR2`/`NVARCHAR2`/
  `CLOB`/`NCLOB`/`LONG`/`JSON` → String (an empty LOB is `""`, not NULL), `RAW`/`LONG RAW`/`BLOB`/`BFILE` → Byte[],
  `DATE` and `TIMESTAMP` → DateTime (Unspecified), `TIMESTAMP WITH TIME ZONE` → DateTimeOffset,
  `TIMESTAMP WITH LOCAL TIME ZONE` → DateTime in the server machine's time zone (ODP.NET's session time zone),
  `INTERVAL YEAR TO MONTH` → Int64 (months, `dataTypeName` `IntervalYM`), `INTERVAL DAY TO SECOND` → TimeSpan
  (`IntervalDS`; both with Field `precision`/`scale`), `BOOLEAN` → Boolean, `ROWID` → String (`Varchar2`).

Errors (Error Struct, §8): `message`, `errorCode` and `exceptionType` are those of the reference driver's
exception: SqlClient `Microsoft.Data.SqlClient.SqlException` (errorCode −2146232060, `number`, `state`, `class`,
`procedure`, `lineNumber`, all `errors`); Npgsql `Npgsql.PostgresException` (errorCode −2147467259, message
`"<SQLSTATE>: <text>"` followed by `"\n\nPOSITION: n"` when the server reported a position, properties Severity,
MessageText, Detail, Hint, Position, …); MySqlConnector `MySqlConnector.MySqlException` (`number` = server error
number, `sqlState`); Microsoft.Data.Sqlite `Microsoft.Data.Sqlite.SqliteException` (message
`"SQLite Error <code>: '<sqlite3_errmsg>'."`, `number` = result code, property SqliteExtendedErrorCode); ODP.NET
`Oracle.ManagedDataAccess.Client.OracleException` (errorCode −2147467259, message `"ORA-nnnnn: <text>"` followed by
`"\n"` and the help URL `https://docs.oracle.com/error-help/db/ora-nnnnn/`, `number` = the ORA number, one entry in
`errors`).
`ErrorTests` in `conformance/reference` lists the exact values for the common error classes.

Behaviour that the server reproduces rather than the client: which statements of a batch produce result sets
(SqlClient skips non-query statements; Npgsql and MySqlConnector report a field-less result for them; ODP.NET runs one
statement per command and returns PL/SQL implicit results, `DBMS_SQL.RETURN_RESULT`, as further results), the
`recordsAffected` values (−1 for SELECT on SqlClient, the sum of all statements…; ODP.NET: DML only, −1 otherwise), `HasRows`, the isolation level
reported by `begin`, the schema tables of `reader-schema` and `get-schema` with the reference driver's column
set and column types.

### 11.2 Getter conversions on the client

Typed getters (`GetInt32`, `GetFieldValue<T>`, …) run on the client and follow the reference driver's rules, so
servers do not take part. In short (the complete matrix is TypeTests.TypeMatrix in `conformance/reference`):

* SqlClient: exact types only (`GetFieldValue<DateOnly>` on `date`, `<TimeOnly>` on `time`); NULL →
  `SqlNullValueException`; `GetChar` → `NotSupportedException`.
* Npgsql: integer types convert to each other (checked), to float/double/decimal; float↔double; numeric to
  integers (checked) and floating point; text to char and to UTF-8 bytes; date/time/timestamp to their raw
  PostgreSQL integer representations; NULL → `InvalidCastException`, but `GetFieldValue<T?>` → null when `T`
  suits the column.
* MySqlConnector: integer types convert to each other (checked) and to bool, never to floating point; decimal
  converts to everything numeric; strings parse to dates; 16-byte binaries to Guid; NULL → `InvalidCastException`
  even for `GetFieldValue<T?>`.
* Microsoft.Data.Sqlite: SQLite's own conversions between storage classes (`sqlite3_column_int64/double/text/blob`),
  julian days for dates from numbers; NULL → `InvalidOperationException`.

### 11.3 Documented deviations

These differences from the reference driver are known, intentional and checked by the suite (it records
`deviation:<id>` for both runs). Everything else must be identical.

| id | Difference | Reason |
|---|---|---|
| `pg-array-bytes` | Npgsql returns the raw PostgreSQL binary encoding when an array is read as `byte[]`; DbProxy throws InvalidCastException | arrays travel as values, not as PostgreSQL wire bytes |
| `pg-date-raw-int`, `pg-timestamp-raw-long` | `GetInt32` on `date` / `GetInt64` on `timestamp(tz)` at the MinValue sentinel: a real 0001-01-01 and `-infinity` cannot be told apart | both arrive as MinValue; DbProxy answers as for `-infinity` |
| `schema-provider-types` | schema-table cells holding driver-specific CLR objects (Npgsql `PostgresType`…) arrive as their string form in object-typed columns | the client cannot load driver types (trimming/AOT, browser) |
| `sqlite-version-before-open` | `ServerVersion` of a never-opened connection throws instead of returning the SQLite library version | the version is known only after the session exists |
| `dapper-npgsql-arrays` | Dapper passes arrays as parameters only when the connection type is `NpgsqlConnection`; through DbProxy it expands `IN @list` like for other providers | Dapper keys this on the connection's type name |
| (unicode) | unpaired UTF-16 surrogates in strings become U+FFFD | UTF-8 on the wire |
| (Local DateTime parameters) | a `DateTime` of kind Local is sent as an instant; drivers that use the clock value of a Local DateTime (SqlClient) see the server's local clock | DateTime.Local is machine-relative |
| (DataSource) | `DbConnection.DataSource` is the target name unless the target sets `RevealDataSource` | does not reveal internal host names |
| (types without a CLR equivalent in the BCL) | Npgsql geometric/range/network types travel as their string form with `fieldType` String | the client cannot create Npgsql's types |
| (Oracle provider types) | ODP.NET's own accessors and types (`GetOracleDecimal`, `GetOracleTimeStampTZ`, `OracleDecimal`, …) are not available; a TIMESTAMP WITH TIME ZONE value travels as DateTimeOffset, so a time-zone region name (`Europe/Rome`) is not kept | the client cannot create ODP.NET's types |

## 12. Parameters and SQL text

SQL text is passed **unchanged** to the ASP.NET Core server, whose driver interprets parameter markers as the
reference driver does. The Java and Node servers MUST interpret the text the way the reference driver would and
translate it for their own driver, honouring string literals, quoted identifiers and comments:

| Database | Reference driver's syntax | Translation |
|---|---|---|
| SQLite | `@name`, `:name`, `$name` named; `?`, `?NNN` positional | bind by name (better-sqlite3 accepts the same syntax) or rewrite to `?` |
| PostgreSQL | Npgsql: `@name` (and `:name`) named parameters, rewritten by Npgsql to `$n`; `$n` positional when the parameters are unnamed | rewrite to `$n` (pg) or `?` (JDBC) |
| SQL Server | `@name`, resolved by the server through `sp_executesql`; variables declared in the batch are left alone | `EXEC sp_executesql @stmt, @params, …` with a declaration list built from the parameters as SqlClient builds it |
| MySQL | MySqlConnector substitutes `@name` / `?name` client-side; a `@var` that matches no parameter is an error unless `Allow User Variables=true` | client-side substitution with MySqlConnector's quoting rules |
| Oracle | ODP.NET (`BindByName = false`, its default): `:name` / `:n` placeholders are bound **by position**, in the order of the parameter collection, whatever their names; a statement without any placeholder gets no binds (extra parameters are ignored); `CommandType.StoredProcedure` calls the procedure in an anonymous block (`BEGIN name(:1, …); END;`, a return value first: `BEGIN :1 := name(…); END;`) | bind positionally through the driver (node-oracledb, ojdbc) |

Parameter value types travel as they are; when `dbType` is absent the server must let the value's own type decide
(what the reference driver's inference does), and when present it must use it. `dataTypeName` is an optional
hint applied before `dbType`.

## 13. Schema information

### 13.1 Tables

`GetSchemaTable()` and `GetSchema(...)` results travel as `Table` values with the column names
and column types of the reference driver. Values of type `System.Type` (the `DataType` and
`ProviderSpecificDataType` columns) travel as `TypeRef` with the full CLR name. The client maps
names of BCL types (`System.*`, `System.Data.SqlTypes.*`) to `Type` objects without reflection
(a fixed table, so trimming and AOT keep working) and maps any other name (for example a type
of the server's driver assembly) to `typeof(object)` in `ProviderSpecificDataType` and to the
§11 field type in `DataType`.

### 13.2 DbColumn

`reader-schema` kind 2 returns one Struct per column with the standard `DbColumn` properties:

| Id | Property | Type |
|---|---|---|
| 1 | ColumnName | String |
| 2 | ColumnOrdinal | Int32 |
| 3 | ColumnSize | Int32 |
| 4 | NumericPrecision | Int32 |
| 5 | NumericScale | Int32 |
| 6 | DataType | TypeRef |
| 7 | DataTypeName | String |
| 8 | AllowDBNull | Bool |
| 9 | BaseCatalogName | String |
| 10 | BaseColumnName | String |
| 11 | BaseSchemaName | String |
| 12 | BaseServerName | String |
| 13 | BaseTableName | String |
| 14 | IsAliased | Bool |
| 15 | IsAutoIncrement | Bool |
| 16 | IsExpression | Bool |
| 17 | IsHidden | Bool |
| 18 | IsIdentity | Bool |
| 19 | IsKey | Bool |
| 20 | IsLong | Bool |
| 21 | IsReadOnly | Bool |
| 22 | IsUnique | Bool |
| 23 | UdtAssemblyQualifiedName | String |

Absent ⇔ the reference driver's property is null.

## 14. Limits

The `open` response carries the limits the server enforces (Struct):

| Id | Name | Default | Error when exceeded |
|---|---|---|---|
| 1 | maxRequestBytes | 16 MiB | HTTP 413 |
| 2 | maxRowsPerFetch | 65 536 | silently capped |
| 3 | maxBytesPerFetch | 8 MiB | silently capped |
| 4 | maxOpenReaders | 16 per session | `limit` |
| 5 | maxSessionsPerClient | 32 per client address | `limit` (HTTP 429 on `open`) |
| 6 | maxSessions | 1 000 per server | `limit` (HTTP 429 on `open`) |
| 7 | maxCommandTimeout | 0 (no cap) | silently capped |

A single value larger than `maxBytesPerFetch` is still sent (a row is never split). Servers MAY also limit `open`
attempts per client address and time window (HTTP 429, `kind = limit`); the ASP.NET Core server's
`MaxOpenAttemptsPerMinute` is off by default.
