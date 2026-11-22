// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data;
using System.Data.DbProxy;
using System.Data.DbProxy.Protocol;
using System.Net;
using System.Net.Http.Headers;
using Xunit;

namespace DbProxy.Client.Tests;

public class ConnectionStringTests
{
    [Fact]
    public void ClientKeywordsAndSynonyms()
    {
        var b = new DbProxyConnectionStringBuilder("url=https://h/x;Target=main;uid=u;pwd=p;Timeout=7;Default Command Timeout=9;Application Name=app");
        Assert.Equal("https://h/x", b.Server);
        Assert.Equal("main", b.Target);
        Assert.Equal("u", b.UserID);
        Assert.Equal("p", b.Password);
        Assert.Equal(7, b.ConnectTimeout);
        Assert.Equal(9, b.CommandTimeout);
        Assert.Equal(new[] { new KeyValuePair<string, string>("application name", "app") },
            b.PassThroughOptions.Select(kv => new KeyValuePair<string, string>(kv.Key.ToLowerInvariant(), kv.Value)));
    }

    [Fact]
    public void Defaults()
    {
        var b = new DbProxyConnectionStringBuilder();
        Assert.Equal(15, b.ConnectTimeout);
        Assert.Equal(30, b.CommandTimeout);
        Assert.Equal(100, b.FetchSize);
        Assert.False(b.PersistSecurityInfo);
    }

    [Theory]
    [InlineData("http://example.com/dbproxy")]
    [InlineData("ftp://localhost/x")]
    [InlineData("not a url")]
    public void InsecureOrInvalidUrlsAreRefused(string url)
    {
        using var c = new DbProxyConnection($"Server={url};Target=t");
        Assert.Throws<ArgumentException>(() => c.Open());
    }

    [Fact]
    public void ParameterDbTypeIsSentOnlyWhenSet()
    {
        var p = new DbProxyParameter("@x", 5);
        Assert.False(p.IsDbTypeSet);
        Assert.Equal(DbType.Int32, p.DbType);
        p.DbType = DbType.Int64;
        Assert.True(p.IsDbTypeSet);
        p.ResetDbType();
        Assert.False(p.IsDbTypeSet);
    }

    [Fact]
    public void FactoryCreatesProviderObjects()
    {
        DbProxyFactory.Register();
        var f = System.Data.Common.DbProviderFactories.GetFactory(DbProxyFactory.InvariantName);
        Assert.IsType<DbProxyConnection>(f.CreateConnection());
        Assert.IsType<DbProxyCommand>(f.CreateCommand());
        Assert.IsType<DbProxyParameter>(f.CreateParameter());
        Assert.IsType<DbProxyDataAdapter>(f.CreateDataAdapter());
        Assert.IsType<DbProxyCommandBuilder>(f.CreateCommandBuilder());
        Assert.IsType<DbProxyConnectionStringBuilder>(f.CreateConnectionStringBuilder());
    }
}

/// <summary>Transport and the sync-host hook, against a stub HTTP handler (no server).</summary>
public class TransportTests
{
    private sealed class StubHandler : HttpMessageHandler
    {
        public int Calls;
        public Func<HttpRequestMessage, HttpResponseMessage> Respond = _ => new HttpResponseMessage(HttpStatusCode.NotFound);

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Interlocked.Increment(ref Calls);
            return Task.FromResult(Respond(request));
        }
    }

    private sealed class RecordingSyncHost : IDbProxySyncHost
    {
        public int Runs;
        public bool CanBlock => true;
        public void RunSynchronously(Func<Task> operation)
        {
            Runs++;
            operation().GetAwaiter().GetResult();
        }
    }

    private static readonly StubHandler s_stub = new();

    static TransportTests()
    {
        // The transport's HttpClient is process-wide; this test assembly owns it.
        DbProxyPlatform.HttpMessageHandlerFactory = () => s_stub;
    }

    private static HttpResponseMessage DbProxyResponse(Action<WireWriter> fields)
    {
        var w = new WireWriter();
        w.BeginStruct();
        fields(w);
        w.EndStruct();
        var content = new ByteArrayContent(w.ToArray());
        content.Headers.ContentType = new MediaTypeHeaderValue(Ops.ContentType);
        return new HttpResponseMessage(HttpStatusCode.OK) { Content = content };
    }

    [Fact]
    public async Task ErrorsBecomeDbProxyExceptions()
    {
        s_stub.Respond = _ => DbProxyResponse(w =>
        {
            w.Field(F.Error);
            w.BeginStruct();
            w.FieldString(F.ErrKind, ErrorKinds.Target);
            w.FieldString(F.ErrMessage, "Unknown DbProxy target 'x'.");
            w.EndStruct();
        });
        await using var c = new DbProxyConnection("Server=https://localhost/dbproxy;Target=x");
        var ex = await Assert.ThrowsAsync<DbProxyException>(() => c.OpenAsync());
        Assert.Equal("target", ex.Kind);
        Assert.Equal("Unknown DbProxy target 'x'.", ex.Message);
        Assert.Equal(ConnectionState.Closed, c.State);
    }

    [Fact]
    public void NonDbProxyResponsesAreReportedAsTransportErrors()
    {
        s_stub.Respond = _ => new HttpResponseMessage(HttpStatusCode.BadGateway) { Content = new StringContent("<html>proxy error</html>") };
        using var c = new DbProxyConnection("Server=https://localhost/dbproxy;Target=x");
        var ex = Assert.Throws<DbProxyException>(() => c.Open());
        Assert.Equal("transport", ex.Kind);
        Assert.Contains("502", ex.Message);
        Assert.True(ex.IsTransient);
    }

    [Fact]
    public void TheSyncHostHookTakesPrecedence()
    {
        var host = new RecordingSyncHost();
        DbProxyPlatform.SyncHost = host;
        try
        {
            Assert.Equal(DbProxySyncStrategy.Host, DbProxyPlatform.SyncStrategy);
            s_stub.Respond = _ => DbProxyResponse(w =>
            {
                w.FieldBinary(F.OpenRConnectionId, new byte[16]);
                w.FieldBinary(F.OpenRToken, new byte[32]);
                w.FieldString(F.OpenRServerVersion, "1.0");
                w.FieldString(F.OpenRProvider, "sqlite");
            });
            using var c = new DbProxyConnection("Server=https://localhost/dbproxy;Target=x");
            c.Open();
            Assert.Equal(1, host.Runs);
            Assert.Equal(ConnectionState.Open, c.State);
            Assert.Equal("1.0", c.ServerVersion);
        }
        finally
        {
            DbProxyPlatform.SyncHost = null;
        }
    }
}
