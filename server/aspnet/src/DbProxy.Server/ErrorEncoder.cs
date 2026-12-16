// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Collections;
using System.Collections.Generic;
using System.Data.Common;
using System.Data.DbProxy.Protocol;
using System.Reflection;

namespace DbProxy.Server
{
    /// <summary>
    /// Encodes exceptions and informational messages as Error Structs (PROTOCOL.md 8). Provider fields are
    /// read by property name so that the library does not reference any driver.
    /// </summary>
    internal static class ErrorEncoder
    {
        /// <summary>BCL exception types that travel with their type (kind = exception).</summary>
        private static readonly HashSet<string> s_passThroughTypes = new(StringComparer.Ordinal)
        {
            "System.InvalidOperationException", "System.ArgumentException", "System.ArgumentOutOfRangeException",
            "System.ArgumentNullException", "System.InvalidCastException", "System.OverflowException", "System.FormatException",
            "System.NotSupportedException", "System.NotImplementedException", "System.IndexOutOfRangeException",
            "System.TimeoutException", "System.Data.SqlTypes.SqlNullValueException",
        };

        /// <summary>PostgreSQL fields copied into properties.</summary>
        private static readonly string[] s_postgresProperties =
        {
            "Severity", "InvariantSeverity", "MessageText", "Detail", "Hint", "Position", "InternalPosition", "InternalQuery",
            "Where", "SchemaName", "TableName", "ColumnName", "DataTypeName", "ConstraintName", "File", "Line", "Routine",
        };

        public static void WriteError(WireWriter w, Exception ex, bool canceledByClient, bool hideServerDetails = false)
        {
            w.Field(F.Error);
            WriteErrorStruct(w, ex, canceledByClient, hideServerDetails);
        }

        /// <summary>
        /// Writes the Error Struct of an exception (PROTOCOL.md 8.1). Every exception is described: database errors
        /// completely, hook rejections with their message/number/SQLSTATE, other exceptions with type and message
        /// (generic when <paramref name="hideServerDetails"/>). Stack traces are never sent.
        /// </summary>
        public static void WriteErrorStruct(WireWriter w, Exception ex, bool canceledByClient, bool hideServerDetails = false)
        {
            w.BeginStruct();
            switch (ex)
            {
                case SessionException:
                    Basic(w, ErrorKinds.Session, ex.Message);
                    break;
                case TargetNotAllowedException:
                    Basic(w, ErrorKinds.Target, ex.Message);
                    break;
                case DbProxyRejectedException rejected:
                    Basic(w, ErrorKinds.Rejected, rejected.Message);
                    if (rejected.Number != 0) w.FieldInt32(F.ErrNumber, rejected.Number);
                    w.FieldString(F.ErrSqlState, rejected.SqlState);
                    break;
                case LimitException:
                    Basic(w, ErrorKinds.Limit, ex.Message);
                    break;
                case ProtocolException:
                case WireFormatException:
                    Basic(w, ErrorKinds.Protocol, ex.Message);
                    break;
                case OperationCanceledException when canceledByClient:
                    Basic(w, ErrorKinds.Canceled, ex.Message);
                    break;
                case DbException db:
                    WriteDbException(w, db);
                    break;
                default:
                {
                    var type = ex.GetType().FullName ?? string.Empty;
                    if (ex is OperationCanceledException) type = "System.OperationCanceledException";
                    if (s_passThroughTypes.Contains(type) || ex is OperationCanceledException)
                    {
                        w.FieldString(F.ErrKind, ErrorKinds.Exception);
                        w.FieldString(F.ErrMessage, ex.Message);
                        w.FieldString(F.ErrExceptionType, type == "System.Data.SqlTypes.SqlNullValueException" ? "System.InvalidCastException" : type);
                    }
                    else if (hideServerDetails)
                    {
                        Basic(w, ErrorKinds.Server, "The DbProxy service failed to process the request. Details are in the service log.");
                    }
                    else
                    {
                        Basic(w, ErrorKinds.Server, ex.Message);
                        w.FieldString(F.ErrExceptionType, type);
                    }
                    break;
                }
            }
            w.EndStruct();
        }

        /// <summary>The error ODP.NET raises when DbCommand.Cancel() stops a running command (ORA-01013).</summary>
        public static void WriteOracleCancel(WireWriter w)
        {
            const string message = "ORA-01013: User requested cancel of current operation.\nhttps://docs.oracle.com/error-help/db/ora-01013/";
            w.Field(F.Error);
            w.BeginStruct();
            w.FieldString(F.ErrKind, ErrorKinds.Database);
            w.FieldString(F.ErrMessage, message);
            w.FieldString(F.ErrExceptionType, "Oracle.ManagedDataAccess.Client.OracleException");
            w.FieldInt32(F.ErrErrorCode, -2147467259);
            w.FieldInt32(F.ErrNumber, 1013);
            w.Field(F.ErrErrors);
            w.BeginList(1);
            w.BeginStruct();
            w.FieldString(F.ErrMessage, message);
            w.FieldInt32(F.ErrNumber, 1013);
            w.EndStruct();
            w.EndStruct();
        }

        private static void Basic(WireWriter w, string kind, string message)
        {
            w.FieldString(F.ErrKind, kind);
            w.FieldString(F.ErrMessage, message);
        }

        private static void WriteDbException(WireWriter w, DbException ex)
        {
            w.FieldString(F.ErrKind, ErrorKinds.Database);
            w.FieldString(F.ErrMessage, ex.Message);
            w.FieldString(F.ErrExceptionType, ex.GetType().FullName);
            w.FieldInt32(F.ErrErrorCode, ex.ErrorCode);
            w.FieldString(F.ErrSqlState, ex.SqlState);
            WriteCommonFields(w, ex);
            if (ex.IsTransient) w.FieldBool(F.ErrIsTransient, true);
            if (GetProperty(ex, "Errors") is IEnumerable errors and not string)
            {
                var list = new List<object>();
                foreach (var e in errors) if (e is not null) list.Add(e);
                if (list.Count > 0)
                {
                    w.Field(F.ErrErrors);
                    w.BeginList(list.Count);
                    foreach (var e in list) WriteErrorObject(w, e, kind: null);
                }
            }
            WriteProperties(w, ex);
        }

        /// <summary>Number/State/Class/Server/Procedure/LineNumber from whatever object carries them.</summary>
        private static void WriteCommonFields(WireWriter w, object source)
        {
            var number = GetInt(source, "Number") ?? GetInt(source, "SqliteErrorCode") ?? GetInt(source, "Code");
            if (number is int n) w.FieldInt32(F.ErrNumber, n);
            if (GetInt(source, "State") is int state) w.FieldInt32(F.ErrState, state);
            if (GetInt(source, "Class") is int cls) w.FieldInt32(F.ErrClass, cls);
            if (GetProperty(source, "Server") is string server) w.FieldString(F.ErrServer, server);
            if (GetProperty(source, "Procedure") is string proc) w.FieldString(F.ErrProcedure, proc);
            if (GetInt(source, "LineNumber") is int line) w.FieldInt32(F.ErrLineNumber, line);
        }

        private static void WriteProperties(WireWriter w, object source)
        {
            var props = new List<KeyValuePair<string, object>>();
            foreach (var name in s_postgresProperties)
            {
                var v = GetProperty(source, name);
                if (v is not null && (v is not int i || i != 0)) props.Add(new(name, v));
            }
            if (GetProperty(source, "SqliteExtendedErrorCode") is int ext) props.Add(new("SqliteExtendedErrorCode", ext));
            if (props.Count == 0) return;
            w.Field(F.ErrProperties);
            w.BeginList(props.Count);
            foreach (var (k, v) in props)
            {
                w.BeginStruct();
                w.FieldString(F.KvKey, k);
                w.Field(F.KvValue);
                ProviderAdapter.WriteObject(w, v);
                w.EndStruct();
            }
        }

        /// <summary>One error object (SqlError, MySqlError, PostgresNotice…) as an Error Struct.</summary>
        public static void WriteErrorObject(WireWriter w, object e, string? kind)
        {
            w.BeginStruct();
            if (kind is not null) w.FieldString(F.ErrKind, kind);
            var message = GetProperty(e, "Message") as string ?? GetProperty(e, "MessageText") as string ?? e.ToString() ?? string.Empty;
            w.FieldString(F.ErrMessage, message);
            if (GetProperty(e, "SqlState") is string sqlState) w.FieldString(F.ErrSqlState, sqlState);
            WriteCommonFields(w, e);
            WriteProperties(w, e);
            w.EndStruct();
        }

        private static object? GetProperty(object source, string name)
        {
            try
            {
                var p = source.GetType().GetProperty(name, BindingFlags.Public | BindingFlags.Instance);
                return p?.GetIndexParameters().Length == 0 ? p.GetValue(source) : null;
            }
            catch (Exception)
            {
                return null;
            }
        }

        private static int? GetInt(object source, string name) => GetProperty(source, name) switch
        {
            int i => i,
            byte b => b,
            short s => s,
            Enum e => Convert.ToInt32(e, System.Globalization.CultureInfo.InvariantCulture),
            _ => null,
        };
    }
}
