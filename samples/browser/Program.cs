// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Data;
using System.Data.DbProxy;
using System.Diagnostics;
using System.Runtime.InteropServices.JavaScript;
using System.Text;
using System.Threading.Tasks;

// The page calls the exported methods below (see wwwroot/main.js); Main only reports the platform.
Console.WriteLine($"DbProxy browser sample. Sync strategy: {DbProxyPlatform.SyncStrategy}");

public static partial class DbProxyDemo
{
    private static readonly System.Collections.Generic.List<DbProxyConnection> s_held = new();

    /// <summary>
    /// Opens a connection with a transaction and keeps both open (page-lifecycle check, ?lifecycle=1): when the page
    /// goes away the client closes the session through 'pagehide', so the service rolls back at once.
    /// </summary>
    [JSExport]
    public static async Task<string> HoldSessionAsync(string server, string target)
    {
        var conn = new DbProxyConnection($"Server={server};Target={target}");
        await conn.OpenAsync();
        var tx = await conn.BeginTransactionAsync();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.Transaction = (DbProxyTransaction)tx;
            cmd.CommandText = "SELECT 1";
            await cmd.ExecuteScalarAsync();
        }
        s_held.Add(conn);
        return $"holding {s_held.Count} open connection(s) with a transaction; CloseSessionsOnPageHide = {DbProxyPlatform.CloseSessionsOnPageHide}";
    }

    /// <summary>The asynchronous ADO.NET API: works in every browser.</summary>
    [JSExport]
    public static async Task<string> RunAsync(string server, string target)
    {
        var log = new StringBuilder();
        var sw = Stopwatch.StartNew();
        try
        {
            await using var connection = new DbProxyConnection($"Server={server};Target={target}");
            await connection.OpenAsync();
            log.AppendLine($"async: OpenAsync ok in {sw.ElapsedMilliseconds} ms, server {connection.ServerVersion}, provider {connection.Provider}");

            await using (var create = connection.CreateCommand())
            {
                create.CommandText = "CREATE TABLE IF NOT EXISTS demo (id INTEGER PRIMARY KEY, name TEXT, amount REAL, data BLOB); DELETE FROM demo;";
                await create.ExecuteNonQueryAsync();
            }
            await using (var tx = await connection.BeginTransactionAsync())
            await using (var insert = connection.CreateCommand())
            {
                insert.Transaction = (DbProxyTransaction)tx;
                insert.CommandText = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < @count) " +
                                     "INSERT INTO demo SELECT i, 'row ' || i || ' – ünïcode ✓', i * 1.5, randomblob(64) FROM n";
                insert.Parameters.AddWithValue("@count", 500);
                var inserted = await insert.ExecuteNonQueryAsync();
                await tx.CommitAsync();
                log.AppendLine($"async: inserted {inserted} rows in a transaction");
            }

            await using (var query = connection.CreateCommand())
            {
                query.CommandText = "SELECT id, name, amount, data FROM demo ORDER BY id";
                await using var reader = await query.ExecuteReaderAsync();
                var rows = 0;
                using var hash = System.Security.Cryptography.IncrementalHash.CreateHash(System.Security.Cryptography.HashAlgorithmName.SHA256);
                while (await reader.ReadAsync())
                {
                    rows++;
                    Append(hash, reader);
                }
                log.AppendLine($"async: read {rows} rows, content hash {Convert.ToHexString(hash.GetHashAndReset())[..16]}");
            }
            log.AppendLine($"async: total {sw.ElapsedMilliseconds} ms");
        }
        catch (Exception ex)
        {
            log.AppendLine("async FAILED: " + ex);
        }
        return log.ToString();
    }

    /// <summary>
    /// The synchronous ADO.NET API (Open, ExecuteScalar, ExecuteReader, DataAdapter.Fill) as most WinForms code uses it.
    /// In the browser it runs through the host's blocking hook, or the synchronous XMLHttpRequest fallback.
    /// </summary>
    [JSExport]
    public static string RunSync(string server, string target)
    {
        var log = new StringBuilder();
        log.AppendLine($"sync: strategy {DbProxyPlatform.SyncStrategy}");
        var sw = Stopwatch.StartNew();
        try
        {
            using var connection = new DbProxyConnection($"Server={server};Target={target}");
            connection.Open();
            log.AppendLine($"sync: Open ok in {sw.ElapsedMilliseconds} ms");
            using var count = connection.CreateCommand();
            count.CommandText = "SELECT count(*) FROM demo";
            log.AppendLine($"sync: ExecuteScalar -> {count.ExecuteScalar()}");

            using var query = connection.CreateCommand();
            query.CommandText = "SELECT id, name, amount, data FROM demo ORDER BY id";
            using (var reader = query.ExecuteReader())
            {
                var rows = 0;
                using var hash = System.Security.Cryptography.IncrementalHash.CreateHash(System.Security.Cryptography.HashAlgorithmName.SHA256);
                while (reader.Read())
                {
                    rows++;
                    Append(hash, reader);
                }
                log.AppendLine($"sync: ExecuteReader read {rows} rows, content hash {Convert.ToHexString(hash.GetHashAndReset())[..16]} (must equal the async hash)");
            }

            var table = new DataTable();
            new DbProxyDataAdapter(query).Fill(table);
            log.AppendLine($"sync: DataAdapter.Fill {table.Rows.Count} rows, columns {string.Join(",", Array.ConvertAll(table.Columns.Cast(), c => c.ColumnName + ":" + c.DataType.Name))}");

            using var tx = connection.BeginTransaction();
            using var update = connection.CreateCommand();
            update.Transaction = tx;
            update.CommandText = "UPDATE demo SET amount = amount + 1 WHERE id <= 10";
            log.AppendLine($"sync: UPDATE in transaction -> {update.ExecuteNonQuery()} rows, rolled back");
            tx.Rollback();
            log.AppendLine($"sync: total {sw.ElapsedMilliseconds} ms");
        }
        catch (Exception ex)
        {
            log.AppendLine("sync FAILED: " + ex.GetType().FullName + ": " + ex.Message);
        }
        return log.ToString();
    }
}

public static partial class DbProxyDemo
{
    private static void Append(System.Security.Cryptography.IncrementalHash hash, System.Data.Common.DbDataReader reader)
    {
        hash.AppendData(BitConverter.GetBytes(reader.GetInt64(0)));
        hash.AppendData(Encoding.UTF8.GetBytes(reader.GetString(1)));
        hash.AppendData(BitConverter.GetBytes(reader.GetDouble(2)));
        hash.AppendData((byte[])reader.GetValue(3));
    }
}

public static partial class DbProxyDemo
{
    /// <summary>What an application sees when no synchronous strategy is available.</summary>
    [JSExport]
    public static string RunSyncDisabled(string server, string target)
    {
        var previous = DbProxyPlatform.AllowSynchronousXhr;
        DbProxyPlatform.AllowSynchronousXhr = false;
        try
        {
            using var connection = new DbProxyConnection($"Server={server};Target={target}");
            connection.Open();
            return "sync disabled: Open unexpectedly succeeded";
        }
        catch (PlatformNotSupportedException ex)
        {
            return $"sync disabled: strategy {DbProxyPlatform.SyncStrategy}; Open threw PlatformNotSupportedException: {ex.Message}";
        }
        finally
        {
            DbProxyPlatform.AllowSynchronousXhr = previous;
        }
    }
}

public static partial class DbProxyDemo
{
    /// <summary>
    /// Runs one SQL statement with the values typed in the page and returns the result as JSON
    /// ({"columns":[{"name","type","dataType"}], "rows":[[...]], "rowCount", "elapsedMs"} or {"error", "kind", "number", "type"}).
    /// </summary>
    [JSExport]
    public static async Task<string> QueryAsync(string server, string target, string user, string password, string sql, bool synchronous, int maxRows)
    {
        var builder = new DbProxyConnectionStringBuilder { Server = server, Target = target };
        if (!string.IsNullOrEmpty(user)) builder.UserID = user;
        if (!string.IsNullOrEmpty(password)) builder.Password = password;
        var sw = Stopwatch.StartNew();
        var json = new StringBuilder();
        try
        {
            await using var connection = new DbProxyConnection(builder.ConnectionString);
            if (synchronous) connection.Open(); else await connection.OpenAsync();
            await using var command = connection.CreateCommand();
            command.CommandText = sql;
            await using var reader = synchronous ? command.ExecuteReader() : await command.ExecuteReaderAsync();
            json.Append("{\"server\":").Append(Json(connection.ServerVersion)).Append(",\"database\":").Append(Json(connection.Database));
            json.Append(",\"syncStrategy\":").Append(Json(synchronous ? DbProxyPlatform.SyncStrategy.ToString() : "async"));
            json.Append(",\"columns\":[");
            for (var i = 0; i < reader.FieldCount; i++)
            {
                if (i > 0) json.Append(',');
                json.Append("{\"name\":").Append(Json(reader.GetName(i)))
                    .Append(",\"type\":").Append(Json(reader.GetFieldType(i).Name))
                    .Append(",\"dataType\":").Append(Json(reader.GetDataTypeName(i))).Append('}');
            }
            json.Append("],\"rows\":[");
            var rows = 0;
            while (synchronous ? reader.Read() : await reader.ReadAsync())
            {
                if (rows < maxRows)
                {
                    if (rows > 0) json.Append(',');
                    json.Append('[');
                    for (var i = 0; i < reader.FieldCount; i++)
                    {
                        if (i > 0) json.Append(',');
                        var v = reader.GetValue(i);
                        json.Append(v is DBNull ? "null" : Json(v is byte[] b ? "0x" + Convert.ToHexString(b) : Convert.ToString(v, System.Globalization.CultureInfo.InvariantCulture) ?? ""));
                    }
                    json.Append(']');
                }
                rows++;
            }
            json.Append("],\"rowCount\":").Append(rows).Append(",\"elapsedMs\":").Append(sw.ElapsedMilliseconds).Append('}');
            return json.ToString();
        }
        catch (Exception ex)
        {
            var db = ex as DbProxyException;
            return "{\"error\":" + Json(ex.Message) + ",\"type\":" + Json(ex.GetType().FullName ?? "") +
                   ",\"kind\":" + Json(db?.Kind ?? "") + ",\"number\":" + (db?.Number ?? 0) +
                   ",\"providerException\":" + Json(db?.ProviderExceptionType ?? "") + ",\"elapsedMs\":" + sw.ElapsedMilliseconds + "}";
        }
    }

    private static string Json(string? s)
    {
        if (s is null) return "null";
        var sb = new StringBuilder("\"");
        foreach (var ch in s)
        {
            switch (ch)
            {
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                default:
                    if (ch < 0x20) sb.Append("\\u").Append(((int)ch).ToString("x4"));
                    else sb.Append(ch);
                    break;
            }
        }
        return sb.Append('"').ToString();
    }
}

internal static class ColumnExtensions
{
    public static DataColumn[] Cast(this DataColumnCollection columns)
    {
        var a = new DataColumn[columns.Count];
        columns.CopyTo(a, 0);
        return a;
    }
}
