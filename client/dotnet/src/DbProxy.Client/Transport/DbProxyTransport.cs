// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.DbProxy.Protocol;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Threading;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>
    /// Sends one protocol operation and returns the raw response body. One shared HttpClient serves all
    /// connections so that TCP/TLS connections are reused between DbProxy sessions.
    /// </summary>
    internal sealed class DbProxyTransport
    {
        private static readonly MediaTypeHeaderValue s_mediaType = new(Ops.ContentType);
        private static readonly MediaTypeWithQualityHeaderValue s_accept = new(Ops.ContentType);
        private static readonly object s_lock = new();
        private static HttpClient? s_client;
        private static volatile bool s_sendUnsupported;

        private readonly Uri _baseUri;

        public DbProxyTransport(Uri serviceUri)
        {
            var s = serviceUri.ToString();
            _baseUri = s.EndsWith("/", StringComparison.Ordinal) ? serviceUri : new Uri(s + "/");
        }

        public Uri BaseUri => _baseUri;

        /// <summary>Counts HTTP requests made by this process (diagnostics and performance tests).</summary>
        public static long RequestCount;

        internal static HttpClient SharedClient
        {
            get
            {
                var c = s_client;
                if (c is not null) return c;
                lock (s_lock)
                {
                    if (s_client is null)
                    {
                        var handler = DbProxyPlatform.HttpMessageHandlerFactory?.Invoke() ?? new HttpClientHandler();
                        s_client = new HttpClient(handler, disposeHandler: true) { Timeout = Timeout.InfiniteTimeSpan };
                    }
                    return s_client;
                }
            }
        }

        /// <summary>Validates a service URL: https, or http only for loopback hosts.</summary>
        public static Uri ValidateServiceUri(string? server)
        {
            if (string.IsNullOrWhiteSpace(server))
                throw new InvalidOperationException("The connection string does not specify the DbProxy service URL (Server=https://...).");
            if (!Uri.TryCreate(server, UriKind.Absolute, out var uri) || (uri.Scheme != Uri.UriSchemeHttps && uri.Scheme != Uri.UriSchemeHttp))
                throw new ArgumentException($"'{server}' is not a valid DbProxy service URL; expected https://host/path.");
            if (uri.Scheme == Uri.UriSchemeHttp && !IsLoopback(uri))
                throw new ArgumentException("DbProxy requires https:// for the service URL. Plain http:// is accepted only for localhost.");
            return uri;
        }

        private static bool IsLoopback(Uri uri)
        {
            if (uri.IsLoopback) return true;
            return string.Equals(uri.Host, "localhost", StringComparison.OrdinalIgnoreCase)
                || (IPAddress.TryParse(uri.Host.Trim('[', ']'), out var ip) && IPAddress.IsLoopback(ip));
        }

        private Uri OpUri(string op) => new(_baseUri, "v1/" + op);

        private HttpRequestMessage CreateRequest(string op, WireWriter body)
        {
            var content = new ByteArrayContent(body.Buffer, 0, body.Length);
            content.Headers.ContentType = s_mediaType;
            var request = new HttpRequestMessage(HttpMethod.Post, OpUri(op)) { Content = content };
            request.Headers.Accept.Add(s_accept);
            return request;
        }

        public Task<byte[]> SendAsync(string op, WireWriter body, TimeSpan timeout, CancellationToken abort)
        {
            Interlocked.Increment(ref RequestCount);
            return SendAsyncCore(op, body, timeout, abort);
        }

        private async Task<byte[]> SendAsyncCore(string op, WireWriter body, TimeSpan timeout, CancellationToken abort)
        {
            using var request = CreateRequest(op, body);
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(abort);
            if (timeout != Timeout.InfiniteTimeSpan) cts.CancelAfter(timeout);
            try
            {
                using var response = await SharedClient.SendAsync(request, HttpCompletionOption.ResponseContentRead, cts.Token).ConfigureAwait(false);
                var bytes = await response.Content.ReadAsByteArrayAsync(cts.Token).ConfigureAwait(false);
                return Check(response, bytes);
            }
            catch (OperationCanceledException ex) when (!abort.IsCancellationRequested)
            {
                throw TimeoutError(op, timeout, ex);
            }
            catch (HttpRequestException ex)
            {
                throw Unreachable(ex);
            }
            catch (IOException ex)
            {
                throw Unreachable(ex);
            }
        }

        private DbProxyException Unreachable(Exception ex)
            => new($"The DbProxy service at {_baseUri} could not be reached: {ex.Message}", "transport", ex, isTransient: true, retryable: true);

        /// <summary>Synchronous send using the platform's sync strategy (DbProxyPlatform.SyncStrategy).</summary>
        public byte[] Send(string op, WireWriter body, TimeSpan timeout, string asyncAlternative)
        {
            Interlocked.Increment(ref RequestCount);
            var host = DbProxyPlatform.SyncHost;
            if (host is { CanBlock: true })
            {
                Task<byte[]>? task = null;
                host.RunSynchronously(() => task = SendAsyncCore(op, body, timeout, CancellationToken.None));
                if (task is null || !task.IsCompleted)
                    throw new InvalidOperationException("The DbProxy sync host returned before the operation completed.");
                return task.GetAwaiter().GetResult();
            }

            if (OperatingSystem.IsBrowser())
            {
                if (DbProxyPlatform.AllowSynchronousXhr && BrowserSyncXhr.IsAvailable)
                {
                    var (status, contentType, bytes, networkError) = BrowserSyncXhr.Send(OpUri(op).ToString(), Ops.ContentType, body.Buffer, body.Length);
                    if (status == 0)
                        throw new DbProxyException($"The DbProxy service at {_baseUri} could not be reached: {networkError}", "transport", null, isTransient: true, retryable: true);
                    return Check((HttpStatusCode)status, contentType, bytes);
                }
                throw new PlatformNotSupportedException(
                    $"Synchronous database calls are not possible in this browser host. Use {asyncAlternative} instead, " +
                    "or install a blocking host with DbProxyPlatform.SyncHost.");
            }

            if (!s_sendUnsupported)
            {
                try
                {
                    return SendBlocking(op, body, timeout);
                }
                catch (NotSupportedException) when (!s_sendUnsupported)
                {
                    // Some platform handlers (Android/iOS native handlers) have no synchronous Send.
                    s_sendUnsupported = true;
                }
            }
            // Thread-pool based wait: safe off the browser because continuations do not need the caller's thread.
            return Task.Run(() => SendAsyncCore(op, body, timeout, CancellationToken.None)).GetAwaiter().GetResult();
        }

        [System.Runtime.Versioning.UnsupportedOSPlatform("browser")]
        private byte[] SendBlocking(string op, WireWriter body, TimeSpan timeout)
        {
            using var request = CreateRequest(op, body);
            using var cts = new CancellationTokenSource();
            if (timeout != Timeout.InfiniteTimeSpan) cts.CancelAfter(timeout);
            try
            {
                using var response = SharedClient.Send(request, HttpCompletionOption.ResponseContentRead, cts.Token);
                using var stream = response.Content.ReadAsStream(cts.Token);
                byte[] bytes;
                if (stream is MemoryStream ms && ms.TryGetBuffer(out var seg) && seg.Offset == 0 && seg.Count == seg.Array!.Length)
                {
                    bytes = seg.Array;
                }
                else
                {
                    using var copy = new MemoryStream();
                    stream.CopyTo(copy);
                    bytes = copy.ToArray();
                }
                return Check(response, bytes);
            }
            catch (OperationCanceledException ex)
            {
                throw TimeoutError(op, timeout, ex);
            }
            catch (HttpRequestException ex)
            {
                throw Unreachable(ex);
            }
            catch (IOException ex)
            {
                throw Unreachable(ex);
            }
        }

        private DbProxyException TimeoutError(string op, TimeSpan timeout, Exception inner)
            => new($"The DbProxy service did not answer the '{op}' request within {timeout.TotalSeconds:0} seconds.", "transport",
                new TimeoutException(inner.Message, inner), isTransient: true);

        private byte[] Check(HttpResponseMessage response, byte[] bytes)
            => Check(response.StatusCode, response.Content.Headers.ContentType?.MediaType, bytes);

        private byte[] Check(HttpStatusCode status, string? contentType, byte[] bytes)
        {
            if (contentType is not null && contentType.StartsWith(Ops.ContentType, StringComparison.OrdinalIgnoreCase) && bytes.Length > 0)
                return bytes;
            // 502/503/504 come from proxies and gateways: the request may not have reached the service.
            var gateway = status is HttpStatusCode.BadGateway or HttpStatusCode.ServiceUnavailable or HttpStatusCode.GatewayTimeout;
            throw new DbProxyException(
                $"The DbProxy service at {_baseUri} answered HTTP {(int)status} ({status}) without a DbProxy response. " +
                "Check the service URL, TLS and CORS configuration.", "transport", null, isTransient: (int)status >= 500, retryable: gateway);
        }
    }
}
