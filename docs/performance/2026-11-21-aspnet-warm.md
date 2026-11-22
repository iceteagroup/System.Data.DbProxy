# DbProxy performance run 2026-11-21 17:39 UTC

Server: http://127.0.0.1:5100/dbproxy; rows: 100000; machine: 4 cores, .NET 10.0.15

## First connection in a fresh process

| Database | DbProxy first Open (ms) | HTTP requests | native first Open (ms) |
|---|---|---|---|
| sqlite | 100.9 | 2 | 20.0 |
| postgresql | 2.2 | 2 | 124.3 |
| sqlserver | 2.0 | 2 | 252.6 |
| mysql | 2.3 | 2 | 65.6 |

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
| sqlite | 0.70 / 0.04 | 222 / 2 | 220,555 / 605,594 | 0.36 | 225,275 / 421,663 | 70.4 |
| postgresql | 0.63 / 0.01 | 209 / 109 | 1,032,913 / 1,254,713 | 0.82 | 644,621 / 1,044,301 | 52.6 |
| sqlserver | 0.52 / 0.02 | 586 / 342 | 772,563 / 1,401,070 | 0.55 | 584,512 / 987,821 | 52.6 |
| mysql | 0.60 / 0.13 | 213 / 61 | 789,128 / 833,938 | 0.95 | 579,473 / 707,949 | 52.6 |

Rows: `id int, name varchar(40), amount decimal(12,2), created datetime, ratio double`; read with `GetValues` on every row; median of 7 runs after a warm-up run, each after a full GC. Bytes per row: response bytes of one complete read (all blocks, the close included) ÷ rows.
## Reading rows with and without Prefetch, under simulated network latency

Each HTTP request is delayed by the round-trip time before it is sent (the service and databases are local).

| Database | RTT (ms) | rows | sync Read, Prefetch off / on (ms) | ReadAsync, Prefetch off / on (ms) | ReadAsync + 5 µs work per row, off / on (ms) | fetch requests | native (ms, no added latency) |
|---|---|---|---|---|---|---|---|
| sqlite | 0 | 100,000 | 473 / 447 | 488 / 455 | 1026 / 800 | 10 | 173 |
| sqlite | 5 | 100,000 | 508 / 509 | 534 / 502 | 1116 / 869 | 10 | 173 |
| sqlite | 20 | 100,000 | 709 / 679 | 669 / 664 | 1224 / 896 | 10 | 173 |
| postgresql | 0 | 100,000 | 107 / 96 | 106 / 96 | 668 / 589 | 10 | 78 |
| postgresql | 5 | 100,000 | 169 / 160 | 184 / 155 | 743 / 600 | 10 | 78 |
| postgresql | 20 | 100,000 | 342 / 309 | 311 / 292 | 874 / 651 | 10 | 78 |
| sqlserver | 0 | 100,000 | 154 / 140 | 151 / 143 | 727 / 603 | 10 | 73 |
| sqlserver | 5 | 100,000 | 232 / 217 | 235 / 209 | 798 / 615 | 10 | 73 |
| sqlserver | 20 | 100,000 | 386 / 371 | 357 / 356 | 936 / 683 | 10 | 73 |
| mysql | 0 | 100,000 | 164 / 132 | 149 / 157 | 716 / 588 | 10 | 147 |
| mysql | 5 | 100,000 | 216 / 190 | 228 / 193 | 760 / 618 | 10 | 147 |
| mysql | 20 | 100,000 | 364 / 348 | 336 / 320 | 920 / 687 | 10 | 147 |

Median of 7 runs after a warm-up run; `GetValues` on every row (the "5 µs work" column also busy-waits 5 µs per row, standing in for an application that does something with each row). Fetch Size 100 growing ×4 per block up to 16 384 rows (defaults).

