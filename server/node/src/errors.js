// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Errors as the protocol carries them (docs/PROTOCOL.md section 8).
//
// Providers raise ClientError with the fields of the exception the reference .NET driver would have thrown
// (message, CLR exception type, ErrorCode/HResult, SqlState, Number, ...). Protocol-level failures use the
// subclasses below; hooks refuse operations with DbProxyRejectedError (kind = rejected). Any other error is a
// failure of the service itself: it is logged and reported with kind = server, its message and its type (or a
// generic message only, with hideServerErrorDetails). Stack traces are never sent.

import { ErrorKinds, F } from './protocol/constants.js';
import { V } from './protocol/values.js';

/** HResult of System.Data.Common.DbException without a provider-specific code (E_FAIL). */
export const E_FAIL = -2147467259;

/**
 * An error to report to the client.
 * info: { kind, message, exceptionType?, errorCode?, sqlState?, number?, state?, class?, server?, procedure?,
 *         lineNumber?, isTransient?, errors?: info[], properties?: Array<[string, typedValue]> }
 */
export class ClientError extends Error {
  constructor(info) {
    super(info.message);
    this.name = 'ClientError';
    this.info = info;
  }

  get kind() {
    return this.info.kind;
  }
}

export class SessionError extends ClientError {
  constructor() {
    super({ kind: ErrorKinds.Session, message: 'The DbProxy session does not exist or has expired.' });
  }
}

export class TargetError extends ClientError {
  constructor(message) {
    super({ kind: ErrorKinds.Target, message });
  }
}

export class LimitError extends ClientError {
  constructor(message, httpStatus = 200) {
    super({ kind: ErrorKinds.Limit, message });
    this.httpStatus = httpStatus;
  }
}

export class ProtocolError extends ClientError {
  constructor(message) {
    super({ kind: ErrorKinds.Protocol, message });
  }
}

/**
 * The exception a hook uses (directly or through ctx.reject) to refuse an operation. The client receives a
 * DbProxyException with Kind == "rejected", this message, Number and SqlState (docs/HOOKS.md).
 */
export class DbProxyRejectedError extends Error {
  constructor(message, number = 0, sqlState = null) {
    super(message);
    this.name = 'DbProxyRejectedError';
    this.number = Number.isInteger(number) ? number | 0 : 0;
    this.sqlState = sqlState ?? null;
  }
}

/** A DbException of the reference driver. */
export function dbError(info) {
  return new ClientError({ kind: ErrorKinds.Database, errorCode: E_FAIL, ...info });
}

/** A BCL exception of the reference driver (InvalidOperationException, ArgumentException, ...). */
export function exceptionError(type, message) {
  return new ClientError({ kind: ErrorKinds.Exception, exceptionType: type, message });
}

export const invalidOperation = (m) => exceptionError('System.InvalidOperationException', m);
export const argumentError = (m) => exceptionError('System.ArgumentException', m);
export const argumentOutOfRange = (m) => exceptionError('System.ArgumentOutOfRangeException', m);
export const notSupported = (m) => exceptionError('System.NotSupportedException', m);
export const invalidCast = (m) => exceptionError('System.InvalidCastException', m);
export const indexOutOfRange = (m) => exceptionError('System.IndexOutOfRangeException', m);
export const formatError = (m) => exceptionError('System.FormatException', m);
export const overflowError = (m) => exceptionError('System.OverflowException', m);
export const operationCanceled = (m = 'The operation was canceled.') => exceptionError('System.OperationCanceledException', m);

/** Cancellation through cancellation-token semantics (cancel mode 2). */
export function canceledError(message = 'The operation was canceled.') {
  return new ClientError({ kind: ErrorKinds.Canceled, message });
}

export const GENERIC_SERVER_MESSAGE = 'The DbProxy service failed to process the request. Details are in the service log.';

/** HTTP status for an error that ended a request (PROTOCOL.md 3.2). */
export function httpStatusOf(err) {
  if (err instanceof LimitError) return err.httpStatus;
  if (err instanceof ProtocolError) return 400;
  if (err instanceof ClientError || err instanceof DbProxyRejectedError) return 200;
  if (err && err.name === 'WireFormatError') return 400;
  return 500;
}

/** True when the error is one the server should log as unexpected. */
export function isUnexpected(err) {
  return !(err instanceof ClientError) && !(err instanceof DbProxyRejectedError) && !(err && err.name === 'WireFormatError');
}

/** The .NET-style type name reported for a JavaScript error (kind = server). */
export function errorTypeName(err) {
  if (err instanceof Error) {
    if (err.name && err.name !== 'Error') return err.name;
    return err.constructor?.name || 'Error';
  }
  return err?.constructor?.name ?? typeof err;
}

/** The Error Struct fields of any thrown value. */
export function errorInfo(err, { hideServerDetails = false } = {}) {
  if (err instanceof ClientError) return err.info;
  if (err instanceof DbProxyRejectedError) {
    return { kind: ErrorKinds.Rejected, message: err.message, number: err.number !== 0 ? err.number : undefined, sqlState: err.sqlState ?? undefined };
  }
  if (err && err.name === 'WireFormatError') return { kind: ErrorKinds.Protocol, message: 'Malformed DbProxy request: ' + err.message };
  if (hideServerDetails) return { kind: ErrorKinds.Server, message: GENERIC_SERVER_MESSAGE };
  let message;
  try {
    message = err instanceof Error ? err.message : String(err);
  } catch {
    message = GENERIC_SERVER_MESSAGE;
  }
  return { kind: ErrorKinds.Server, message, exceptionType: errorTypeName(err) };
}

export function writeError(w, err, options) {
  w.field(F.Error);
  writeErrorStruct(w, err, options);
}

export function writeErrorStruct(w, err, options) {
  writeInfo(w, errorInfo(err, options), true);
}

/** Writes an Error Struct (also used for notices and the entries of `errors`). */
export function writeInfo(w, info, top = true) {
  w.beginStruct();
  w.fieldString(F.ErrKind, info.kind);
  w.fieldString(F.ErrMessage, info.message ?? '');
  w.fieldString(F.ErrExceptionType, info.exceptionType);
  if (info.errorCode != null) w.fieldInt32(F.ErrErrorCode, info.errorCode);
  w.fieldString(F.ErrSqlState, info.sqlState);
  if (info.number != null) w.fieldInt32(F.ErrNumber, info.number);
  if (info.state != null) w.fieldInt32(F.ErrState, info.state);
  if (info.class != null) w.fieldInt32(F.ErrClass, info.class);
  w.fieldString(F.ErrServer, info.server);
  w.fieldString(F.ErrProcedure, info.procedure);
  if (info.lineNumber != null) w.fieldInt32(F.ErrLineNumber, info.lineNumber);
  if (top && info.isTransient) w.fieldBool(F.ErrIsTransient, true);
  if (top && info.errors && info.errors.length > 0) {
    w.field(F.ErrErrors);
    w.beginList(info.errors.length);
    for (const e of info.errors) writeInfo(w, e, false);
  }
  if (info.properties && info.properties.length > 0) {
    w.field(F.ErrProperties);
    w.beginList(info.properties.length);
    for (const [name, value] of info.properties) {
      w.beginStruct();
      w.fieldString(F.KvKey, name);
      w.fieldValue(F.KvValue, typeof value === 'string' ? V.string(value) : typeof value === 'number' ? V.int32(value) : value);
      w.endStruct();
    }
  }
  w.endStruct();
}
