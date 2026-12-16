// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Collections.Generic;
using System.Data.Common;

namespace DbProxy.Server
{
    /// <summary>Configuration of the DbProxy service (configuration section "DbProxy").</summary>
    public sealed class DbProxyServerOptions
    {
        /// <summary>The databases the service tunnels to, by target name. Clients can reach nothing else.</summary>
        public Dictionary<string, DbProxyTarget> Targets { get; set; } = new(StringComparer.OrdinalIgnoreCase);

        /// <summary>
        /// ADO.NET provider factories by provider family ("sqlite", "postgresql", "sqlserver", "mysql", "oracle").
        /// The host registers the drivers it ships; the library references none.
        /// </summary>
        public Dictionary<string, DbProviderFactory> ProviderFactories { get; } = new(StringComparer.OrdinalIgnoreCase);

        /// <summary>Seconds after which an unused session is closed (its transaction rolled back). Default 300.</summary>
        public int IdleTimeoutSeconds { get; set; } = 300;

        /// <summary>
        /// Accept plain HTTP from loopback clients (development only). Every other plain-HTTP request is
        /// refused with 403. Behind a TLS-terminating proxy use ForwardedHeaders so that Request.IsHttps is true.
        /// </summary>
        public bool AllowInsecureLoopback { get; set; }

        /// <summary>Origins allowed to call the service from a browser (CORS). Empty = same origin only.</summary>
        public List<string> AllowedOrigins { get; set; } = new();

        /// <summary>Bind sessions to the client IP address that opened them (off by default: mobile clients change address).</summary>
        public bool BindSessionsToClientAddress { get; set; }

        /// <summary>Limits (PROTOCOL.md 14).</summary>
        public DbProxyLimits Limits { get; set; } = new();

        /// <summary>Hooks that pre- and post-process operations (see docs/HOOKS.md). Code only.</summary>
        public DbProxyHooks Hooks { get; } = new();

        /// <summary>
        /// Send only a generic message for unexpected failures of the service itself (kind "server") instead of the
        /// exception's type and message. Default false: every exception is passed to the client (never stack traces).
        /// </summary>
        public bool HideServerErrorDetails { get; set; }

        /// <summary>
        /// Log SQL text of executed commands at Debug level. Off by default: SQL can contain personal data.
        /// Credentials are never logged.
        /// </summary>
        public bool LogCommandText { get; set; }
    }

    /// <summary>One database the service tunnels to.</summary>
    public sealed class DbProxyTarget
    {
        /// <summary>Provider family: sqlite, postgresql, sqlserver, mysql or oracle.</summary>
        public string Provider { get; set; } = string.Empty;

        /// <summary>
        /// Connection string of the real database without credentials (host, port, database, TLS settings…).
        /// User id and password come from the client.
        /// </summary>
        public string ConnectionString { get; set; } = string.Empty;

        /// <summary>
        /// Connection-string keywords a client may add (for example "Application Name"). Keywords that select
        /// host, port, file, pipe or a credential source are refused at startup unless <see cref="AllowUnsafeOptions"/>.
        /// </summary>
        public List<string> AllowedOptions { get; set; } = new();

        /// <summary>Permit ChangeDatabase (and an initial "Database" option if allow-listed). Default false.</summary>
        public bool AllowChangeDatabase { get; set; }

        /// <summary>Return the real DataSource to clients instead of the target name. Default false.</summary>
        public bool RevealDataSource { get; set; }

        /// <summary>Skip the startup check that refuses dangerous allow-listed options.</summary>
        public bool AllowUnsafeOptions { get; set; }

        /// <summary>Upper bound for the client's connect timeout in seconds (default 30).</summary>
        public int MaxConnectTimeoutSeconds { get; set; } = 30;
    }

    /// <summary>Limits enforced per server, client address and session.</summary>
    public sealed class DbProxyLimits
    {
        public int MaxRequestBytes { get; set; } = 16 * 1024 * 1024;
        public int MaxRowsPerFetch { get; set; } = 65536;
        public int MaxBytesPerFetch { get; set; } = 8 * 1024 * 1024;
        public int MaxOpenReadersPerSession { get; set; } = 16;
        public int MaxSessionsPerClient { get; set; } = 32;
        public int MaxSessions { get; set; } = 1000;
        /// <summary>Upper bound for command timeouts in seconds; 0 = no cap.</summary>
        public int MaxCommandTimeoutSeconds { get; set; }

        /// <summary>
        /// Maximum <c>open</c> requests (successful or not) per client address per minute; 0 = unlimited (default).
        /// Slows down password guessing through the service; the database's own lockout policy still applies.
        /// </summary>
        public int MaxOpenAttemptsPerMinute { get; set; }
    }
}
