// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Data.Common;
using System.Data.DbProxy.Protocol;

namespace System.Data.DbProxy
{
    /// <summary>
    /// The exception thrown for errors reported by the database (through the DbProxy service) and for
    /// DbProxy-level failures (session expired, target not allowed, limits, transport).
    /// For database errors, <see cref="Exception.Message"/>, <c>ErrorCode</c>,
    /// <see cref="SqlState"/>, <see cref="Number"/> and the other properties carry exactly what the
    /// real driver reported on the server.
    /// </summary>
    public sealed class DbProxyException : DbException
    {
        private static readonly IReadOnlyDictionary<string, object?> s_noProperties =
            new ReadOnlyDictionary<string, object?>(new Dictionary<string, object?>());

        private readonly string? _sqlState;
        private readonly bool _isTransient;

        internal DbProxyException(string message, string kind, Exception? inner = null, bool isTransient = false, bool retryable = false)
            : base(message, inner)
        {
            Kind = kind;
            _isTransient = isTransient;
            Retryable = retryable;
            Errors = Array.Empty<DbProxyError>();
            Properties = s_noProperties;
        }

        internal DbProxyException(WireStruct error)
            : base(error.GetString(F.ErrMessage) ?? "Unknown DbProxy error.", error.GetInt32(F.ErrErrorCode))
        {
            Kind = error.GetString(F.ErrKind) ?? ErrorKinds.Server;
            ProviderExceptionType = error.GetString(F.ErrExceptionType);
            _sqlState = error.GetString(F.ErrSqlState);
            _isTransient = error.GetBool(F.ErrIsTransient);
            Number = error.GetInt32(F.ErrNumber);
            State = error.GetInt32(F.ErrState);
            Class = error.GetInt32(F.ErrClass);
            Server = error.GetString(F.ErrServer);
            Procedure = error.GetString(F.ErrProcedure);
            LineNumber = error.GetInt32(F.ErrLineNumber);
            var errors = new List<DbProxyError>();
            if (error.GetList(F.ErrErrors) is { } list)
            {
                foreach (var item in list)
                {
                    if (item is WireStruct s) errors.Add(new DbProxyError(s));
                }
            }
            Errors = errors;
            Properties = ReadProperties(error);
        }

        internal static IReadOnlyDictionary<string, object?> ReadProperties(WireStruct error)
        {
            if (error.GetList(F.ErrProperties) is not { Count: > 0 } props) return s_noProperties;
            var dict = new Dictionary<string, object?>(StringComparer.Ordinal);
            foreach (var p in props)
            {
                if (p is WireStruct kv && kv.GetString(F.KvKey) is { } key)
                {
                    var v = kv.Get(F.KvValue);
                    dict[key] = v is DBNull ? null : v;
                }
            }
            return new ReadOnlyDictionary<string, object?>(dict);
        }

        /// <summary>
        /// Transport failures after which the request may not have been processed (no connection, response lost, proxy
        /// 502/503/504): safe to resend with the same sequence number when the session negotiated replay.
        /// </summary>
        internal bool Retryable { get; }

        /// <summary>Error kind from the protocol: database, exception, session, target, limit, protocol, server, transport.</summary>
        public string Kind { get; }

        /// <summary>Full type name of the exception the driver raised on the server, when known.</summary>
        public string? ProviderExceptionType { get; }

        /// <inheritdoc />
        public override string? SqlState => _sqlState;

        /// <inheritdoc />
        public override bool IsTransient => _isTransient;

        /// <summary>Provider error number (SQL Server and MySQL error number, SQLite result code; 0 for PostgreSQL).</summary>
        public int Number { get; }

        /// <summary>SQL Server error state.</summary>
        public int State { get; }

        /// <summary>SQL Server error class (severity).</summary>
        public int Class { get; }

        /// <summary>SQL Server instance name reported with the error.</summary>
        public string? Server { get; }

        /// <summary>Stored procedure where the error occurred (SQL Server).</summary>
        public string? Procedure { get; }

        /// <summary>Line number of the error (SQL Server).</summary>
        public int LineNumber { get; }

        /// <summary>Individual errors when the database reported several (SQL Server).</summary>
        public IReadOnlyList<DbProxyError> Errors { get; }

        /// <summary>Further provider fields (PostgreSQL Detail, Hint, Position, ConstraintName…; SQLite extended code).</summary>
        public IReadOnlyDictionary<string, object?> Properties { get; }

        /// <summary>True when the server reported that the session no longer exists (idle timeout, restart).</summary>
        public bool IsSessionLost => Kind == ErrorKinds.Session;
    }

    /// <summary>One error or informational message reported by the database.</summary>
    public sealed class DbProxyError
    {
        internal DbProxyError(WireStruct s)
        {
            Message = s.GetString(F.ErrMessage) ?? string.Empty;
            Number = s.GetInt32(F.ErrNumber);
            State = s.GetInt32(F.ErrState);
            Class = s.GetInt32(F.ErrClass);
            Server = s.GetString(F.ErrServer);
            Procedure = s.GetString(F.ErrProcedure);
            LineNumber = s.GetInt32(F.ErrLineNumber);
            SqlState = s.GetString(F.ErrSqlState);
            Properties = DbProxyException.ReadProperties(s);
        }

        public string Message { get; }
        public int Number { get; }
        public int State { get; }
        public int Class { get; }
        public string? Server { get; }
        public string? Procedure { get; }
        public int LineNumber { get; }
        public string? SqlState { get; }
        public IReadOnlyDictionary<string, object?> Properties { get; }

        public override string ToString() => Message;
    }

    /// <summary>Arguments of <see cref="DbProxyConnection.InfoMessage"/>.</summary>
    public sealed class DbProxyInfoMessageEventArgs : EventArgs
    {
        internal DbProxyInfoMessageEventArgs(IReadOnlyList<DbProxyError> errors)
        {
            Errors = errors;
        }

        /// <summary>The messages, in the order the database produced them.</summary>
        public IReadOnlyList<DbProxyError> Errors { get; }

        /// <summary>All messages joined by new lines (as SqlClient's SqlInfoMessageEventArgs.Message).</summary>
        public string Message => string.Join(Environment.NewLine, System.Linq.Enumerable.Select(Errors, e => e.Message));
    }

    /// <summary>Handler for <see cref="DbProxyConnection.InfoMessage"/>.</summary>
    public delegate void DbProxyInfoMessageEventHandler(object sender, DbProxyInfoMessageEventArgs e);

    internal static class ErrorMapper
    {
        /// <summary>Converts an error Struct into the exception the application should see.</summary>
        public static Exception ToException(WireStruct error, Threading.CancellationToken cancellationToken)
        {
            var kind = error.GetString(F.ErrKind);
            var message = error.GetString(F.ErrMessage) ?? "Unknown DbProxy error.";
            if (kind == ErrorKinds.Canceled)
            {
                return new OperationCanceledException(message, cancellationToken);
            }
            if (kind == ErrorKinds.Exception)
            {
                switch (error.GetString(F.ErrExceptionType))
                {
                    case "System.InvalidOperationException": return new InvalidOperationException(message);
                    case "System.ArgumentException": return new ArgumentException(message);
                    case "System.ArgumentOutOfRangeException": return new ArgumentOutOfRangeException(null, message);
                    case "System.ArgumentNullException": return new ArgumentNullException(null, message);
                    case "System.InvalidCastException": return new InvalidCastException(message);
                    case "System.OverflowException": return new OverflowException(message);
                    case "System.FormatException": return new FormatException(message);
                    case "System.NotSupportedException": return new NotSupportedException(message);
                    case "System.NotImplementedException": return new NotImplementedException(message);
                    case "System.IndexOutOfRangeException": return new IndexOutOfRangeException(message);
                    case "System.TimeoutException": return new TimeoutException(message);
                    case "System.OperationCanceledException":
                    case "System.Threading.Tasks.TaskCanceledException":
                        return new OperationCanceledException(message, cancellationToken);
                }
            }
            return new DbProxyException(error);
        }
    }
}
