// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Data.DbProxy.Protocol;
using System.Runtime.InteropServices.JavaScript;
using System.Runtime.Versioning;

namespace System.Data.DbProxy
{
    /// <summary>
    /// Closes the service sessions of a browser page when the page goes away (navigation, reload, tab or window closed),
    /// so that the service releases their database connections and rolls back their transactions at once instead of
    /// after its idle timeout. The page's 'pagehide' event sends each session's close request with fetch(keepalive),
    /// which the browser delivers after the page is gone (verified in Chromium 157, cross-origin with CORS preflight).
    /// Pages that enter the back/forward cache keep their sessions (the page may come back).
    /// </summary>
    internal static partial class BrowserPageLifecycle
    {
        private const string Script = @"globalThis.__dbproxyPageLifecycle = (function () {
  var sessions = new Map();
  var listening = false;
  function onPageHide(e) {
    if (e && e.persisted) return;
    sessions.forEach(function (s) {
      try {
        fetch(s.url, { method: 'POST', keepalive: true, mode: 'cors', credentials: 'omit', cache: 'no-store',
                       headers: { 'Content-Type': s.type, 'Accept': s.type }, body: s.body }).catch(function () { });
      } catch (x) { }
    });
    sessions.clear();
  }
  return {
    register: function (key, url, type, body) {
      if (!listening) { addEventListener('pagehide', onPageHide); listening = true; }
      sessions.set(key, { url: url, type: type, body: body.slice() });
    },
    unregister: function (key) { sessions.delete(key); }
  };
})();";

        private static bool s_installed;

        public static void Register(DbProxySession session)
        {
            if (!OperatingSystem.IsBrowser() || !DbProxyPlatform.CloseSessionsOnPageHide) return;
            try
            {
                Install();
                var w = session.Begin(64);
                w.EndStruct();
                Interop.Register(session.Key, new Uri(session.Transport.BaseUri, "v1/" + Ops.Close).ToString(), Ops.ContentType,
                    new ArraySegment<byte>(w.Buffer, 0, w.Length));
            }
            catch (Exception)
            {
                // Best effort: without it the service's idle timeout ends the session.
            }
        }

        public static void Unregister(DbProxySession session)
        {
            if (!OperatingSystem.IsBrowser() || !s_installed) return;
            try
            {
                Interop.Unregister(session.Key);
            }
            catch (Exception)
            {
            }
        }

        [SupportedOSPlatform("browser")]
        private static void Install()
        {
            if (s_installed) return;
            if (!JSHost.GlobalThis.HasProperty("__dbproxyPageLifecycle")) Interop.EvalScript(Script);
            s_installed = true;
        }

        [SupportedOSPlatform("browser")]
        private static partial class Interop
        {
            // Indirect (global) eval of a constant script; a host with a strict CSP can instead define
            // globalThis.__dbproxyPageLifecycle itself (the same object is in docs/CLIENT.md).
            [JSImport("globalThis.eval")]
            internal static partial void EvalScript(string code);

            [JSImport("globalThis.__dbproxyPageLifecycle.register")]
            internal static partial void Register(string key, string url, string contentType, [JSMarshalAs<JSType.MemoryView>] ArraySegment<byte> body);

            [JSImport("globalThis.__dbproxyPageLifecycle.unregister")]
            internal static partial void Unregister(string key);
        }
    }
}
