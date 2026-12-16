// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Shared between the DbProxy client and the ASP.NET Core server (linked source).
// Normative description: docs/PROTOCOL.md section 4.

namespace System.Data.DbProxy.Protocol
{
    /// <summary>Tag byte that precedes every value on the wire.</summary>
    internal enum WireTag : byte
    {
        Null = 0x00,
        False = 0x01,
        True = 0x02,
        Byte = 0x03,
        SByte = 0x04,
        Int16 = 0x05,
        UInt16 = 0x06,
        Int32 = 0x07,
        UInt32 = 0x08,
        Int64 = 0x09,
        UInt64 = 0x0A,
        Single = 0x0B,
        Double = 0x0C,
        Decimal = 0x0D,
        DecimalSpecial = 0x0E,
        String = 0x0F,
        Char = 0x10,
        Guid = 0x11,
        Binary = 0x12,
        DateTime = 0x13,
        DateTimeOffset = 0x14,
        TimeSpan = 0x15,
        DateOnly = 0x16,
        TimeOnly = 0x17,
        Array = 0x18,
        ValueError = 0x19,
        TypeRef = 0x1A,

        List = 0x20,
        Struct = 0x21,
        RowBlock = 0x22,
        Table = 0x23,
    }

    /// <summary>Error kinds carried by a ValueError (PROTOCOL.md 10.6).</summary>
    internal enum ValueErrorKind : byte
    {
        InvalidCast = 1,
        Overflow = 2,
        NotSupported = 3,
        Format = 4,
        Argument = 5,
        InvalidOperation = 6,
    }

    /// <summary>Execution modes of the execute operation.</summary>
    internal enum ExecuteMode
    {
        NonQuery = 1,
        Scalar = 2,
        Reader = 3,
    }

    /// <summary>Operation names (the last path segment of B/v1/{op}).</summary>
    internal static class Ops
    {
        public const string Open = "open";
        public const string Close = "close";
        public const string Ping = "ping";
        public const string ChangeDatabase = "change-database";
        public const string Begin = "begin";
        public const string Commit = "commit";
        public const string Rollback = "rollback";
        public const string Savepoint = "savepoint";
        public const string Execute = "execute";
        public const string Fetch = "fetch";
        public const string NextResult = "next-result";
        public const string CloseReader = "close-reader";
        public const string ReaderSchema = "reader-schema";
        public const string GetSchema = "get-schema";
        public const string Cancel = "cancel";
        public const string ExecuteBatch = "execute-batch";

        /// <summary>Capability: the target's driver supports DbBatch and the server implements execute-batch.</summary>
        public const string CapabilityBatch = "batch";

        /// <summary>Capability: numbered requests with replay of lost responses (PROTOCOL.md 5.4).</summary>
        public const string CapabilityReplay = "replay";

        public const string ContentType = "application/vnd.dbproxy";
        public const int ProtocolMajor = 1;
        public const int ProtocolMinor = 0;
    }

    /// <summary>Error kinds (PROTOCOL.md 8.2).</summary>
    internal static class ErrorKinds
    {
        public const string Database = "database";
        public const string Exception = "exception";
        public const string Canceled = "canceled";
        public const string Session = "session";
        public const string Target = "target";
        public const string Limit = "limit";
        public const string Protocol = "protocol";
        public const string Server = "server";
        public const string Notice = "notice";
        public const string Rejected = "rejected";
    }

    /// <summary>Field ids. Common request/response fields and per-operation fields (PROTOCOL.md 6).</summary>
    internal static class F
    {
        // common request
        public const int ConnectionId = 1;
        public const int Token = 2;
        public const int Seq = 100;
        public const int Ack = 101;
        public const int OpenNonce = 102;
        // common response
        public const int Error = 1;
        public const int Notices = 2;

        // open request
        public const int OpenTarget = 3;
        public const int OpenUser = 4;
        public const int OpenPassword = 5;
        public const int OpenOptions = 6;
        public const int OpenConnectTimeout = 7;
        public const int OpenProtocolVersion = 8;
        public const int OpenCapabilities = 9;
        public const int OpenClientName = 10;
        // open response
        public const int OpenRConnectionId = 3;
        public const int OpenRToken = 4;
        public const int OpenRServerVersion = 5;
        public const int OpenRDatabase = 6;
        public const int OpenRDataSource = 7;
        public const int OpenRProtocolVersion = 8;
        public const int OpenRCapabilities = 9;
        public const int OpenRIdleTimeout = 10;
        public const int OpenRProvider = 11;
        public const int OpenRDialect = 12;
        public const int OpenRLimits = 13;
        public const int OpenRServerName = 14;

        // key/value struct
        public const int KvKey = 1;
        public const int KvValue = 2;

        // dialect struct
        public const int DialectQuotePrefix = 1;
        public const int DialectQuoteSuffix = 2;
        public const int DialectParameterMarker = 3;
        public const int DialectSupportsNamedParameters = 4;
        public const int DialectSupportsSavepoints = 5;
        public const int DialectCanCreateBatch = 6;
        public const int DialectCatalogSeparator = 7;
        public const int DialectSchemaSeparator = 8;

        // limits struct
        public const int LimitMaxRequestBytes = 1;
        public const int LimitMaxRowsPerFetch = 2;
        public const int LimitMaxBytesPerFetch = 3;
        public const int LimitMaxOpenReaders = 4;
        public const int LimitMaxSessionsPerClient = 5;
        public const int LimitMaxSessions = 6;
        public const int LimitMaxCommandTimeout = 7;

        // change-database
        public const int Database = 3;

        // begin
        public const int BeginIsolationLevel = 3;
        public const int BeginRTransactionId = 3;
        public const int BeginRIsolationLevel = 4;
        public const int BeginRSupportsSavepoints = 5;

        // commit / rollback / savepoint
        public const int TxId = 3;
        public const int RollbackSavepoint = 4;
        public const int SavepointName = 4;
        public const int SavepointAction = 5;

        // execute request
        public const int ExecTransactionId = 3;
        public const int ExecCommandText = 4;
        public const int ExecCommandType = 5;
        public const int ExecCommandTimeout = 6;
        public const int ExecParameters = 7;
        public const int ExecMode = 8;
        public const int ExecBehavior = 9;
        public const int ExecMaxRows = 10;
        public const int ExecMaxBytes = 11;
        public const int ExecPrepare = 12;
        public const int ExecBatchCommands = 13;
        // batch command struct
        public const int BatchText = 1;
        public const int BatchType = 2;
        public const int BatchParameters = 3;
        // execute response
        public const int ExecRRecordsAffected = 3;
        public const int ExecROutputs = 4;
        public const int ExecRScalar = 5;
        public const int ExecRReaderId = 6;
        public const int ExecRResult = 7;
        public const int ExecRBatchRecordsAffected = 8;

        // parameter struct
        public const int ParamName = 1;
        public const int ParamDirection = 2;
        public const int ParamDbType = 3;
        public const int ParamSize = 4;
        public const int ParamPrecision = 5;
        public const int ParamScale = 6;
        public const int ParamIsNullable = 7;
        public const int ParamValue = 8;
        public const int ParamDataTypeName = 9;

        // output struct
        public const int OutIndex = 1;
        public const int OutValue = 2;
        public const int OutCommand = 3;

        // fetch / next-result / close-reader / reader-schema requests
        public const int ReaderId = 3;
        public const int FetchMaxRows = 4;
        public const int FetchMaxBytes = 5;
        public const int ReaderSchemaKind = 4;
        // fetch response
        public const int FetchRRows = 3;
        public const int FetchREndOfResult = 4;
        public const int FetchRPendingError = 5;
        // next-result response
        public const int NextRHasResult = 3;
        public const int NextRResult = 4;
        public const int NextRRecordsAffected = 5;
        public const int NextROutputs = 6;
        public const int NextRBatchRecordsAffected = 7;
        // close-reader response
        public const int CloseRRecordsAffected = 3;
        public const int CloseROutputs = 4;
        public const int CloseRBatchRecordsAffected = 5;
        // reader-schema response
        public const int SchemaRTable = 3;
        public const int SchemaRColumns = 4;

        // get-schema
        public const int GetSchemaCollection = 3;
        public const int GetSchemaRestrictions = 4;
        public const int GetSchemaRTable = 3;

        // cancel
        public const int CancelMode = 3;

        // result set struct
        public const int RsFields = 1;
        public const int RsRows = 2;
        public const int RsEndOfResult = 3;
        public const int RsHasRows = 4;
        public const int RsSchemaTable = 5;
        public const int RsRecordsAffected = 6;
        public const int RsVisibleFieldCount = 7;
        public const int RsPendingError = 8;

        // field struct
        public const int FieldName = 1;
        public const int FieldDataTypeName = 2;
        public const int FieldType = 3;
        public const int FieldDynamicType = 4;
        public const int FieldTypeError = 5;
        public const int FieldDataTypeFromValue = 6;
        public const int FieldPrecision = 7;
        public const int FieldScale = 8;

        // error struct
        public const int ErrKind = 1;
        public const int ErrMessage = 2;
        public const int ErrExceptionType = 3;
        public const int ErrErrorCode = 4;
        public const int ErrSqlState = 5;
        public const int ErrNumber = 6;
        public const int ErrState = 7;
        public const int ErrClass = 8;
        public const int ErrServer = 9;
        public const int ErrProcedure = 10;
        public const int ErrLineNumber = 11;
        public const int ErrIsTransient = 12;
        public const int ErrErrors = 13;
        public const int ErrProperties = 14;

        // DbColumn struct
        public const int ColColumnName = 1;
        public const int ColColumnOrdinal = 2;
        public const int ColColumnSize = 3;
        public const int ColNumericPrecision = 4;
        public const int ColNumericScale = 5;
        public const int ColDataType = 6;
        public const int ColDataTypeName = 7;
        public const int ColAllowDBNull = 8;
        public const int ColBaseCatalogName = 9;
        public const int ColBaseColumnName = 10;
        public const int ColBaseSchemaName = 11;
        public const int ColBaseServerName = 12;
        public const int ColBaseTableName = 13;
        public const int ColIsAliased = 14;
        public const int ColIsAutoIncrement = 15;
        public const int ColIsExpression = 16;
        public const int ColIsHidden = 17;
        public const int ColIsIdentity = 18;
        public const int ColIsKey = 19;
        public const int ColIsLong = 20;
        public const int ColIsReadOnly = 21;
        public const int ColIsUnique = 22;
        public const int ColUdtAssemblyQualifiedName = 23;
    }
}
