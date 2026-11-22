// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections;
using System.Collections.Generic;
using System.ComponentModel;
using System.Data.Common;
using System.Diagnostics.CodeAnalysis;
using System.Globalization;

namespace System.Data.DbProxy
{
    /// <summary>
    /// Connection string of a DbProxy connection. The keywords below are consumed by the client; every
    /// other keyword is passed through to the real driver on the server, which accepts it only if the
    /// target's allow-list contains it.
    /// <code>Server=https://host/dbproxy;Target=main;User ID=app;Password=…;Connect Timeout=15;Command Timeout=30</code>
    /// </summary>
    public sealed class DbProxyConnectionStringBuilder : DbConnectionStringBuilder
    {
        public const string ServerKey = "Server";
        public const string TargetKey = "Target";
        public const string UserIdKey = "User ID";
        public const string PasswordKey = "Password";
        public const string ConnectTimeoutKey = "Connect Timeout";
        public const string CommandTimeoutKey = "Command Timeout";
        public const string FetchSizeKey = "Fetch Size";
        public const string MaxFetchSizeKey = "Max Fetch Size";
        public const string PersistSecurityInfoKey = "Persist Security Info";
        public const string RetryWindowKey = "Retry Window";
        public const string PrefetchKey = "Prefetch";

        public const int DefaultConnectTimeout = 15;
        public const int DefaultCommandTimeout = 30;
        public const int DefaultFetchSize = 100;
        public const int DefaultMaxFetchSize = 16384;
        public const int DefaultRetryWindow = 30;

        private static readonly Dictionary<string, string> s_synonyms = new(StringComparer.OrdinalIgnoreCase)
        {
            ["server"] = ServerKey,
            ["url"] = ServerKey,
            ["service"] = ServerKey,
            ["service url"] = ServerKey,
            ["address"] = ServerKey,
            ["target"] = TargetKey,
            ["user id"] = UserIdKey,
            ["userid"] = UserIdKey,
            ["uid"] = UserIdKey,
            ["user"] = UserIdKey,
            ["username"] = UserIdKey,
            ["user name"] = UserIdKey,
            ["password"] = PasswordKey,
            ["pwd"] = PasswordKey,
            ["connect timeout"] = ConnectTimeoutKey,
            ["connection timeout"] = ConnectTimeoutKey,
            ["timeout"] = ConnectTimeoutKey,
            ["command timeout"] = CommandTimeoutKey,
            ["default command timeout"] = CommandTimeoutKey,
            ["fetch size"] = FetchSizeKey,
            ["max fetch size"] = MaxFetchSizeKey,
            ["persist security info"] = PersistSecurityInfoKey,
            ["persistsecurityinfo"] = PersistSecurityInfoKey,
            ["retry window"] = RetryWindowKey,
            ["prefetch"] = PrefetchKey,
        };

        public DbProxyConnectionStringBuilder() { }

        public DbProxyConnectionStringBuilder(string? connectionString)
        {
            ConnectionString = connectionString ?? string.Empty;
        }

        private static string Canonical(string keyword)
            => s_synonyms.TryGetValue(keyword.Trim(), out var c) ? c : keyword.Trim();

        /// <summary>True when the keyword is consumed by the client (not passed through to the driver).</summary>
        public static bool IsClientKeyword(string keyword) => s_synonyms.ContainsKey(keyword.Trim());

        [AllowNull]
        public override object this[string keyword]
        {
            get => base[Canonical(keyword)];
            set => base[Canonical(keyword)] = value!;
        }

        public override bool ContainsKey(string keyword) => base.ContainsKey(Canonical(keyword));
        public override bool Remove(string keyword) => base.Remove(Canonical(keyword));
        public override bool ShouldSerialize(string keyword) => base.ShouldSerialize(Canonical(keyword));
        public override bool TryGetValue(string keyword, [NotNullWhen(true)] out object? value) => base.TryGetValue(Canonical(keyword), out value);

        private string? GetString(string key) => TryGetValue(key, out var v) ? Convert.ToString(v, CultureInfo.InvariantCulture) : null;

        private int GetInt(string key, int defaultValue)
        {
            var s = GetString(key);
            if (string.IsNullOrWhiteSpace(s)) return defaultValue;
            if (!int.TryParse(s, NumberStyles.Integer, CultureInfo.InvariantCulture, out var v) || v < 0)
                throw new ArgumentException($"Invalid value '{s}' for connection string keyword '{key}'.");
            return v;
        }

        private bool GetBool(string key, bool defaultValue)
        {
            var s = GetString(key);
            if (string.IsNullOrWhiteSpace(s)) return defaultValue;
            return s.Trim().ToLowerInvariant() switch
            {
                "true" or "yes" or "1" => true,
                "false" or "no" or "0" => false,
                _ => throw new ArgumentException($"Invalid value '{s}' for connection string keyword '{key}'."),
            };
        }

        private void Set(string key, object? value)
        {
            if (value is null) Remove(key);
            else this[key] = value;
        }

        /// <summary>URL of the DbProxy service, for example https://example.com/dbproxy.</summary>
        [DisplayName(ServerKey)]
        public string? Server { get => GetString(ServerKey); set => Set(ServerKey, value); }

        /// <summary>Name of the target database configured on the service.</summary>
        [DisplayName(TargetKey)]
        public string? Target { get => GetString(TargetKey); set => Set(TargetKey, value); }

        /// <summary>Database user, passed to the real database.</summary>
        [DisplayName(UserIdKey)]
        public string? UserID { get => GetString(UserIdKey); set => Set(UserIdKey, value); }

        /// <summary>Database password, passed to the real database. Never logged by the service.</summary>
        [DisplayName(PasswordKey)]
        [PasswordPropertyText(true)]
        public string? Password { get => GetString(PasswordKey); set => Set(PasswordKey, value); }

        /// <summary>Seconds to wait for the connection to open (default 15).</summary>
        [DisplayName(ConnectTimeoutKey)]
        public int ConnectTimeout { get => GetInt(ConnectTimeoutKey, DefaultConnectTimeout); set => Set(ConnectTimeoutKey, value); }

        /// <summary>Default DbCommand.CommandTimeout in seconds (default 30).</summary>
        [DisplayName(CommandTimeoutKey)]
        public int CommandTimeout { get => GetInt(CommandTimeoutKey, DefaultCommandTimeout); set => Set(CommandTimeoutKey, value); }

        /// <summary>Rows in the first block fetched for a data reader (default 100). Later blocks grow ×4.</summary>
        [DisplayName(FetchSizeKey)]
        public int FetchSize { get => GetInt(FetchSizeKey, DefaultFetchSize); set => Set(FetchSizeKey, value); }

        /// <summary>Upper bound of the adaptive block size in rows (default 16384).</summary>
        [DisplayName(MaxFetchSizeKey)]
        public int MaxFetchSize { get => GetInt(MaxFetchSizeKey, DefaultMaxFetchSize); set => Set(MaxFetchSizeKey, value); }

        /// <summary>When false (default), the password is removed from ConnectionString once the connection is open.</summary>
        [DisplayName(PersistSecurityInfoKey)]
        public bool PersistSecurityInfo { get => GetBool(PersistSecurityInfoKey, false); set => Set(PersistSecurityInfoKey, value); }

        /// <summary>
        /// Seconds during which a request that failed in the network (no connection, lost response, proxy 502/503/504) is
        /// resent (default 30; 0 = never). Resending is exactly-once: the service answers a repeated request from its
        /// replay cache instead of running it again.
        /// </summary>
        [DisplayName(RetryWindowKey)]
        public int RetryWindow { get => GetInt(RetryWindowKey, DefaultRetryWindow); set => Set(RetryWindowKey, value); }

        /// <summary>
        /// When true (default), a data reader requests the next block of rows while the application is still reading
        /// the current one (from the middle of the block on), hiding one round trip per block.
        /// </summary>
        [DisplayName(PrefetchKey)]
        public bool Prefetch { get => GetBool(PrefetchKey, true); set => Set(PrefetchKey, value); }

        /// <summary>The keywords that are passed through to the driver on the server.</summary>
        public IEnumerable<KeyValuePair<string, string>> PassThroughOptions
        {
            get
            {
                foreach (string key in (ICollection)Keys)
                {
                    if (IsClientKeyword(key)) continue;
                    yield return new KeyValuePair<string, string>(key, Convert.ToString(this[key], CultureInfo.InvariantCulture) ?? string.Empty);
                }
            }
        }

        internal string WithoutPassword()
        {
            var copy = new DbProxyConnectionStringBuilder(ConnectionString);
            copy.Remove(PasswordKey);
            return copy.ConnectionString;
        }
    }
}
