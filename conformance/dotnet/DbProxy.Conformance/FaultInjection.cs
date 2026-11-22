// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Net;

namespace DbProxy.Conformance;

/// <summary>What happens to a request matched by a fault plan.</summary>
public enum Fault
{
    /// <summary>The request never reaches the service (connection refused / reset before sending).</summary>
    DropRequest,
    /// <summary>The service processes the request; its response is lost on the way back.</summary>
    DropResponse,
    /// <summary>The client gives up waiting after a delay while the service is still processing the request.</summary>
    AbandonAfterDelay,
    /// <summary>A proxy in front of the service answers 502 Bad Gateway without forwarding the request.</summary>
    BadGateway,
}

/// <summary>
/// A network fault for the requests of the current async flow (AsyncLocal), so concurrent tests are unaffected.
/// Installed as the client's HttpMessageHandler by <see cref="ConformanceEnvironment"/>.
/// </summary>
public sealed class FaultPlan : IDisposable
{
    private static readonly AsyncLocal<FaultPlan?> s_current = new();
    private readonly FaultPlan? _previous;
    private int _remaining;

    private FaultPlan(string op, Fault fault, int count, TimeSpan delay)
    {
        Op = op;
        Kind = fault;
        _remaining = count;
        Delay = delay;
        _previous = s_current.Value;
        s_current.Value = this;
    }

    public string Op { get; }
    public Fault Kind { get; }
    public TimeSpan Delay { get; }

    /// <summary>Requests of <see cref="Op"/> seen (including resends).</summary>
    public int Seen;

    /// <summary>Faults applied so far.</summary>
    public int Applied;

    public static FaultPlan Inject(string op, Fault fault, int count = 1, int delayMs = 200)
        => new(op, fault, count, TimeSpan.FromMilliseconds(delayMs));

    internal static FaultPlan? Current => s_current.Value;

    internal bool Take(string op)
    {
        if (op != Op) return false;
        Interlocked.Increment(ref Seen);
        if (Interlocked.Decrement(ref _remaining) < 0) return false;
        Interlocked.Increment(ref Applied);
        return true;
    }

    public void Dispose() => s_current.Value = _previous;
}

public sealed class FaultInjectingHandler : DelegatingHandler
{
    public FaultInjectingHandler() : base(new HttpClientHandler()) { }

    private static string Op(HttpRequestMessage request)
    {
        var path = request.RequestUri?.AbsolutePath ?? string.Empty;
        var i = path.LastIndexOf("/v1/", StringComparison.Ordinal);
        return i < 0 ? string.Empty : path[(i + 4)..];
    }

    private static HttpRequestException Lost(string what) => new($"Injected fault: {what}.", new IOException("connection reset (injected)"));

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var plan = FaultPlan.Current;
        if (plan is null || !plan.Take(Op(request))) return await base.SendAsync(request, cancellationToken);
        switch (plan.Kind)
        {
            case Fault.DropRequest:
                throw Lost("request dropped");
            case Fault.BadGateway:
                return new HttpResponseMessage(HttpStatusCode.BadGateway) { Content = new StringContent("bad gateway (injected)"), RequestMessage = request };
            case Fault.DropResponse:
            {
                using var response = await base.SendAsync(request, cancellationToken);
                await response.Content.ReadAsByteArrayAsync(cancellationToken);
                throw Lost("response dropped");
            }
            default:
            {
                // The request keeps running on the service; the client stops waiting for it.
                var running = base.SendAsync(request, CancellationToken.None);
                _ = running.ContinueWith(t => { if (t.IsCompletedSuccessfully) t.Result.Dispose(); }, TaskScheduler.Default);
                await Task.WhenAny(running, Task.Delay(plan.Delay, cancellationToken));
                throw Lost("client stopped waiting");
            }
        }
    }

    protected override HttpResponseMessage Send(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var plan = FaultPlan.Current;
        if (plan is null || !plan.Take(Op(request))) return base.Send(request, cancellationToken);
        switch (plan.Kind)
        {
            case Fault.DropRequest:
                throw Lost("request dropped");
            case Fault.BadGateway:
                return new HttpResponseMessage(HttpStatusCode.BadGateway) { Content = new StringContent("bad gateway (injected)"), RequestMessage = request };
            case Fault.DropResponse:
            {
                using var response = base.Send(request, cancellationToken);
                using var stream = response.Content.ReadAsStream(cancellationToken);
                stream.CopyTo(Stream.Null);
                throw Lost("response dropped");
            }
            default:
            {
                var running = base.SendAsync(request, CancellationToken.None);
                _ = running.ContinueWith(t => { if (t.IsCompletedSuccessfully) t.Result.Dispose(); }, TaskScheduler.Default);
                Task.WhenAny(running, Task.Delay(plan.Delay, cancellationToken)).Wait(cancellationToken);
                throw Lost("client stopped waiting");
            }
        }
    }
}
