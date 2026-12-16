// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Tags, field ids and operation names of the DbProxy wire protocol (docs/PROTOCOL.md sections 4 and 6).
// Mirrors client/dotnet/src/DbProxy.Client/Protocol/WireTag.cs.

export const Tag = Object.freeze({
  Null: 0x00,
  False: 0x01,
  True: 0x02,
  Byte: 0x03,
  SByte: 0x04,
  Int16: 0x05,
  UInt16: 0x06,
  Int32: 0x07,
  UInt32: 0x08,
  Int64: 0x09,
  UInt64: 0x0a,
  Single: 0x0b,
  Double: 0x0c,
  Decimal: 0x0d,
  DecimalSpecial: 0x0e,
  String: 0x0f,
  Char: 0x10,
  Guid: 0x11,
  Binary: 0x12,
  DateTime: 0x13,
  DateTimeOffset: 0x14,
  TimeSpan: 0x15,
  DateOnly: 0x16,
  TimeOnly: 0x17,
  Array: 0x18,
  ValueError: 0x19,
  TypeRef: 0x1a,
  List: 0x20,
  Struct: 0x21,
  RowBlock: 0x22,
  Table: 0x23,
});

/** ValueError kinds (PROTOCOL.md 10.6). */
export const ValueErrorKind = Object.freeze({
  InvalidCast: 1,
  Overflow: 2,
  NotSupported: 3,
  Format: 4,
  Argument: 5,
  InvalidOperation: 6,
});

/** DecimalSpecial kinds. */
export const DecimalSpecial = Object.freeze({ NaN: 0, PositiveInfinity: 1, NegativeInfinity: 2 });

export const ExecuteMode = Object.freeze({ NonQuery: 1, Scalar: 2, Reader: 3 });

export const Ops = Object.freeze({
  Open: 'open',
  Close: 'close',
  Ping: 'ping',
  ChangeDatabase: 'change-database',
  Begin: 'begin',
  Commit: 'commit',
  Rollback: 'rollback',
  Savepoint: 'savepoint',
  Execute: 'execute',
  Fetch: 'fetch',
  NextResult: 'next-result',
  CloseReader: 'close-reader',
  ReaderSchema: 'reader-schema',
  GetSchema: 'get-schema',
  Cancel: 'cancel',
});

export const ALL_OPS = new Set(Object.values(Ops));
export const CONTENT_TYPE = 'application/vnd.dbproxy';
/** Optional capabilities this server can negotiate (PROTOCOL.md 9). */
export const Capabilities = Object.freeze({ Replay: 'replay' });
export const PROTOCOL_MAJOR = 1;
export const PROTOCOL_MINOR = 0;

export const ErrorKinds = Object.freeze({
  Database: 'database',
  Exception: 'exception',
  Canceled: 'canceled',
  Session: 'session',
  Target: 'target',
  Limit: 'limit',
  Protocol: 'protocol',
  Server: 'server',
  Rejected: 'rejected',
  Notice: 'notice',
});

/** Field ids (PROTOCOL.md 6). Names follow WireTag.cs. */
export const F = Object.freeze({
  ConnectionId: 1,
  Token: 2,
  Seq: 100,
  Ack: 101,
  OpenNonce: 102,
  Error: 1,
  Notices: 2,

  OpenTarget: 3,
  OpenUser: 4,
  OpenPassword: 5,
  OpenOptions: 6,
  OpenConnectTimeout: 7,
  OpenProtocolVersion: 8,
  OpenCapabilities: 9,
  OpenClientName: 10,
  OpenRConnectionId: 3,
  OpenRToken: 4,
  OpenRServerVersion: 5,
  OpenRDatabase: 6,
  OpenRDataSource: 7,
  OpenRProtocolVersion: 8,
  OpenRCapabilities: 9,
  OpenRIdleTimeout: 10,
  OpenRProvider: 11,
  OpenRDialect: 12,
  OpenRLimits: 13,
  OpenRServerName: 14,

  KvKey: 1,
  KvValue: 2,

  DialectQuotePrefix: 1,
  DialectQuoteSuffix: 2,
  DialectParameterMarker: 3,
  DialectSupportsNamedParameters: 4,
  DialectSupportsSavepoints: 5,
  DialectCanCreateBatch: 6,
  DialectCatalogSeparator: 7,
  DialectSchemaSeparator: 8,

  LimitMaxRequestBytes: 1,
  LimitMaxRowsPerFetch: 2,
  LimitMaxBytesPerFetch: 3,
  LimitMaxOpenReaders: 4,
  LimitMaxSessionsPerClient: 5,
  LimitMaxSessions: 6,
  LimitMaxCommandTimeout: 7,

  Database: 3,

  BeginIsolationLevel: 3,
  BeginRTransactionId: 3,
  BeginRIsolationLevel: 4,
  BeginRSupportsSavepoints: 5,

  TxId: 3,
  RollbackSavepoint: 4,
  SavepointName: 4,
  SavepointAction: 5,

  ExecTransactionId: 3,
  ExecCommandText: 4,
  ExecCommandType: 5,
  ExecCommandTimeout: 6,
  ExecParameters: 7,
  ExecMode: 8,
  ExecBehavior: 9,
  ExecMaxRows: 10,
  ExecMaxBytes: 11,
  ExecPrepare: 12,
  ExecRRecordsAffected: 3,
  ExecROutputs: 4,
  ExecRScalar: 5,
  ExecRReaderId: 6,
  ExecRResult: 7,

  ParamName: 1,
  ParamDirection: 2,
  ParamDbType: 3,
  ParamSize: 4,
  ParamPrecision: 5,
  ParamScale: 6,
  ParamIsNullable: 7,
  ParamValue: 8,
  ParamDataTypeName: 9,

  OutIndex: 1,
  OutValue: 2,

  ReaderId: 3,
  FetchMaxRows: 4,
  FetchMaxBytes: 5,
  ReaderSchemaKind: 4,
  FetchRRows: 3,
  FetchREndOfResult: 4,
  FetchRPendingError: 5,
  NextRHasResult: 3,
  NextRResult: 4,
  NextRRecordsAffected: 5,
  NextROutputs: 6,
  CloseRRecordsAffected: 3,
  CloseROutputs: 4,
  SchemaRTable: 3,
  SchemaRColumns: 4,

  GetSchemaCollection: 3,
  GetSchemaRestrictions: 4,
  GetSchemaRTable: 3,

  CancelMode: 3,

  RsFields: 1,
  RsRows: 2,
  RsEndOfResult: 3,
  RsHasRows: 4,
  RsSchemaTable: 5,
  RsRecordsAffected: 6,
  RsVisibleFieldCount: 7,
  RsPendingError: 8,

  FieldName: 1,
  FieldDataTypeName: 2,
  FieldType: 3,
  FieldDynamicType: 4,
  FieldTypeError: 5,
  FieldDataTypeFromValue: 6,
  FieldPrecision: 7,
  FieldScale: 8,

  ErrKind: 1,
  ErrMessage: 2,
  ErrExceptionType: 3,
  ErrErrorCode: 4,
  ErrSqlState: 5,
  ErrNumber: 6,
  ErrState: 7,
  ErrClass: 8,
  ErrServer: 9,
  ErrProcedure: 10,
  ErrLineNumber: 11,
  ErrIsTransient: 12,
  ErrErrors: 13,
  ErrProperties: 14,

  ColColumnName: 1,
  ColColumnOrdinal: 2,
  ColColumnSize: 3,
  ColNumericPrecision: 4,
  ColNumericScale: 5,
  ColDataType: 6,
  ColDataTypeName: 7,
  ColAllowDBNull: 8,
  ColBaseCatalogName: 9,
  ColBaseColumnName: 10,
  ColBaseSchemaName: 11,
  ColBaseServerName: 12,
  ColBaseTableName: 13,
  ColIsAliased: 14,
  ColIsAutoIncrement: 15,
  ColIsExpression: 16,
  ColIsHidden: 17,
  ColIsIdentity: 18,
  ColIsKey: 19,
  ColIsLong: 20,
  ColIsReadOnly: 21,
  ColIsUnique: 22,
  ColUdtAssemblyQualifiedName: 23,
});

/** System.Data.DbType values. */
export const DbType = Object.freeze({
  AnsiString: 0,
  Binary: 1,
  Byte: 2,
  Boolean: 3,
  Currency: 4,
  Date: 5,
  DateTime: 6,
  Decimal: 7,
  Double: 8,
  Guid: 9,
  Int16: 10,
  Int32: 11,
  Int64: 12,
  Object: 13,
  SByte: 14,
  Single: 15,
  String: 16,
  Time: 17,
  UInt16: 18,
  UInt32: 19,
  UInt64: 20,
  VarNumeric: 21,
  AnsiStringFixedLength: 22,
  StringFixedLength: 23,
  Xml: 25,
  DateTime2: 26,
  DateTimeOffset: 27,
});

/** System.Data.ParameterDirection values. */
export const Direction = Object.freeze({ Input: 1, Output: 2, InputOutput: 3, ReturnValue: 6 });

/** System.Data.IsolationLevel values. */
export const IsolationLevel = Object.freeze({
  Unspecified: -1,
  Chaos: 16,
  ReadUncommitted: 256,
  ReadCommitted: 4096,
  RepeatableRead: 65536,
  Serializable: 1048576,
  Snapshot: 16777216,
});

/** System.Data.CommandBehavior flags. */
export const CommandBehavior = Object.freeze({
  Default: 0,
  SingleResult: 1,
  SchemaOnly: 2,
  KeyInfo: 4,
  SingleRow: 8,
  SequentialAccess: 16,
  CloseConnection: 32,
});

/** System.Data.CommandType values. */
export const CommandType = Object.freeze({ Text: 1, StoredProcedure: 4, TableDirect: 512 });
