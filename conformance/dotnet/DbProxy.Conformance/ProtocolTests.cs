// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.DbProxy;
using System.Data.DbProxy.Protocol;
using System.Net;
using System.Net.Http.Headers;
using Xunit;

namespace DbProxy.Conformance;

/// <summary>
/// Protocol and security behaviour of the server under test (not compared with a native driver):
/// sessions and tokens, targets and option allow-lists, HTTP status codes, CORS, idle timeout.
/// </summary>
public sealed class ProtocolTests
{
    private static readonly HttpClient s_http = new();

    private static async Task<Db> AnyDatabaseAsync()
    {
        await ConformanceEnvironment.EnsureInitializedAsync();
        var db = ConformanceEnvironment.Databases.Values.FirstOrDefault(d => d.UnavailableReason is null);
        if (db is null) Assert.Skip("no database available");
        return db;
    }

    private static string Url(string op) => ConformanceEnvironment.ServerUrl.TrimEnd('/') + "/v1/" + op;

    private static async Task<(HttpStatusCode Status, WireStruct? Body)> PostAsync(string op, WireWriter body, string contentType = Ops.ContentType)
    {
        var content = new ByteArrayContent(body.ToArray());
        content.Headers.ContentType = new MediaTypeHeaderValue(contentType);
        using var response = await s_http.PostAsync(Url(op), content);
        var bytes = await response.Content.ReadAsByteArrayAsync();
        WireStruct? s = null;
        if (response.Content.Headers.ContentType?.MediaType == Ops.ContentType && bytes.Length > 0) s = new WireReader(bytes).ReadStruct();
        return (response.StatusCode, s);
    }

    private static WireWriter OpenRequest(Db db)
    {
        var w = new WireWriter();
        w.BeginStruct();
        w.FieldString(F.OpenTarget, db.Name);
        w.FieldString(F.OpenUser, db.User);
        w.FieldString(F.OpenPassword, db.Password);
        w.EndStruct();
        return w;
    }

    private static WireWriter SessionRequest(byte[] id, byte[] token)
    {
        var w = new WireWriter();
        w.BeginStruct();
        w.FieldBinary(F.ConnectionId, id);
        w.FieldBinary(F.Token, token);
        w.EndStruct();
        return w;
    }

    [Fact]
    public async Task Discovery()
    {
        await AnyDatabaseAsync();
        var json = await s_http.GetStringAsync(ConformanceEnvironment.ServerUrl.TrimEnd('/') + "/");
        Assert.Contains("\"protocol\":\"dbproxy\"", json.Replace(" ", ""));
        Assert.Contains("\"versions\":[1]", json.Replace(" ", ""));
    }

    [Fact]
    public async Task SessionsRequireTheirToken()
    {
        var db = await AnyDatabaseAsync();
        var (status, open) = await PostAsync(Ops.Open, OpenRequest(db));
        Assert.Equal(HttpStatusCode.OK, status);
        Assert.Null(open!.GetStruct(F.Error));
        var id = open.GetBinary(F.OpenRConnectionId)!;
        var token = open.GetBinary(F.OpenRToken)!;
        Assert.Equal(16, id.Length);
        Assert.Equal(32, token.Length);

        var (okStatus, ok) = await PostAsync(Ops.Ping, SessionRequest(id, token));
        Assert.Equal(HttpStatusCode.OK, okStatus);
        Assert.Null(ok!.GetStruct(F.Error));

        var wrongToken = (byte[])token.Clone();
        wrongToken[0] ^= 0xFF;
        var (_, bad) = await PostAsync(Ops.Ping, SessionRequest(id, wrongToken));
        Assert.Equal(ErrorKinds.Session, bad!.GetStruct(F.Error)!.GetString(F.ErrKind));

        var unknownId = (byte[])id.Clone();
        unknownId[0] ^= 0xFF;
        var (_, unknown) = await PostAsync(Ops.Ping, SessionRequest(unknownId, token));
        Assert.Equal(ErrorKinds.Session, unknown!.GetStruct(F.Error)!.GetString(F.ErrKind));
        // Wrong token and unknown id are indistinguishable (no oracle for valid ids).
        Assert.Equal(bad.GetStruct(F.Error)!.GetString(F.ErrMessage), unknown.GetStruct(F.Error)!.GetString(F.ErrMessage));

        var (_, closed) = await PostAsync(Ops.Close, SessionRequest(id, token));
        Assert.Null(closed!.GetStruct(F.Error));
        var (_, after) = await PostAsync(Ops.Ping, SessionRequest(id, token));
        Assert.Equal(ErrorKinds.Session, after!.GetStruct(F.Error)!.GetString(F.ErrKind));
    }

    [Fact]
    public async Task UnknownTargetIsRefused()
    {
        var db = await AnyDatabaseAsync();
        var b = new DbProxyConnectionStringBuilder { Server = ConformanceEnvironment.ServerUrl, Target = "no_such_target", UserID = db.User, Password = db.Password };
        using var c = new DbProxyConnection(b.ConnectionString);
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => c.OpenAsync());
        Assert.Equal("target", ex.Kind);
        Assert.Equal(ConnectionState.Closed, c.State);
    }

    [Theory]
    [InlineData("Host=evil.example")]
    [InlineData("Data Source=/etc/passwd")]
    [InlineData("Network Address=evil.example")]
    [InlineData("Port=1")]
    [InlineData("Integrated Security=true")]
    public async Task OptionsOutsideTheAllowListAreRefused(string option)
    {
        var db = await AnyDatabaseAsync();
        using var c = db.CreateProxy(option);
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => c.OpenAsync());
        Assert.Equal("target", ex.Kind);
    }

    [Fact]
    public async Task HttpStatusCodes()
    {
        await AnyDatabaseAsync();
        var (s415, _) = await PostAsync(Ops.Ping, SessionRequest(new byte[16], new byte[32]), "application/json");
        Assert.Equal(HttpStatusCode.UnsupportedMediaType, s415);

        var garbage = new WireWriter();
        garbage.WriteRawByte(0x7F);
        var (s400, body400) = await PostAsync(Ops.Ping, garbage);
        Assert.Equal(HttpStatusCode.BadRequest, s400);
        Assert.Equal(ErrorKinds.Protocol, body400!.GetStruct(F.Error)!.GetString(F.ErrKind));

        var (s404, _) = await PostAsync("no-such-op", SessionRequest(new byte[16], new byte[32]));
        Assert.Equal(HttpStatusCode.NotFound, s404);

        var big = new WireWriter(17 * 1024 * 1024 + 64);
        big.BeginStruct();
        big.FieldBinary(99, new byte[17 * 1024 * 1024]);
        big.EndStruct();
        var (s413, _) = await PostAsync(Ops.Ping, big);
        Assert.Equal(HttpStatusCode.RequestEntityTooLarge, s413);
    }

    [Fact]
    public async Task Cors()
    {
        await AnyDatabaseAsync();
        using var allowed = new HttpRequestMessage(HttpMethod.Options, Url(Ops.Open));
        allowed.Headers.Add("Origin", "https://app.example");
        allowed.Headers.Add("Access-Control-Request-Method", "POST");
        allowed.Headers.Add("Access-Control-Request-Headers", "content-type");
        using var r1 = await s_http.SendAsync(allowed);
        Assert.True(r1.IsSuccessStatusCode);
        Assert.Equal("https://app.example", r1.Headers.GetValues("Access-Control-Allow-Origin").Single());
        Assert.Contains("POST", string.Join(",", r1.Headers.GetValues("Access-Control-Allow-Methods")));

        using var denied = new HttpRequestMessage(HttpMethod.Options, Url(Ops.Open));
        denied.Headers.Add("Origin", "https://evil.example");
        denied.Headers.Add("Access-Control-Request-Method", "POST");
        using var r2 = await s_http.SendAsync(denied);
        Assert.False(r2.Headers.Contains("Access-Control-Allow-Origin"));
    }

    [Fact]
    public async Task ResponsesAreNotCacheable()
    {
        var db = await AnyDatabaseAsync();
        var content = new ByteArrayContent(OpenRequest(db).ToArray());
        content.Headers.ContentType = new MediaTypeHeaderValue(Ops.ContentType);
        using var response = await s_http.PostAsync(Url(Ops.Open), content);
        Assert.Contains("no-store", response.Headers.CacheControl?.ToString() ?? "");
        var s = new WireReader(await response.Content.ReadAsByteArrayAsync()).ReadStruct();
        await PostAsync(Ops.Close, SessionRequest(s.GetBinary(F.OpenRConnectionId)!, s.GetBinary(F.OpenRToken)!));
    }

    [Fact]
    public void ClientRefusesPlainHttpToRemoteHosts()
    {
        using var c = new DbProxyConnection("Server=http://db.example.com/dbproxy;Target=x");
        Assert.Throws<ArgumentException>(() => c.Open());
    }

    [Fact]
    public async Task ErrorsDoNotLeakServerDetails()
    {
        var db = await AnyDatabaseAsync();
        using var c = db.CreateProxy();
        await c.OpenAsync();
        Assert.NotEqual(db.ServerConnectionString, c.DataSource);
        Assert.Equal(db.Name, c.DataSource);
        Assert.DoesNotContain("Password", c.ConnectionString, StringComparison.OrdinalIgnoreCase);
    }

    public static TheoryData<string> AllDatabases => ConformanceTest.AllDatabases;

    [Theory]
    [MemberData(nameof(AllDatabases))]
    public async Task IdleTimeoutRollsBack(string name)
    {
        await ConformanceEnvironment.EnsureInitializedAsync();
        var db = ConformanceEnvironment.Databases[name];
        if (db.UnavailableReason is not null) Assert.Skip(db.UnavailableReason);

        await using (var setup = db.CreateNative())
        {
            await setup.OpenAsync();
            using var c = setup.CreateCommand();
            c.CommandText = db.IsSqlServer ? "IF OBJECT_ID('conf_idle') IS NOT NULL DROP TABLE conf_idle" : "DROP TABLE IF EXISTS conf_idle";
            await c.ExecuteNonQueryAsync();
            c.CommandText = "CREATE TABLE conf_idle (id int)";
            await c.ExecuteNonQueryAsync();
        }

        var conn = (DbProxyConnection)db.CreateProxy();
        await conn.OpenAsync();
        Assert.Equal(ConformanceEnvironment.IdleTimeoutSeconds, conn.IdleTimeout);
        var tx = await conn.BeginTransactionAsync();
        using (var insert = conn.CreateCommand())
        {
            insert.Transaction = (DbProxyTransaction)tx;
            insert.CommandText = "INSERT INTO conf_idle VALUES (1)";
            await insert.ExecuteNonQueryAsync();
        }

        await Task.Delay(TimeSpan.FromSeconds(ConformanceEnvironment.IdleTimeoutSeconds * 2 + 2));

        using (var probe = conn.CreateCommand())
        {
            probe.CommandText = "SELECT 1";
            var ex = await Assert.ThrowsAsync<DbProxyException>(() => probe.ExecuteScalarAsync());
            Assert.True(ex.IsSessionLost);
        }
        Assert.Equal(ConnectionState.Broken, conn.State);
        await conn.CloseAsync();
        Assert.Equal(ConnectionState.Closed, conn.State);

        await using var check = db.CreateNative();
        await check.OpenAsync();
        using var count = check.CreateCommand();
        count.CommandText = "SELECT count(*) FROM conf_idle";
        Assert.Equal(0L, Convert.ToInt64(await count.ExecuteScalarAsync()));
    }
}
