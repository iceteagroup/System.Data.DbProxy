// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Hooks into node-oracledb (thin mode) so that DbProxy can reproduce ODP.NET exactly.
//
// node-oracledb turns DATE/TIMESTAMP values into JavaScript Dates (milliseconds, no time zone offset), converts NUMBER
// columns to JavaScript numbers, drops the precision of INTERVAL columns and binds numbers and dates through
// JavaScript numbers and Dates. The hooks below keep what ODP.NET sees:
// - the exact bytes of every decoded DATE/TIMESTAMP value (Date[RAW]),
// - the exact text of NUMBER columns for queries whose fetchTypeHandler carries the EXACT symbol,
// - the precision and scale of every column of a describe (metadata[PRECISION], metadata[SCALE]),
// - binds of ExactNumber (number text) and ExactDate (date parts with 100 ns fractions and a time zone offset).
// Other users of the same node-oracledb copy in the process are unaffected: the hooks only act on values and
// handlers that DbProxy creates.

import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);

export const RAW = Symbol.for('dbproxy.oracle.raw');
export const EXACT = Symbol.for('dbproxy.oracle.exact');
export const PRECISION = Symbol.for('dbproxy.oracle.precision');
export const SCALE = Symbol.for('dbproxy.oracle.scale');
export const DESCRIBE = Symbol.for('dbproxy.oracle.describe');

/** A NUMBER bind given as its exact decimal text. */
export class ExactNumber {
  constructor(text) {
    this.text = text;
  }

  toString() {
    return this.text;
  }
}

/**
 * A DATE / TIMESTAMP / TIMESTAMP WITH TIME ZONE bind given by its parts (local date and time, nanoseconds and, for
 * TIMESTAMP WITH TIME ZONE, the offset in minutes). It is a Date (holding the same instant to the millisecond) so
 * that node-oracledb's type checks accept it.
 */
export class ExactDate extends Date {
  constructor(parts) {
    const { year, month, day, hour = 0, minute = 0, second = 0, nanos = 0, offsetMinutes = 0 } = parts;
    const d = new Date(0);
    d.setUTCFullYear(year, month - 1, day);
    d.setUTCHours(hour, minute, second, Math.floor(nanos / 1e6));
    super(d.getTime() - offsetMinutes * 60000);
    this.parts = { year, month, day, hour, minute, second, nanos, offsetMinutes };
  }
}

let installed = false;

export function installOracleHooks() {
  if (installed) return;
  installed = true;
  const { BaseBuffer } = require('oracledb/lib/impl/datahandlers/buffer.js');
  const types = require('oracledb/lib/types.js');
  const transformer = require('oracledb/lib/transformer.js');
  const ResultSetImpl = require('oracledb/lib/impl/resultset.js');
  const Message = require('oracledb/lib/thin/protocol/messages/base.js');

  // exact bytes of DATE / TIMESTAMP values
  const parseOracleDate = BaseBuffer.prototype.parseOracleDate;
  BaseBuffer.prototype.parseOracleDate = function dbproxyParseOracleDate(buf, useLocalTime, useDbTz) {
    let d;
    try {
      d = parseOracleDate.call(this, buf, useLocalTime, useDbTz);
    } catch {
      // years node-oracledb refuses (region-based TIMESTAMP WITH LOCAL TIME ZONE databases...): raw bytes only
      d = new Date(0);
    }
    d[RAW] = Buffer.from(buf);
    return d;
  };

  // precision and scale of every column (node-oracledb keeps them for NUMBER and TIMESTAMP only)
  const processColumnInfo = Message.prototype.processColumnInfo;
  Message.prototype.processColumnInfo = function dbproxyProcessColumnInfo(buf, columnNum) {
    const readInt8 = buf.readInt8;
    const readUB4 = buf.readUB4;
    const skipUB1 = buf.skipUB1;
    const seen = [];
    const ub4 = [];
    let flags = null;
    buf.readInt8 = function dbproxyReadInt8() {
      const v = readInt8.call(this);
      if (seen.length < 2) seen.push(v);
      return v;
    };
    buf.readUB4 = function dbproxyReadUB4() {
      const v = readUB4.call(this);
      ub4.push(v);
      return v;
    };
    buf.skipUB1 = function dbproxySkipUB1() {
      if (flags === null) {
        flags = this.readUInt8();
        return;
      }
      skipUB1.call(this);
    };
    let result;
    try {
      result = processColumnInfo.call(this, buf, columnNum);
    } finally {
      buf.readInt8 = readInt8;
      buf.readUB4 = readUB4;
      buf.skipUB1 = skipUB1;
    }
    // readUB4 order: max size, OID length, size, name/schema/type name lengths, UDS flags
    result.fetchInfo[PRECISION] = seen[0];
    result.fetchInfo[SCALE] = seen[1];
    result.fetchInfo[DESCRIBE] = { flags, maxSize: ub4[0], size: ub4[2], udsFlags: ub4[6] };
    return result;
  };

  // exact NUMBER text for DbProxy's queries (node-oracledb fetches it as text, then converts it to a number)
  const determineFetchType = ResultSetImpl.prototype._determineFetchType;
  ResultSetImpl.prototype._determineFetchType = function dbproxyDetermineFetchType(metadata, options, rowsetMetaData) {
    determineFetchType.call(this, metadata, options, rowsetMetaData);
    if (options.fetchTypeHandler?.[EXACT] && metadata.dbType === types.DB_TYPE_NUMBER && metadata.fetchType === types.DB_TYPE_NUMBER) {
      delete metadata.converter;
    }
    if (options.fetchTypeHandler?.[EXACT] && metadata.dbType === types.DB_TYPE_JSON) {
      // the OSON image is kept as it is decoded (an object); DbProxy serializes it
      delete metadata.converter;
    }
  };

  // ExactNumber binds pass node-oracledb's checks as they are (encoded through toString())
  const transformValueIn = transformer.transformValueIn;
  transformer.transformValueIn = function dbproxyTransformValueIn(info, value, options) {
    if (value instanceof ExactNumber) {
      if (info.type === undefined) info.type = types.DB_TYPE_NUMBER;
      return value;
    }
    return transformValueIn.call(this, info, value, options);
  };

  // ExactDate binds: all digits of the fraction and the time zone offset
  const writeOracleDate = BaseBuffer.prototype.writeOracleDate;
  BaseBuffer.prototype.writeOracleDate = function dbproxyWriteOracleDate(date, type, writeLength = true) {
    if (!(date instanceof ExactDate)) return writeOracleDate.call(this, date, type, writeLength);
    const p = date.parts;
    // like node-oracledb, a TIMESTAMP without fraction travels in the 7-byte form (the 11-byte form with a zero
    // fraction does not compare equal to stored values)
    const length = type === types.DB_TYPE_DATE || (p.nanos === 0 && type !== types.DB_TYPE_TIMESTAMP_TZ) ? 7 : type === types.DB_TYPE_TIMESTAMP_TZ ? 13 : 11;
    let { year, month, day, hour, minute, second } = p;
    if (type === types.DB_TYPE_TIMESTAMP_TZ && p.offsetMinutes) {
      // TIMESTAMP WITH TIME ZONE travels in UTC followed by the offset
      const utc = new Date(date.getTime());
      year = utc.getUTCFullYear();
      month = utc.getUTCMonth() + 1;
      day = utc.getUTCDate();
      hour = utc.getUTCHours();
      minute = utc.getUTCMinutes();
      second = utc.getUTCSeconds();
    }
    if (writeLength) this.writeUInt8(length);
    const pos = this.reserveBytes(length);
    this.buf[pos] = Math.trunc(year / 100) + 100;
    this.buf[pos + 1] = (year % 100) + 100;
    this.buf[pos + 2] = month;
    this.buf[pos + 3] = day;
    this.buf[pos + 4] = hour + 1;
    this.buf[pos + 5] = minute + 1;
    this.buf[pos + 6] = second + 1;
    if (length > 7) {
      this.buf.writeInt32BE(p.nanos, pos + 7);
      if (length > 11) {
        const off = p.offsetMinutes;
        const sign = off < 0 ? -1 : 1;
        this.buf[pos + 11] = 20 + sign * Math.floor(Math.abs(off) / 60);
        this.buf[pos + 12] = 60 + sign * (Math.abs(off) % 60);
      }
    }
  };
}
