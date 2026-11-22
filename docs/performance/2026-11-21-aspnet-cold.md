# DbProxy performance run 2026-11-21 17:39 UTC

Server: http://127.0.0.1:5100/dbproxy; rows: 100000; machine: 4 cores, .NET 10.0.15

## First connection in a fresh process

| Database | DbProxy first Open (ms) | HTTP requests | native first Open (ms) |
|---|---|---|---|
| sqlite | 189.4 | 2 | 19.1 |
| postgresql | 126.0 | 2 | 136.8 |
| sqlserver | 288.5 | 2 | 280.9 |
| mysql | 100.6 | 2 | 66.9 |

## HTTP round trips per ADO.NET operation

| Operation | Requests |
|---|---|
| Open | 1 |
| ExecuteScalar | 1 |
| ExecuteNonQuery | 1 |
| ExecuteReader + read 1 row + Dispose | 2 |
| ExecuteReader + read 1 000 rows (Fetch Size 100, ×4 growth) + Dispose | 4 |
| DataAdapter.Fill 1 000 rows | 2 |
| Reader over 2 result sets (NextResult ×2) + Dispose | 3 |
| BeginTransaction + Commit | 2 |
| GetSchemaTable (after ExecuteReader) | 3 |
| Close | 1 |

("GetSchemaTable" counts the reader's execute, the schema request and the close.)

## Latency and throughput (warm)

| Database | Open+Close warm (ms) proxy / native | ExecuteScalar `SELECT 1` (µs) proxy / native | Read rows/s proxy / native | ratio | Fill rows/s proxy / native | bytes/row on the wire |
|---|---|---|---|---|---|---|
| sqlite | 1.71 / 0.03 | 410 / 2 | 213,860 / 547,206 | 0.39 | 215,999 / 426,828 | 70.4 |
| postgresql | 1.16 / 0.01 | 312 / 91 | 1,005,262 / 1,960,846 | 0.51 | 742,727 / 1,104,352 | 52.6 |
| sqlserver | 0.75 / 0.02 | 711 / 353 | 729,141 / 1,340,833 | 0.54 | 677,156 / 1,015,536 | 52.6 |
| mysql | 1.59 / 0.18 | 276 / 89 | 613,403 / 901,056 | 0.68 | 545,761 / 807,254 | 52.6 |

Rows: `id int, name varchar(40), amount decimal(12,2), created datetime, ratio double`; read with `GetValues` on every row; median of 7 runs after a warm-up run, each after a full GC. Bytes per row: response bytes of one complete read (all blocks, the close included) ÷ rows.
