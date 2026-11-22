// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Binary encoding of the DbProxy protocol (docs/PROTOCOL.md section 4).
// WireWriter / WireReader mirror client/dotnet/src/DbProxy.Client/Protocol/WireWriter.cs and WireReader.cs.

import { Tag } from './constants.js';
import { bigIntToBytes, bytesToBigInt, NULL, TRUE, FALSE } from './values.js';

export class WireFormatError extends Error {
  constructor(message) {
    super(message);
    this.name = 'WireFormatError';
  }
}

const MAX_U64 = (1n << 64n) - 1n;

export class WireWriter {
  constructor(initialCapacity = 512) {
    this.buf = Buffer.allocUnsafe(Math.max(16, initialCapacity));
    this.pos = 0;
  }

  get length() {
    return this.pos;
  }

  /** The written bytes (a view; copy if the writer is reused). */
  toBuffer() {
    return this.buf.subarray(0, this.pos);
  }

  reset() {
    this.pos = 0;
  }

  truncate(length) {
    this.pos = Math.min(this.pos, Math.max(0, length));
  }

  ensure(count) {
    if (this.pos + count > this.buf.length) {
      const next = Buffer.allocUnsafe(Math.max(this.buf.length * 2, this.pos + count));
      this.buf.copy(next, 0, 0, this.pos);
      this.buf = next;
    }
  }

  // ------------------------------------------------------------ primitives

  rawByte(b) {
    this.ensure(1);
    this.buf[this.pos++] = b & 0xff;
  }

  tag(t) {
    this.rawByte(t);
  }

  /** Unsigned LEB128 (number or bigint). */
  varint(value) {
    if (typeof value === 'bigint') {
      if (value < 0n || value > MAX_U64) throw new RangeError('varint out of range');
      this.ensure(10);
      while (value >= 0x80n) {
        this.buf[this.pos++] = Number(value & 0x7fn) | 0x80;
        value >>= 7n;
      }
      this.buf[this.pos++] = Number(value);
      return;
    }
    if (!Number.isInteger(value) || value < 0) throw new RangeError('varint out of range: ' + value);
    if (value > Number.MAX_SAFE_INTEGER) return this.varint(BigInt(value));
    this.ensure(10);
    while (value >= 0x80) {
      this.buf[this.pos++] = (value % 0x80) | 0x80;
      value = Math.floor(value / 0x80);
    }
    this.buf[this.pos++] = value;
  }

  zigzag(value) {
    const v = BigInt(value);
    this.varint(BigInt.asUintN(64, (v << 1n) ^ (v >> 63n)));
  }

  rawInt16(v) {
    this.ensure(2);
    this.buf.writeInt16LE(v, this.pos);
    this.pos += 2;
  }

  rawUInt16(v) {
    this.ensure(2);
    this.buf.writeUInt16LE(v, this.pos);
    this.pos += 2;
  }

  rawInt32(v) {
    this.ensure(4);
    this.buf.writeInt32LE(v, this.pos);
    this.pos += 4;
  }

  rawUInt32(v) {
    this.ensure(4);
    this.buf.writeUInt32LE(v >>> 0, this.pos);
    this.pos += 4;
  }

  rawInt64(v) {
    this.ensure(8);
    this.buf.writeBigInt64LE(BigInt(v), this.pos);
    this.pos += 8;
  }

  rawUInt64(v) {
    this.ensure(8);
    this.buf.writeBigUInt64LE(BigInt(v), this.pos);
    this.pos += 8;
  }

  rawSingle(v) {
    this.ensure(4);
    this.buf.writeFloatLE(v, this.pos);
    this.pos += 4;
  }

  rawDouble(v) {
    this.ensure(8);
    this.buf.writeDoubleLE(v, this.pos);
    this.pos += 8;
  }

  rawBytes(bytes) {
    this.ensure(bytes.length);
    if (Buffer.isBuffer(bytes)) bytes.copy(this.buf, this.pos);
    else this.buf.set(bytes, this.pos);
    this.pos += bytes.length;
  }

  bytesPayload(bytes) {
    this.varint(bytes.length);
    this.rawBytes(bytes);
  }

  /** UTF-8 with length prefix. Unpaired surrogates become U+FFFD (Node's encoder does this). */
  utf8Payload(str) {
    const max = str.length * 3;
    if (max < 128) {
      // length fits one varint byte: write in place
      this.ensure(1 + max);
      const n = this.buf.write(str, this.pos + 1, 'utf8');
      this.buf[this.pos] = n;
      this.pos += 1 + n;
      return;
    }
    const n = Buffer.byteLength(str, 'utf8');
    this.varint(n);
    this.ensure(n);
    this.buf.write(str, this.pos, n, 'utf8');
    this.pos += n;
  }

  reserveUInt32() {
    const p = this.pos;
    this.ensure(4);
    this.pos += 4;
    return p;
  }

  patchUInt32(position, value) {
    this.buf.writeUInt32LE(value >>> 0, position);
  }

  // ------------------------------------------------------------ tagged values

  writeNull() {
    this.rawByte(Tag.Null);
  }

  writeBool(b) {
    this.rawByte(b ? Tag.True : Tag.False);
  }

  writeInt32(v) {
    this.rawByte(Tag.Int32);
    this.rawInt32(v);
  }

  writeInt64(v) {
    this.rawByte(Tag.Int64);
    this.rawInt64(v);
  }

  writeDouble(v) {
    this.rawByte(Tag.Double);
    this.rawDouble(v);
  }

  writeString(s) {
    this.rawByte(Tag.String);
    this.utf8Payload(s);
  }

  writeBinary(b) {
    this.rawByte(Tag.Binary);
    this.bytesPayload(b);
  }

  /** Decimal: zigzag scale, two's-complement big-endian unscaled bytes. */
  writeDecimal(unscaled, scale) {
    this.rawByte(Tag.Decimal);
    this.zigzag(scale);
    this.bytesPayload(bigIntToBytes(unscaled));
  }

  writeDateTime(ticks, kind = 0) {
    this.rawByte(Tag.DateTime);
    this.rawInt64(ticks);
    this.rawByte(kind);
  }

  writeGuid(bytes) {
    this.rawByte(Tag.Guid);
    this.rawBytes(bytes);
  }

  writeValueError(kind, message) {
    this.rawByte(Tag.ValueError);
    this.rawByte(kind);
    this.utf8Payload(message);
  }

  writeTypeRef(name) {
    if (name == null) {
      this.writeNull();
      return;
    }
    this.rawByte(Tag.TypeRef);
    this.utf8Payload(name);
  }

  /** Writes a typed value ({ t, v, ... }); undefined/null are written as Null. */
  writeValue(tv) {
    if (tv == null) {
      this.rawByte(Tag.Null);
      return;
    }
    switch (tv.t) {
      case Tag.Null:
      case Tag.True:
      case Tag.False:
        this.rawByte(tv.t);
        return;
      case Tag.Byte:
        this.rawByte(Tag.Byte);
        this.rawByte(tv.v);
        return;
      case Tag.SByte:
        this.rawByte(Tag.SByte);
        this.rawByte(tv.v & 0xff);
        return;
      case Tag.Int16:
        this.rawByte(Tag.Int16);
        this.rawInt16(tv.v);
        return;
      case Tag.UInt16:
        this.rawByte(Tag.UInt16);
        this.rawUInt16(tv.v);
        return;
      case Tag.Char:
        this.rawByte(Tag.Char);
        this.rawUInt16(tv.v);
        return;
      case Tag.Int32:
        this.rawByte(Tag.Int32);
        this.rawInt32(tv.v);
        return;
      case Tag.UInt32:
        this.rawByte(Tag.UInt32);
        this.rawUInt32(tv.v);
        return;
      case Tag.Int64:
        this.rawByte(Tag.Int64);
        this.rawInt64(tv.v);
        return;
      case Tag.UInt64:
        this.rawByte(Tag.UInt64);
        this.rawUInt64(tv.v);
        return;
      case Tag.Single:
        this.rawByte(Tag.Single);
        this.rawSingle(tv.v);
        return;
      case Tag.Double:
        this.rawByte(Tag.Double);
        this.rawDouble(tv.v);
        return;
      case Tag.Decimal:
        this.writeDecimal(tv.v, tv.scale);
        return;
      case Tag.DecimalSpecial:
        this.rawByte(Tag.DecimalSpecial);
        this.rawByte(tv.v);
        return;
      case Tag.String:
        this.writeString(tv.v);
        return;
      case Tag.Guid:
        this.writeGuid(tv.v);
        return;
      case Tag.Binary:
        this.writeBinary(tv.v);
        return;
      case Tag.DateTime:
        this.writeDateTime(tv.v, tv.kind ?? 0);
        return;
      case Tag.DateTimeOffset:
        this.rawByte(Tag.DateTimeOffset);
        this.rawInt64(tv.v);
        this.rawInt16(tv.offset);
        return;
      case Tag.TimeSpan:
        this.rawByte(Tag.TimeSpan);
        this.rawInt64(tv.v);
        return;
      case Tag.DateOnly:
        this.rawByte(Tag.DateOnly);
        this.rawInt32(tv.v);
        return;
      case Tag.TimeOnly:
        this.rawByte(Tag.TimeOnly);
        this.rawInt64(tv.v);
        return;
      case Tag.Array: {
        this.rawByte(Tag.Array);
        this.rawByte(tv.elementTag);
        this.rawByte(tv.nullable ? 1 : 0);
        this.rawByte(tv.lengths.length);
        for (const l of tv.lengths) this.varint(l);
        for (const e of tv.v) this.writeValue(e);
        return;
      }
      case Tag.ValueError:
        this.writeValueError(tv.kind, tv.v);
        return;
      case Tag.TypeRef:
        this.writeTypeRef(tv.v);
        return;
      default:
        throw new Error('Cannot write value with tag ' + tv.t);
    }
  }

  // ------------------------------------------------------------ envelopes

  beginStruct() {
    this.rawByte(Tag.Struct);
  }

  endStruct() {
    this.rawByte(0);
  }

  field(id) {
    this.varint(id);
  }

  beginList(count) {
    this.rawByte(Tag.List);
    this.varint(count);
  }

  fieldInt32(id, v) {
    this.field(id);
    this.writeInt32(v);
  }

  fieldBool(id, v) {
    this.field(id);
    this.writeBool(v);
  }

  fieldBinary(id, v) {
    this.field(id);
    this.writeBinary(v);
  }

  /** Writes nothing when the value is null/undefined. */
  fieldString(id, v) {
    if (v == null) return;
    this.field(id);
    this.writeString(v);
  }

  fieldValue(id, tv) {
    this.field(id);
    this.writeValue(tv);
  }

  fieldStringList(id, values) {
    this.field(id);
    this.beginList(values.length);
    for (const v of values) this.writeString(v);
  }

  /**
   * Writes a Table (PROTOCOL.md 4.5).
   * @param {{name: string, columns: Array<{name: string, type: string}>, rows: Array<Array<object>>}} table
   */
  writeTable(table) {
    this.rawByte(Tag.Table);
    this.utf8Payload(table.name ?? '');
    this.varint(table.columns.length);
    for (const c of table.columns) {
      this.utf8Payload(c.name);
      this.utf8Payload(c.type);
    }
    this.varint(table.rows.length);
    for (const row of table.rows) {
      for (let i = 0; i < table.columns.length; i++) this.writeValue(row[i]);
    }
  }
}

// ---------------------------------------------------------------- reader

/** A decoded Struct: field id → decoded value. */
export class WireStruct {
  constructor() {
    this.fields = new Map();
  }

  add(id, value) {
    if (this.fields.has(id)) throw new WireFormatError(`Field ${id} repeated.`);
    this.fields.set(id, value);
  }

  has(id) {
    return this.fields.has(id);
  }

  get(id) {
    return this.fields.get(id);
  }

  getInt32(id, def = 0) {
    const v = this.fields.get(id);
    return v && v.t === Tag.Int32 ? v.v : def;
  }

  /** An Int64 field as a bigint (Int32 values are accepted too); def when absent. */
  getInt64(id, def = 0n) {
    const v = this.fields.get(id);
    if (v && v.t === Tag.Int64) return BigInt(v.v);
    if (v && v.t === Tag.Int32) return BigInt(v.v);
    return def;
  }

  getBool(id, def = false) {
    const v = this.fields.get(id);
    if (v && v.t === Tag.True) return true;
    if (v && v.t === Tag.False) return false;
    return def;
  }

  getString(id) {
    const v = this.fields.get(id);
    return v && v.t === Tag.String ? v.v : null;
  }

  getBinary(id) {
    const v = this.fields.get(id);
    return v && v.t === Tag.Binary ? v.v : null;
  }

  getList(id) {
    const v = this.fields.get(id);
    return Array.isArray(v) ? v : null;
  }

  getStruct(id) {
    const v = this.fields.get(id);
    return v instanceof WireStruct ? v : null;
  }
}

export class WireReader {
  constructor(buf, offset = 0, end = buf.length) {
    this.buf = buf;
    this.pos = offset;
    this.end = end;
    this.depth = 0;
  }

  get atEnd() {
    return this.pos >= this.end;
  }

  need(n) {
    if (n < 0 || this.pos + n > this.end) throw new WireFormatError('Unexpected end of DbProxy message.');
  }

  rawByte() {
    this.need(1);
    return this.buf[this.pos++];
  }

  varint() {
    let result = 0n;
    let shift = 0n;
    for (;;) {
      const b = this.rawByte();
      if (shift === 63n && b > 1) throw new WireFormatError('Varint overflow.');
      result |= BigInt(b & 0x7f) << shift;
      if ((b & 0x80) === 0) return result;
      shift += 7n;
      if (shift > 63n) throw new WireFormatError('Varint too long.');
    }
  }

  /** Varint that must fit a non-negative int32 (lengths, counts, ids). */
  length() {
    // fast path
    const start = this.pos;
    if (start < this.end && this.buf[start] < 0x80) {
      this.pos++;
      return this.buf[start];
    }
    const v = this.varint();
    if (v > 0x7fffffffn) throw new WireFormatError('Length too large.');
    return Number(v);
  }

  zigzag() {
    const v = this.varint();
    return BigInt.asIntN(64, (v >> 1n) ^ -(v & 1n));
  }

  take(n) {
    this.need(n);
    const s = this.buf.subarray(this.pos, this.pos + n);
    this.pos += n;
    return s;
  }

  readValue() {
    return this.readValueAfterTag(this.rawByte());
  }

  readValueAfterTag(tag) {
    const b = this.buf;
    switch (tag) {
      case Tag.Null:
        return NULL;
      case Tag.False:
        return FALSE;
      case Tag.True:
        return TRUE;
      case Tag.Byte:
        return { t: tag, v: this.rawByte() };
      case Tag.SByte: {
        const v = this.rawByte();
        return { t: tag, v: v > 127 ? v - 256 : v };
      }
      case Tag.Int16:
        this.need(2);
        this.pos += 2;
        return { t: tag, v: b.readInt16LE(this.pos - 2) };
      case Tag.UInt16:
      case Tag.Char:
        this.need(2);
        this.pos += 2;
        return { t: tag, v: b.readUInt16LE(this.pos - 2) };
      case Tag.Int32:
        this.need(4);
        this.pos += 4;
        return { t: tag, v: b.readInt32LE(this.pos - 4) };
      case Tag.UInt32:
        this.need(4);
        this.pos += 4;
        return { t: tag, v: b.readUInt32LE(this.pos - 4) };
      case Tag.Int64:
        this.need(8);
        this.pos += 8;
        return { t: tag, v: b.readBigInt64LE(this.pos - 8) };
      case Tag.UInt64:
        this.need(8);
        this.pos += 8;
        return { t: tag, v: b.readBigUInt64LE(this.pos - 8) };
      case Tag.Single:
        this.need(4);
        this.pos += 4;
        return { t: tag, v: b.readFloatLE(this.pos - 4) };
      case Tag.Double:
        this.need(8);
        this.pos += 8;
        return { t: tag, v: b.readDoubleLE(this.pos - 8) };
      case Tag.Decimal: {
        const scale = this.zigzag();
        if (scale < -2147483648n || scale > 2147483647n) throw new WireFormatError('Decimal scale out of range.');
        const n = this.length();
        const bytes = this.take(n);
        return { t: tag, v: bytesToBigInt(bytes), scale: Number(scale) };
      }
      case Tag.DecimalSpecial: {
        const k = this.rawByte();
        if (k > 2) throw new WireFormatError('Invalid DecimalSpecial kind ' + k);
        return { t: tag, v: k };
      }
      case Tag.String:
      case Tag.TypeRef: {
        const n = this.length();
        return { t: tag, v: this.take(n).toString('utf8') };
      }
      case Tag.Guid:
        return { t: tag, v: Buffer.from(this.take(16)) };
      case Tag.Binary: {
        const n = this.length();
        return { t: tag, v: Buffer.from(this.take(n)) };
      }
      case Tag.DateTime: {
        this.need(9);
        const ticks = b.readBigInt64LE(this.pos);
        const kind = b[this.pos + 8];
        this.pos += 9;
        if (kind > 2) throw new WireFormatError('Invalid DateTime kind ' + kind);
        return { t: tag, v: ticks, kind };
      }
      case Tag.DateTimeOffset: {
        this.need(10);
        const ticks = b.readBigInt64LE(this.pos);
        const offset = b.readInt16LE(this.pos + 8);
        this.pos += 10;
        return { t: tag, v: ticks, offset };
      }
      case Tag.TimeSpan:
      case Tag.TimeOnly:
        this.need(8);
        this.pos += 8;
        return { t: tag, v: b.readBigInt64LE(this.pos - 8) };
      case Tag.DateOnly:
        this.need(4);
        this.pos += 4;
        return { t: tag, v: b.readInt32LE(this.pos - 4) };
      case Tag.Array: {
        const elementTag = this.rawByte();
        const flags = this.rawByte();
        const rank = this.rawByte();
        if (rank === 0 || rank > 3) throw new WireFormatError('Unsupported array rank ' + rank);
        const lengths = [];
        let total = 1;
        for (let d = 0; d < rank; d++) {
          const l = this.length();
          lengths.push(l);
          total *= l;
        }
        if (total > this.end - this.pos) throw new WireFormatError('Array longer than message.');
        const elements = new Array(total);
        for (let i = 0; i < total; i++) elements[i] = this.readValue();
        return { t: tag, v: elements, elementTag, lengths, nullable: (flags & 1) !== 0 };
      }
      case Tag.ValueError: {
        const kind = this.rawByte();
        const n = this.length();
        return { t: tag, kind, v: this.take(n).toString('utf8') };
      }
      case Tag.List: {
        const count = this.length();
        if (count > this.end - this.pos) throw new WireFormatError('List longer than message.');
        this.enter();
        const list = new Array(count);
        for (let i = 0; i < count; i++) list[i] = this.readValue();
        this.depth--;
        return list;
      }
      case Tag.Struct:
        return this.readStructPayload();
      case Tag.RowBlock:
        return this.readRowBlockPayload();
      case Tag.Table:
        return this.readTablePayload();
      default:
        throw new WireFormatError(`Unknown DbProxy value tag 0x${tag.toString(16).padStart(2, '0').toUpperCase()}.`);
    }
  }

  enter() {
    if (++this.depth > 64) throw new WireFormatError('DbProxy message nested too deeply.');
  }

  readStruct() {
    const tag = this.rawByte();
    if (tag !== Tag.Struct) throw new WireFormatError('Expected a DbProxy Struct.');
    return this.readStructPayload();
  }

  readStructPayload() {
    this.enter();
    const s = new WireStruct();
    for (;;) {
      const id = this.varint();
      if (id === 0n) break;
      if (id > 0x7fffffffn) throw new WireFormatError('Field id too large.');
      s.add(Number(id), this.readValue());
    }
    this.depth--;
    return s;
  }

  readRowBlockPayload() {
    const columns = this.length();
    this.need(4);
    const rows = this.buf.readUInt32LE(this.pos);
    this.pos += 4;
    const out = [];
    for (let r = 0; r < rows; r++) {
      const row = new Array(columns);
      for (let c = 0; c < columns; c++) row[c] = this.readValue();
      out.push(row);
    }
    return { rowBlock: true, columns, rows: out };
  }

  readTablePayload() {
    const name = this.take(this.length()).toString('utf8');
    const ncols = this.length();
    const columns = [];
    for (let i = 0; i < ncols; i++) {
      const cn = this.take(this.length()).toString('utf8');
      const ct = this.take(this.length()).toString('utf8');
      columns.push({ name: cn, type: ct });
    }
    const nrows = this.length();
    const rows = [];
    for (let r = 0; r < nrows; r++) {
      const row = new Array(ncols);
      for (let c = 0; c < ncols; c++) row[c] = this.readValue();
      rows.push(row);
    }
    return { table: true, name, columns, rows };
  }
}

/** Decodes one request/response body; it must be exactly one Struct. */
export function decodeBody(buf) {
  const r = new WireReader(buf);
  const s = r.readStruct();
  if (!r.atEnd) throw new WireFormatError('Trailing data after the DbProxy Struct.');
  return s;
}
