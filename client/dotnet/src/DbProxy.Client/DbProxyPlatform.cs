// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Net.Http;
using System.Threading.Tasks;

namespace System.Data.DbProxy
{
    /// <summary>
    /// A host that can block the calling thread until asynchronous work completes. Browser hosts that
    /// can suspend WebAssembly execution (for example through JavaScript Promise Integration, JSPI)
    /// supply one so that the synchronous ADO.NET methods (Open, ExecuteReader, Fill…) work there.
    /// </summary>
    public interface IDbProxySyncHost
    {
        /// <summary>True when <see cref="RunSynchronously"/> can currently block (for example: JSPI is available).</summary>
        bool CanBlock { get; }

        /// <summary>
        /// Starts <paramref name="operation"/> and does not return until the task it returns has completed,
        /// while letting the host's event loop run (so that the HTTP request can complete). Exceptions of
        /// the task must propagate (they are observed by DbProxy through the task itself).
        /// </summary>
        void RunSynchronously(Func<Task> operation);
    }

    /// <summary>How synchronous DbProxy calls are carried out on the current platform.</summary>
    public enum DbProxySyncStrategy
    {
        /// <summary>Synchronous calls are not possible; they throw PlatformNotSupportedException naming the async method.</summary>
        None,

        /// <summary>A true synchronous HTTP call (HttpClient.Send) — desktop, server and mobile .NET.</summary>
        BlockingHttp,

        /// <summary>The host-supplied <see cref="IDbProxySyncHost"/> blocks (for example JSPI in the browser).</summary>
        Host,

        /// <summary>A synchronous XMLHttpRequest in the browser. Freezes the page for the duration of each call.</summary>
        SynchronousXhr,
    }

    /// <summary>Process-wide hooks and settings of the DbProxy client.</summary>
    public static class DbProxyPlatform
    {
        private static volatile IDbProxySyncHost? s_syncHost;

        /// <summary>
        /// The host hook used for synchronous calls when it reports <see cref="IDbProxySyncHost.CanBlock"/>.
        /// Takes precedence over every other strategy.
        /// </summary>
        public static IDbProxySyncHost? SyncHost
        {
            get => s_syncHost;
            set => s_syncHost = value;
        }

        /// <summary>
        /// In the browser, allow the synchronous XMLHttpRequest fallback when no blocking host is available.
        /// Default true. The page is frozen while each call runs and the browser cannot apply a timeout.
        /// </summary>
        public static bool AllowSynchronousXhr { get; set; } = true;

        /// <summary>
        /// In the browser, close the service sessions of open connections when the page goes away (navigation, reload,
        /// tab closed): the 'pagehide' event sends their close requests with fetch(keepalive), so the service releases
        /// the database connections and rolls back open transactions at once instead of after its idle timeout.
        /// Default true. Pages entering the back/forward cache keep their sessions.
        /// </summary>
        public static bool CloseSessionsOnPageHide { get; set; } = true;

        /// <summary>
        /// Optional factory for the HttpMessageHandler used by all DbProxy connections (custom certificate
        /// validation, proxies, testing). Must be set before the first connection is opened.
        /// </summary>
        public static Func<HttpMessageHandler>? HttpMessageHandlerFactory { get; set; }

        /// <summary>The strategy synchronous calls would use right now.</summary>
        public static DbProxySyncStrategy SyncStrategy
        {
            get
            {
                if (s_syncHost is { CanBlock: true }) return DbProxySyncStrategy.Host;
                if (OperatingSystem.IsBrowser())
                {
                    return AllowSynchronousXhr && BrowserSyncXhr.IsAvailable ? DbProxySyncStrategy.SynchronousXhr : DbProxySyncStrategy.None;
                }
                return DbProxySyncStrategy.BlockingHttp;
            }
        }
    }
}
