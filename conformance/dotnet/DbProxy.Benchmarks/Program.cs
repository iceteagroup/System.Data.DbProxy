// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// DbProxy performance measurements (add --latencies 0,20 for the Prefetch section, --prefetch-only to run only it): DbProxy client through a running server vs the native driver on the same
// machine. Usage:
//   dotnet run -c Release -- --server http://localhost:5100/dbproxy --databases sqlite,postgresql --rows 100000
// The server must have the targets of conformance.json with database "dbproxy_perf" (see docs/PERFORMANCE.md).
using System.Data;
using System.Data.Common;
using System.Data.DbProxy;
using System.Diagnostics;
using System.Globalization;
using System.Text;
using Microsoft.Data.SqlClient;
using Microsoft.Data.Sqlite;
using MySqlConnector;
using Npgsql;

var opts = Args.Parse(args);
// Every measurement: one discarded warm-up run, then Runs timed runs, each after a full GC; the median is reported.
const int Runs = 7;
var counter = new CountingHandler(new HttpClientHandler
{
    ServerCertificateCustomValidationCallback = opts.InsecureTls ? HttpClientHandler.DangerousAcceptAnyServerCertificateValidator : null,
});
DbProxyPlatform.HttpMessageHandlerFactory = () => counter;

const string Password = "DbProxy_Test_2026!";
var databases = new Dictionary<string, (string Native, string User)>
{
    ["sqlite"] = ("Data Source=/tmp/dbproxy-conformance/dbproxy_perf.db", ""),
    ["postgresql"] = ($"Host=127.0.0.1;Port=5432;Database=dbproxy_perf;Username=postgres;Password={Password}", "postgres"),
    ["sqlserver"] = ($"Server=127.0.0.1,1433;Database=dbproxy_perf;User ID=sa;Password={Password};TrustServerCertificate=true", "sa"),
    ["mysql"] = ($"Server=127.0.0.1;Port=3306;Database=dbproxy_perf;User ID=dbproxy;Password={Password}", "dbproxy"),
};

DbConnection Native(string db) => db switch
{
    "sqlite" => new SqliteConnection(databases[db].Native),
    "postgresql" => new NpgsqlConnection(databases[db].Native),
    "sqlserver" => new SqlConnection(databases[db].Native),
    _ => new MySqlConnection(databases[db].Native),
};

DbConnection Proxy(string db, string? extra = null)
{
    var b = new DbProxyConnectionStringBuilder { Server = opts.Server, Target = db };
    if (databases[db].User.Length > 0) { b.UserID = databases[db].User; b.Password = Password; }
    return new DbProxyConnection(extra is null ? b.ConnectionString : b.ConnectionString + ";" + extra);
}

var report = new StringBuilder();
report.AppendLine($"# DbProxy performance run {DateTime.UtcNow:yyyy-MM-dd HH:mm} UTC");
report.AppendLine();
report.AppendLine($"Server: {opts.Server}; rows: {opts.Rows}; machine: {Environment.ProcessorCount} cores, .NET {Environment.Version}");
report.AppendLine();

if (!opts.PrefetchOnly) {
// ---------------------------------------------------------------- first connection (cold client process)
report.AppendLine("## First connection in a fresh process");
report.AppendLine();
report.AppendLine("| Database | DbProxy first Open (ms) | HTTP requests | native first Open (ms) |");
report.AppendLine("|---|---|---|---|");
foreach (var db in opts.Databases)
{
    var before = counter.Requests;
    var sw = Stopwatch.StartNew();
    await using (var c = Proxy(db)) { await c.OpenAsync(); }
    var proxyMs = sw.Elapsed.TotalMilliseconds;
    var requests = counter.Requests - before;
    sw.Restart();
    await using (var c = Native(db)) { await c.OpenAsync(); }
    var nativeMs = sw.Elapsed.TotalMilliseconds;
    report.AppendLine($"| {db} | {proxyMs:0.0} | {requests} | {nativeMs:0.0} |");
}
report.AppendLine();

foreach (var db in opts.Databases) await EnsureTable(db);

// ---------------------------------------------------------------- round trips per operation
report.AppendLine("## HTTP round trips per ADO.NET operation");
report.AppendLine();
report.AppendLine("| Operation | Requests |");
report.AppendLine("|---|---|");
{
    var db = opts.Databases[0];
    await using var c = Proxy(db);
    long Count(Action a) { var b = counter.Requests; a(); return counter.Requests - b; }
    report.AppendLine($"| Open | {Count(() => c.Open())} |");
    using var cmd = c.CreateCommand();
    cmd.CommandText = "SELECT 1";
    report.AppendLine($"| ExecuteScalar | {Count(() => cmd.ExecuteScalar())} |");
    report.AppendLine($"| ExecuteNonQuery | {Count(() => cmd.ExecuteNonQuery())} |");
    report.AppendLine($"| ExecuteReader + read 1 row + Dispose | {Count(() => { using var r = cmd.ExecuteReader(); while (r.Read()) { } })} |");
    cmd.CommandText = "SELECT id FROM perf_rows WHERE id <= 1000";
    report.AppendLine($"| ExecuteReader + read 1 000 rows (Fetch Size 100, ×4 growth) + Dispose | {Count(() => { using var r = cmd.ExecuteReader(); while (r.Read()) { } })} |");
    report.AppendLine($"| DataAdapter.Fill 1 000 rows | {Count(() => new DbProxyDataAdapter((DbProxyCommand)cmd).Fill(new DataTable()))} |");
    cmd.CommandText = "SELECT 1; SELECT 2";
    report.AppendLine($"| Reader over 2 result sets (NextResult ×2) + Dispose | {Count(() => { using var r = cmd.ExecuteReader(); do { while (r.Read()) { } } while (r.NextResult()); })} |");
    report.AppendLine($"| BeginTransaction + Commit | {Count(() => { using var tx = c.BeginTransaction(); tx.Commit(); })} |");
    report.AppendLine($"| GetSchemaTable (after ExecuteReader) | {Count(() => { cmd.CommandText = "SELECT 1"; using var r = cmd.ExecuteReader(); counter.Mark(); r.GetSchemaTable(); })} |");
    report.AppendLine($"| Close | {Count(() => c.Close())} |");
}
report.AppendLine();
report.AppendLine("(\"GetSchemaTable\" counts the reader's execute, the schema request and the close.)");
report.AppendLine();

// ---------------------------------------------------------------- latency and throughput
report.AppendLine("## Latency and throughput (warm)");
report.AppendLine();
report.AppendLine("| Database | Open+Close warm (ms) proxy / native | ExecuteScalar `SELECT 1` (µs) proxy / native | Read rows/s proxy / native | ratio | Fill rows/s proxy / native | bytes/row on the wire |");
report.AppendLine("|---|---|---|---|---|---|---|");
foreach (var db in opts.Databases)
{
    var openProxy = await Time(20, async () => { await using var c = Proxy(db); await c.OpenAsync(); });
    var openNative = await Time(20, async () => { await using var c = Native(db); await c.OpenAsync(); });

    double scalarProxy, scalarNative;
    await using (var c = Proxy(db))
    {
        await c.OpenAsync();
        using var cmd = c.CreateCommand(); cmd.CommandText = "SELECT 1";
        for (var i = 0; i < 50; i++) cmd.ExecuteScalar();
        scalarProxy = await Time(opts.Iterations, () => { cmd.ExecuteScalar(); return Task.CompletedTask; }) * 1000;
    }
    await using (var c = Native(db))
    {
        await c.OpenAsync();
        using var cmd = c.CreateCommand(); cmd.CommandText = "SELECT 1";
        for (var i = 0; i < 50; i++) cmd.ExecuteScalar();
        scalarNative = await Time(opts.Iterations, () => { cmd.ExecuteScalar(); return Task.CompletedTask; }) * 1000;
    }

    var sql = $"SELECT id, name, amount, created, ratio FROM perf_rows WHERE id <= {opts.Rows} ORDER BY id";
    long bytesBefore = 0, bytesOneRun = 0;
    var readProxy = await ReadAll(Proxy(db), sql, beforeWarmUp: () => bytesBefore = counter.ResponseBytes,
        afterWarmUp: () => bytesOneRun = counter.ResponseBytes - bytesBefore);
    var bytesPerRow = bytesOneRun / (double)opts.Rows;
    var readNative = await ReadAll(Native(db), sql);
    var fillProxy = await FillAll(Proxy(db), sql, proxy: true);
    var fillNative = await FillAll(Native(db), sql, proxy: false);
    report.AppendLine($"| {db} | {openProxy:0.00} / {openNative:0.00} | {scalarProxy:0} / {scalarNative:0} | {opts.Rows / readProxy:N0} / {opts.Rows / readNative:N0} | {readNative / readProxy:0.00} | {opts.Rows / fillProxy:N0} / {opts.Rows / fillNative:N0} | {bytesPerRow:0.0} |");
    Console.Error.WriteLine($"{db} done");
}
report.AppendLine();
report.AppendLine("Rows: `id int, name varchar(40), amount decimal(12,2), created datetime, ratio double`; read with `GetValues` on every row; median of 7 runs after a warm-up run, each after a full GC. Bytes per row: response bytes of one complete read (all blocks, the close included) ÷ rows.");
}
else
{
    foreach (var db in opts.Databases) await EnsureTable(db);
}

// ---------------------------------------------------------------- prefetch under network latency
if (opts.Latencies.Length > 0)
{
    report.AppendLine("## Reading rows with and without Prefetch, under simulated network latency");
    report.AppendLine();
    report.AppendLine("Each HTTP request is delayed by the round-trip time before it is sent (the service and databases are local).");
    report.AppendLine();
    report.AppendLine("| Database | RTT (ms) | rows | sync Read, Prefetch off / on (ms) | ReadAsync, Prefetch off / on (ms) | ReadAsync + 5 µs work per row, off / on (ms) | fetch requests | native (ms, no added latency) |");
    report.AppendLine("|---|---|---|---|---|---|---|---|");
    var sqlP = $"SELECT id, name, amount, created, ratio FROM perf_rows WHERE id <= {opts.Rows} ORDER BY id";
    foreach (var db in opts.Databases)
    {
        var native = await ReadAll(Native(db), sqlP) * 1000;
        foreach (var rtt in opts.Latencies)
        {
            counter.LatencyMs = rtt;
            var syncOff = await ReadAll(Proxy(db, "Prefetch=false"), sqlP) * 1000;
            var syncOn = await ReadAll(Proxy(db, "Prefetch=true"), sqlP) * 1000;
            var asyncOff = await ReadAllAsync(Proxy(db, "Prefetch=false"), sqlP) * 1000;
            var before = counter.Requests;
            var asyncOn = await ReadAllAsync(Proxy(db, "Prefetch=true"), sqlP) * 1000;
            var requests = (counter.Requests - before - 2) / (double)(Runs + 1); // minus open + close; per run (warm-up included)
            var workOff = await ReadAllAsync(Proxy(db, "Prefetch=false"), sqlP, workMicros: 5) * 1000;
            var workOn = await ReadAllAsync(Proxy(db, "Prefetch=true"), sqlP, workMicros: 5) * 1000;
            counter.LatencyMs = 0;
            report.AppendLine($"| {db} | {rtt} | {opts.Rows:N0} | {syncOff:0} / {syncOn:0} | {asyncOff:0} / {asyncOn:0} | {workOff:0} / {workOn:0} | {requests - 1:0} | {native:0} |");
            Console.Error.WriteLine($"{db} rtt {rtt} done");
        }
    }
    report.AppendLine();
    report.AppendLine("Median of 7 runs after a warm-up run; `GetValues` on every row (the \"5 µs work\" column also busy-waits 5 µs per row, standing in for an application that does something with each row). Fetch Size 100 growing ×4 per block up to 16 384 rows (defaults).");
    report.AppendLine();
}

Console.WriteLine(report.ToString());
if (opts.Output is not null) await File.WriteAllTextAsync(opts.Output, report.ToString());

// ---------------------------------------------------------------- helpers

async Task<double> Time(int n, Func<Task> action)
{
    var sw = Stopwatch.StartNew();
    for (var i = 0; i < n; i++) await action();
    return sw.Elapsed.TotalMilliseconds / n;
}

double Median(List<double> xs) { xs.Sort(); return xs[xs.Count / 2]; }

void Settle() { GC.Collect(); GC.WaitForPendingFinalizers(); GC.Collect(); }

async Task<double> ReadAll(DbConnection conn, string sql, Action? beforeWarmUp = null, Action? afterWarmUp = null)
{
    await using var c = conn;
    await c.OpenAsync();
    var times = new List<double>();
    for (var run = -1; run < Runs; run++)
    {
        Settle();
        if (run < 0) beforeWarmUp?.Invoke();
        using var cmd = c.CreateCommand();
        cmd.CommandText = sql;
        var sw = Stopwatch.StartNew();
        using (var r = cmd.ExecuteReader())
        {
            var values = new object[r.FieldCount];
            var n = 0;
            while (r.Read()) { r.GetValues(values); n++; }
            if (n != opts.Rows) throw new InvalidOperationException($"read {n} rows");
        }
        if (run >= 0) times.Add(sw.Elapsed.TotalSeconds);
        else afterWarmUp?.Invoke();
    }
    return Median(times);
}

async Task<double> ReadAllAsync(DbConnection conn, string sql, int workMicros = 0)
{
    var workTicks = workMicros * Stopwatch.Frequency / 1_000_000;
    await using var c = conn;
    await c.OpenAsync();
    var times = new List<double>();
    for (var run = -1; run < Runs; run++)
    {
        Settle();
        await using var cmd = c.CreateCommand();
        cmd.CommandText = sql;
        var sw = Stopwatch.StartNew();
        await using var r = await cmd.ExecuteReaderAsync();
        var values = new object[r.FieldCount];
        var n = 0;
        while (await r.ReadAsync())
        {
            r.GetValues(values);
            n++;
            if (workTicks > 0) { var until = Stopwatch.GetTimestamp() + workTicks; while (Stopwatch.GetTimestamp() < until) { } }
        }
        if (run >= 0) times.Add(sw.Elapsed.TotalSeconds);
        if (n != opts.Rows) throw new InvalidOperationException($"read {n} rows");
    }
    return Median(times);
}

async Task<double> FillAll(DbConnection conn, string sql, bool proxy)
{
    await using var c = conn;
    await c.OpenAsync();
    var times = new List<double>();
    for (var run = -1; run < Runs; run++)
    {
        Settle();
        using var cmd = c.CreateCommand();
        cmd.CommandText = sql;
        DbDataAdapter adapter = proxy ? new DbProxyDataAdapter((DbProxyCommand)cmd)
            : (DbDataAdapter?)(c is SqliteConnection ? null : DbProviderFactories.GetFactory(c)!.CreateDataAdapter()) ?? new SimpleAdapter();
        adapter.SelectCommand = cmd;
        var sw = Stopwatch.StartNew();
        var t = new DataTable();
        adapter.Fill(t);
        if (run >= 0) times.Add(sw.Elapsed.TotalSeconds);
        if (t.Rows.Count != opts.Rows) throw new InvalidOperationException($"filled {t.Rows.Count} rows");
    }
    return Median(times);
}

async Task EnsureTable(string db)
{
    await using var c = Native(db);
    await c.OpenAsync();
    using var cmd = c.CreateCommand();
    cmd.CommandText = "SELECT count(*) FROM perf_rows";
    try
    {
        if (Convert.ToInt64(await cmd.ExecuteScalarAsync(), CultureInfo.InvariantCulture) >= opts.Rows) return;
    }
    catch (DbException) { }
    cmd.CommandText = db == "sqlserver" ? "IF OBJECT_ID('perf_rows') IS NOT NULL DROP TABLE perf_rows" : "DROP TABLE IF EXISTS perf_rows";
    await cmd.ExecuteNonQueryAsync();
    cmd.CommandText = db switch
    {
        "sqlserver" => "CREATE TABLE perf_rows (id int PRIMARY KEY, name varchar(40), amount decimal(12,2), created datetime2, ratio float)",
        "sqlite" => "CREATE TABLE perf_rows (id INTEGER PRIMARY KEY, name VARCHAR(40), amount DECIMAL(12,2), created DATETIME, ratio DOUBLE)",
        "postgresql" => "CREATE TABLE perf_rows (id int PRIMARY KEY, name varchar(40), amount numeric(12,2), created timestamp, ratio double precision)",
        _ => "CREATE TABLE perf_rows (id INT PRIMARY KEY, name VARCHAR(40), amount DECIMAL(12,2), created DATETIME(6), ratio DOUBLE)",
    };
    await cmd.ExecuteNonQueryAsync();
    const int batch = 1000;
    for (var start = 1; start <= opts.Rows; start += batch)
    {
        var sb = new StringBuilder("INSERT INTO perf_rows (id, name, amount, created, ratio) VALUES ");
        for (var i = start; i < start + batch && i <= opts.Rows; i++)
        {
            if (i > start) sb.Append(',');
            sb.Append(CultureInfo.InvariantCulture, $"({i}, 'name {i} {new string('x', i % 20)}', {i % 100000}.{i % 100:00}, '2024-01-01 {i % 24:00}:{i % 60:00}:{i % 60:00}', {i / 7.0:R})");
        }
        cmd.CommandText = sb.ToString();
        await cmd.ExecuteNonQueryAsync();
    }
}

sealed class SimpleAdapter : DbDataAdapter { }

sealed class CountingHandler : DelegatingHandler
{
    public long Requests;
    public long ResponseBytes;
    public CountingHandler(HttpMessageHandler inner) : base(inner) { }
    public volatile int LatencyMs;
    public void Mark() { }
    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        Interlocked.Increment(ref Requests);
        if (LatencyMs > 0) await Task.Delay(LatencyMs, cancellationToken);
        var response = await base.SendAsync(request, cancellationToken);
        Interlocked.Add(ref ResponseBytes, response.Content.Headers.ContentLength ?? 0);
        return response;
    }
    protected override HttpResponseMessage Send(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        Interlocked.Increment(ref Requests);
        if (LatencyMs > 0) Thread.Sleep(LatencyMs);
        var response = base.Send(request, cancellationToken);
        Interlocked.Add(ref ResponseBytes, response.Content.Headers.ContentLength ?? 0);
        return response;
    }
}

sealed record Args(string Server, string[] Databases, int Rows, int Iterations, bool InsecureTls, string? Output, int[] Latencies, bool PrefetchOnly)
{
    public static Args Parse(string[] a)
    {
        string Get(string name, string def) { var i = Array.IndexOf(a, name); return i >= 0 && i + 1 < a.Length ? a[i + 1] : def; }
        return new Args(Get("--server", "http://localhost:5100/dbproxy"),
            Get("--databases", "sqlite,postgresql,sqlserver,mysql").Split(','),
            int.Parse(Get("--rows", "100000"), CultureInfo.InvariantCulture),
            int.Parse(Get("--iterations", "1000"), CultureInfo.InvariantCulture),
            a.Contains("--insecure-tls"), a.Contains("--output") ? Get("--output", "") : null,
            a.Contains("--latencies") ? Get("--latencies", "").Split(',').Select(x => int.Parse(x, CultureInfo.InvariantCulture)).ToArray() : Array.Empty<int>(),
            a.Contains("--prefetch-only"));
    }
}
