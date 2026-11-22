# Performance

What DbProxy costs compared with connecting to the database directly with its own .NET driver, measured on
2026-11-21 against all three servers. The raw reports are in [performance/](performance/); the tool is
`conformance/dotnet/DbProxy.Benchmarks`.

## Summary

* **Every call that reaches the database is one HTTP round trip** (table below). Over a network each one costs the
  network round-trip time plus the service's own overhead. On loopback a call cost 0.2–0.6 ms through the ASP.NET Core
  server (0.10–0.24 ms more than the native driver), 0.4–1.2 ms through the Node.js server (0.26–0.78 ms more) and
  0.4–0.7 ms through the Java server (0.30–0.46 ms more). Code that makes many small calls (a query per
  row in a loop) pays this per call; readers, `DataAdapter.Fill`, batches and set-based SQL pay it once.
* **Reading rows** costs few round trips: blocks grow ×4 up to 16 384 rows, so 100 000 rows take the execute plus 10
  fetches. On loopback the ASP.NET Core server reads at 0.36–0.95× the speed of the native driver, the Java server at
  0.29–0.70×, the Node.js server at 0.84× on SQLite but only 0.11–0.20× on the network databases (row conversion in
  JavaScript dominates).
* **Opening a connection** through a warm ASP.NET Core server costs 0.5–0.7 ms (the database drivers' own connection
  pools are reused on the server). The Node.js and Java servers open a new database login per session (no server-side
  pool): 2–17 ms. The first connection of a freshly started server costs what the database login costs natively
  (70–300 ms for the network databases here), plus the server's warm-up.
* **Prefetch** (requesting the next block while the application reads the current one) helps little for a loop that
  only reads values, and hides most of the network wait for an application that does work per row: with 5 µs of work
  per row and a 20 ms round trip, 100 000 PostgreSQL rows through the ASP.NET Core server take 651 ms instead of
  874 ms.
* **On the wire** a row of the test table (int, varchar(40), decimal, datetime, double) takes 52.6 bytes (70.4 on
  SQLite, which also sends the per-value storage class).

## Setup and method

* One machine with 4 virtual cores shared by everything: the benchmark client, the DbProxy server, and the databases
  (SQLite file, PostgreSQL 16.15, SQL Server 2022 16.0.4325, MariaDB 10.11.14). .NET 10.0.15, Node.js 22.23.5,
  OpenJDK 21.0.13. Plain HTTP on loopback (no TLS, no real network): absolute numbers are best cases; on a real
  network add the round-trip time per HTTP request. The "native" column is the reference .NET driver connecting to the
  same database directly, in the same process as the benchmark (for SQLite, in-process with no network at all).
* Each server was started fresh with `DBPROXY_SERVE_ONLY=1 DBPROXY_DATABASE_NAME=dbproxy_perf
  conformance/scripts/run-<server>.sh` and measured by two benchmark processes: the first right after the start
  ("cold server"), the second immediately after ("warm server"). The tables below use the warm run unless they say
  otherwise.
* Reads and fills: 100 000 rows of `perf_rows (id int, name varchar(40), amount decimal(12,2), created datetime,
  ratio double)`, `GetValues` on every row; one warm-up run is discarded, then the median of 7 runs, each after a full
  GC. `ExecuteScalar`: mean of 1 000 calls after 50 warm-up calls. Open+Close: mean of 20.
* Variance: the native PostgreSQL read rate varied by up to 65 % between runs on this shared machine
  (ranges are shown); treat the ratios as rough (±20 % or more).

```bash
DBPROXY_SERVE_ONLY=1 DBPROXY_DATABASE_NAME=dbproxy_perf conformance/scripts/run-aspnet.sh &   # or run-node.sh / run-java.sh
dotnet run -c Release --project conformance/dotnet/DbProxy.Benchmarks -- \
    --server http://127.0.0.1:5100/dbproxy --rows 100000 --latencies 0,5,20 --output report.md
```

## Round trips per operation

The same for the three servers (the client decides them):

| Operation | HTTP requests |
|---|---|
| `Open` | 1 |
| `ExecuteScalar`, `ExecuteNonQuery` | 1 |
| `ExecuteReader`, read 1 row, `Dispose` | 2 |
| `ExecuteReader`, read 1 000 rows, `Dispose` (blocks of 100, 400, 1 600) | 4 |
| `DataAdapter.Fill`, 1 000 rows | 2 |
| reader over 2 result sets (`NextResult` ×2), `Dispose` | 3 |
| `BeginTransaction` + `Commit` | 2 |
| `ExecuteReader` + `GetSchemaTable` + `Dispose` | 3 |
| `Close` | 1 |
| 100 000 rows with default sizes | 11 (execute + 10 fetches) |

## Cost of one call

`ExecuteScalar("SELECT 1")`, µs per call (warm):

| Database | native | ASP.NET Core | Node.js | Java |
|---|---|---|---|---|
| sqlite | 2 | 222 | 457 | 466 |
| postgresql | 109 | 209 | 422 | 451 |
| sqlserver | 342 | 586 | 1205 | 693 |
| mysql | 61 | 213 | 360 | 381 |

Open + Close of a connection, ms (warm server):

| Database | native | ASP.NET Core | Node.js | Java |
|---|---|---|---|---|
| sqlite | 0.04 | 0.70 | 1.81 | 1.75 |
| postgresql | 0.01 | 0.63 | 8.25 | 9.83 |
| sqlserver | 0.02 | 0.52 | 13.64 | 16.84 |
| mysql | 0.13 | 0.60 | 2.09 | 4.37 |

The native drivers pool connections in the client process, so their Open is nearly free. The ASP.NET Core server
uses the same drivers and therefore their pools on the server side; the Node.js and Java servers create a new
database connection for every DbProxy session.

## Reading rows

`ExecuteReader` over 100 000 rows, rows per second (warm server; in brackets the ratio to the native driver measured
in the same run):

| Database | native (range over the 3 runs) | ASP.NET Core (× native) | Node.js (× native) | Java (× native) |
|---|---|---|---|---|
| sqlite | 605,594 – 618,045 | 220,555 (0.36) | 516,980 (0.84) | 425,234 (0.70) |
| postgresql | 1,254,713 – 2,073,837 | 1,032,913 (0.82) | 227,605 (0.18) | 596,520 (0.29) |
| sqlserver | 1,401,070 – 1,657,361 | 772,563 (0.55) | 162,597 (0.11) | 800,185 (0.48) |
| mysql | 810,644 – 915,507 | 789,128 (0.95) | 164,586 (0.20) | 602,594 (0.66) |

`DataAdapter.Fill` of the same 100 000 rows into a `DataTable`, rows per second:

| Database | native (range) | ASP.NET Core | Node.js | Java |
|---|---|---|---|---|
| sqlite | 421,663 – 453,331 | 225,275 | 528,459 | 468,419 |
| postgresql | 862,223 – 1,099,181 | 644,621 | 213,402 | 536,617 |
| sqlserver | 823,352 – 987,821 | 584,512 | 154,801 | 528,834 |
| mysql | 664,975 – 723,098 | 579,473 | 164,686 | 487,903 |

Notes:

* The service reads the rows with the real driver, encodes them, and the client decodes them: on loopback the cost is
  CPU, shared here by client, server and database.
* Node.js server: for PostgreSQL, SQL Server and MySQL, converting each value in JavaScript to the exact .NET
  representation dominates; its SQLite driver (better-sqlite3) is fast enough to come close to native.
* ASP.NET Core server, SQLite: the slowest of the three servers there, because of the per-value storage-class
  handling Microsoft.Data.Sqlite needs (a known hotspot, not optimised yet).
* Java server, PostgreSQL: results stream from the database as the client fetches blocks (the server sends commands
  as Npgsql does and reads the replies one message at a time), so a reader costs the server one block of memory:
  5 million rows were read through a server limited to a 64 MB heap (docs/SERVER-JAVA.md).

## First connection

Milliseconds for the first `Open` in a fresh client process, against a server that was just started ("cold") and
against the same server afterwards ("warm"); native: the reference driver's first `Open` in a fresh process.

| Database | native (fresh process) | ASP.NET Core: cold server / warm server | Node.js: cold server / warm server | Java: cold server / warm server |
|---|---|---|---|---|
| sqlite | 18 – 1046 | 189.4 / 100.9 | 127.8 / 91.6 | 580.8 / 95.0 |
| postgresql | 124 – 137 | 126.0 / 2.2 | 44.9 / 10.9 | 295.9 / 12.5 |
| sqlserver | 253 – 289 | 288.5 / 2.0 | 223.6 / 15.5 | 243.5 / 17.5 |
| mysql | 66 – 75 | 100.6 / 2.3 | 47.9 / 3.1 | 77.6 / 6.0 |

The databases are measured in the order shown, so the SQLite row also carries the one-time cost of a fresh .NET client
process (JIT compilation, HttpClient setup: about 100 ms); the rows after it show the cost per database with a warm
client. Against a cold server the first `Open` costs about what the database login costs natively (plus the server's
own warm-up: JIT for .NET and Java); against a warm ASP.NET Core server it costs 2 ms because the server's driver pools
already hold a connection.

## Network latency and Prefetch

Reading 100 000 rows with a simulated round-trip time (each HTTP request delayed by the RTT before it is sent),
milliseconds, Prefetch off / on. The last column but one stands in for an application that does something with each
row (a 5 µs busy-wait per row).

**ASP.NET Core server**

| Database | RTT (ms) | sync `Read`, Prefetch off / on | `ReadAsync`, off / on | `ReadAsync` + 5 µs work per row, off / on | native, no added latency |
|---|---|---|---|---|---|
| sqlite | 0 | 473 / 447 | 488 / 455 | 1026 / 800 | 173 |
| sqlite | 5 | 508 / 509 | 534 / 502 | 1116 / 869 | 173 |
| sqlite | 20 | 709 / 679 | 669 / 664 | 1224 / 896 | 173 |
| postgresql | 0 | 107 / 96 | 106 / 96 | 668 / 589 | 78 |
| postgresql | 5 | 169 / 160 | 184 / 155 | 743 / 600 | 78 |
| postgresql | 20 | 342 / 309 | 311 / 292 | 874 / 651 | 78 |
| sqlserver | 0 | 154 / 140 | 151 / 143 | 727 / 603 | 73 |
| sqlserver | 5 | 232 / 217 | 235 / 209 | 798 / 615 | 73 |
| sqlserver | 20 | 386 / 371 | 357 / 356 | 936 / 683 | 73 |
| mysql | 0 | 164 / 132 | 149 / 157 | 716 / 588 | 147 |
| mysql | 5 | 216 / 190 | 228 / 193 | 760 / 618 | 147 |
| mysql | 20 | 364 / 348 | 336 / 320 | 920 / 687 | 147 |

**Node.js server**

| Database | RTT (ms) | sync `Read`, Prefetch off / on | `ReadAsync`, off / on | `ReadAsync` + 5 µs work per row, off / on | native, no added latency |
|---|---|---|---|---|---|
| sqlite | 0 | 162 / 144 | 177 / 146 | 733 / 575 | 172 |
| sqlite | 5 | 229 / 228 | 237 / 229 | 837 / 635 | 172 |
| sqlite | 20 | 410 / 373 | 379 / 358 | 952 / 685 | 172 |
| postgresql | 0 | 464 / 477 | 472 / 472 | 1053 / 656 | 82 |
| postgresql | 5 | 558 / 548 | 529 / 545 | 1160 / 701 | 82 |
| postgresql | 20 | 707 / 661 | 697 / 627 | 1272 / 776 | 82 |
| sqlserver | 0 | 599 / 588 | 557 / 584 | 1175 / 720 | 69 |
| sqlserver | 5 | 663 / 629 | 650 / 615 | 1210 / 757 | 69 |
| sqlserver | 20 | 831 / 806 | 794 / 750 | 1381 / 892 | 69 |
| mysql | 0 | 571 / 552 | 613 / 565 | 1167 / 731 | 164 |
| mysql | 5 | 641 / 632 | 639 / 695 | 1281 / 766 | 164 |
| mysql | 20 | 806 / 764 | 808 / 799 | 1352 / 865 | 164 |

**Java server**

| Database | RTT (ms) | sync `Read`, Prefetch off / on | `ReadAsync`, off / on | `ReadAsync` + 5 µs work per row, off / on | native, no added latency |
|---|---|---|---|---|---|
| sqlite | 0 | 202 / 186 | 196 / 176 | 763 / 587 | 165 |
| sqlite | 5 | 284 / 263 | 275 / 258 | 855 / 602 | 165 |
| sqlite | 20 | 436 / 413 | 412 / 385 | 962 / 665 | 165 |
| postgresql | 0 | 159 / 144 | 185 / 145 | 737 / 615 | 51 |
| postgresql | 5 | 227 / 221 | 240 / 205 | 780 / 590 | 51 |
| postgresql | 20 | 382 / 363 | 348 / 345 | 920 / 667 | 51 |
| sqlserver | 0 | 132 / 135 | 119 / 127 | 697 / 583 | 51 |
| sqlserver | 5 | 192 / 176 | 210 / 186 | 789 / 1003 | 51 |
| sqlserver | 20 | 393 / 375 | 371 / 542 | 964 / 679 | 51 |
| mysql | 0 | 339 / 313 | 347 / 344 | 830 / 642 | 151 |
| mysql | 5 | 404 / 333 | 414 / 396 | 925 / 615 | 151 |
| mysql | 20 | 510 / 671 | 510 / 484 | 1004 / 747 | 151 |


With 11 round trips for 100 000 rows, a 20 ms round trip adds about 220 ms without Prefetch. A loop that only reads
values cannot hide it (the client consumes a block faster than the next one arrives); an application that spends time
on each row hides most of it. Some Java and Node.js measurements are noisy (single cells where "on" is slower); the
column with per-row work is consistent for all three servers.

## Not measured

* TLS (handshake on the first connection of a process, encryption per request), real networks, and many concurrent
  clients: everything here is one client on loopback.
* The browser (WebAssembly) client: its functional behaviour is verified (docs/CLIENT.md), its throughput is not
  measured.
* Large values (BLOBs, long texts) and wide rows.
