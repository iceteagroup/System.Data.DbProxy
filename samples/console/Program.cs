// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// DbProxy console sample.
//   dotnet run -- "Server=https://host/dbproxy;Target=main;User ID=app;Password=..."
// The statements below are SQLite syntax (the sample target of the standalone server); adapt them to your database.
using System;
using System.Data;
using System.Data.Common;
using System.Data.DbProxy;
using System.Threading.Tasks;

var connectionString = args.Length > 0 ? args[0] : Environment.GetEnvironmentVariable("DBPROXY_CONNECTION")
    ?? throw new ArgumentException("Pass the DbProxy connection string as the first argument or in DBPROXY_CONNECTION.");

// 1. Provider-agnostic code: register once, then use the invariant name like any ADO.NET provider.
DbProxyFactory.Register();
var factory = DbProviderFactories.GetFactory(DbProxyFactory.InvariantName);
using (var connection = factory.CreateConnection()!)
{
    connection.ConnectionString = connectionString;
    connection.Open();
    Console.WriteLine($"Connected: {connection.DataSource}, server version {connection.ServerVersion}");

    using var command = connection.CreateCommand();
    command.CommandText = "CREATE TABLE IF NOT EXISTS sample_orders (id INTEGER PRIMARY KEY, customer TEXT NOT NULL, total NUMERIC(10,2), placed DATETIME)";
    command.ExecuteNonQuery();
    command.CommandText = "DELETE FROM sample_orders";
    command.ExecuteNonQuery();

    // 2. Parameters and a transaction.
    using (var tx = connection.BeginTransaction())
    {
        command.Transaction = tx;
        command.CommandText = "INSERT INTO sample_orders (id, customer, total, placed) VALUES (@id, @customer, @total, @placed)";
        var id = command.CreateParameter(); id.ParameterName = "@id"; command.Parameters.Add(id);
        var customer = command.CreateParameter(); customer.ParameterName = "@customer"; command.Parameters.Add(customer);
        var total = command.CreateParameter(); total.ParameterName = "@total"; command.Parameters.Add(total);
        var placed = command.CreateParameter(); placed.ParameterName = "@placed"; command.Parameters.Add(placed);
        for (var i = 1; i <= 5; i++)
        {
            id.Value = i;
            customer.Value = $"Customer {i}";
            total.Value = 10.5m * i;
            placed.Value = new DateTime(2026, 1, i, 9, 30, 0);
            command.ExecuteNonQuery();
        }
        tx.Commit();
        command.Transaction = null;
        command.Parameters.Clear();
    }

    // 3. A data reader (rows arrive in blocks; Read() is local until a block is used up).
    command.CommandText = "SELECT id, customer, total, placed FROM sample_orders ORDER BY id";
    using (var reader = command.ExecuteReader())
    {
        while (reader.Read())
            Console.WriteLine($"  {reader.GetInt64(0)}  {reader.GetString(1),-12} {reader.GetValue(2),8}  {reader.GetValue(3)}");
    }

    // 4. DataAdapter / DataSet, as in existing WinForms code.
    var adapter = factory.CreateDataAdapter()!;
    adapter.SelectCommand = command;
    var table = new DataTable();
    adapter.Fill(table);
    Console.WriteLine($"Filled a DataTable with {table.Rows.Count} rows and {table.Columns.Count} columns.");
}

// 5. The asynchronous API (required in the browser, recommended everywhere).
await using (var connection = new DbProxyConnection(connectionString))
{
    await connection.OpenAsync();
    await using var command = connection.CreateCommand();
    command.CommandText = "SELECT count(*), sum(total) FROM sample_orders";
    await using var reader = await command.ExecuteReaderAsync();
    await reader.ReadAsync();
    Console.WriteLine($"Async: {reader.GetInt64(0)} orders, total {reader.GetValue(1)}");
}

// 6. Errors are the database's own.
try
{
    using var connection = new DbProxyConnection(connectionString);
    connection.Open();
    using var command = connection.CreateCommand();
    command.CommandText = "SELECT * FROM no_such_table";
    command.ExecuteReader();
}
catch (DbProxyException ex)
{
    Console.WriteLine($"Database error {ex.Number} ({ex.ProviderExceptionType}): {ex.Message}");
}
