// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Runtime.InteropServices.JavaScript;
using System.Runtime.Versioning;

namespace System.Data.DbProxy
{
    /// <summary>
    /// Synchronous XMLHttpRequest transport for browsers where the host cannot block.
    /// Limits (checked in Chromium, see docs/CLIENT.md):
    ///  * the page is frozen while the request runs (no rendering, no input);
    ///  * on the main thread a synchronous XHR may not set responseType nor timeout, so binary responses
    ///    are read through the 'x-user-defined' charset (one char per byte) and no client timeout applies
    ///    (the server-side command timeout still does);
    ///  * CORS applies exactly as for fetch.
    /// </summary>
    internal static partial class BrowserSyncXhr
    {
        private const string Script = @"globalThis.__dbproxySyncXhr = function (url, contentType, body) {
  var xhr = new XMLHttpRequest();
  try {
    xhr.open('POST', url, false);
    xhr.setRequestHeader('Content-Type', contentType);
    xhr.setRequestHeader('Accept', contentType);
    xhr.overrideMimeType('text/plain; charset=x-user-defined');
    xhr.send(body.slice());
  } catch (e) {
    return '0\n\n' + ((e && e.message) || String(e));
  }
  return String(xhr.status) + '\n' + (xhr.getResponseHeader('Content-Type') || '') + '\n' + xhr.responseText;
};";

        private static bool s_installed;

        public static bool IsAvailable => OperatingSystem.IsBrowser();

        [SupportedOSPlatform("browser")]
        public static (int Status, string? ContentType, byte[] Body, string? NetworkError) Send(string url, string contentType, byte[] body, int length)
        {
            if (!s_installed)
            {
                Interop.Install(Script);
                s_installed = true;
            }
            var raw = Interop.Send(url, contentType, new ArraySegment<byte>(body, 0, length));
            var nl1 = raw.IndexOf('\n');
            var nl2 = raw.IndexOf('\n', nl1 + 1);
            var status = int.Parse(raw.AsSpan(0, nl1), provider: Globalization.CultureInfo.InvariantCulture);
            var type = raw.Substring(nl1 + 1, nl2 - nl1 - 1);
            if (status == 0)
            {
                return (0, null, Array.Empty<byte>(), raw.Substring(nl2 + 1));
            }
            var bytes = new byte[raw.Length - nl2 - 1];
            for (var i = 0; i < bytes.Length; i++) bytes[i] = (byte)raw[nl2 + 1 + i];
            return (status, type, bytes, null);
        }

        [SupportedOSPlatform("browser")]
        private static partial class Interop
        {
            // Indirect (global) eval of a constant script; a host with a strict CSP can instead define
            // globalThis.__dbproxySyncXhr itself (the same function is in docs/CLIENT.md).
            [JSImport("globalThis.eval")]
            internal static partial void EvalScript(string code);

            [JSImport("globalThis.__dbproxySyncXhr")]
            internal static partial string Send(string url, string contentType, [JSMarshalAs<JSType.MemoryView>] ArraySegment<byte> body);

            internal static void Install(string script)
            {
                if (!JSHost.GlobalThis.HasProperty("__dbproxySyncXhr")) EvalScript(script);
            }
        }
    }
}
