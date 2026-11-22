// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Wire codec (docs/PROTOCOL.md section 4): round trips and exact byte layouts.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { WireWriter, WireReader, decodeBody, WireFormatError } from '../src/protocol/wire.js';
import { Tag } from '../src/protocol/constants.js';
import {
  V, NULL, bigIntToBytes, bytesToBigInt, parseDecimal, formatDecimal, guidFromString, guidToString, guidToDotnetBytes,
  guidFromDotnetBytes, dayNumber, fromDayNumber, toSystemDecimal,
} from '../src/protocol/values.js';

const bytes = (w) => Buffer.from(w.toBuffer());
const encode = (tv) => {
  const w = new WireWriter(16);
  w.writeValue(tv);
  return bytes(w);
};
const decode = (buf) => {
  const r = new WireReader(buf);
  const v = r.readValue();
  assert.ok(r.atEnd, 'trailing bytes');
  return v;
};
const roundTrip = (tv) => decode(encode(tv));

test('varint: LEB128 boundaries for numbers and bigints', () => {
  const cases = [
    [0, [0x00]],
    [1, [0x01]],
    [127, [0x7f]],
    [128, [0x80, 0x01]],
    [300, [0xac, 0x02]],
    [16383, [0xff, 0x7f]],
    [16384, [0x80, 0x80, 0x01]],
    [2 ** 32, [0x80, 0x80, 0x80, 0x80, 0x10]],
  ];
  for (const [n, expected] of cases) {
    const w = new WireWriter(4);
    w.varint(n);
    assert.deepEqual([...bytes(w)], expected, `varint(${n})`);
    const r = new WireReader(bytes(w));
    assert.equal(Number(r.varint()), n);
  }
  const w = new WireWriter(4);
  w.varint((1n << 64n) - 1n);
  assert.deepEqual([...bytes(w)], [0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x01]);
  assert.equal(BigInt(new WireReader(bytes(w)).varint()), (1n << 64n) - 1n);
  assert.throws(() => new WireWriter(4).varint(-1), RangeError);
  assert.throws(() => new WireWriter(4).varint(1n << 64n), RangeError);
});

test('varint: overlong encodings are rejected', () => {
  const r = new WireReader(Buffer.from([0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01]));
  assert.throws(() => r.varint(), WireFormatError);
});

test('zigzag: signed values', () => {
  const cases = [
    [0, [0x00]],
    [-1, [0x01]],
    [1, [0x02]],
    [-2, [0x03]],
    [2, [0x04]],
    [-64, [0x7f]],
    [64, [0x80, 0x01]],
  ];
  for (const [n, expected] of cases) {
    const w = new WireWriter(4);
    w.zigzag(n);
    assert.deepEqual([...bytes(w)], expected, `zigzag(${n})`);
    assert.equal(Number(new WireReader(bytes(w)).zigzag()), n);
  }
});

test('fixed-width integers and floats are little-endian', () => {
  assert.deepEqual([...encode(V.int32(-2))], [Tag.Int32, 0xfe, 0xff, 0xff, 0xff]);
  assert.deepEqual([...encode(V.int16(0x1234))], [Tag.Int16, 0x34, 0x12]);
  assert.deepEqual([...encode(V.uint32(0xfffffffe))], [Tag.UInt32, 0xfe, 0xff, 0xff, 0xff]);
  assert.deepEqual([...encode(V.int64(-1n))], [Tag.Int64, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff]);
  assert.deepEqual([...encode(V.double(1))], [Tag.Double, 0, 0, 0, 0, 0, 0, 0xf0, 0x3f]);
  assert.deepEqual([...encode(V.single(1))], [Tag.Single, 0, 0, 0x80, 0x3f]);
});

test('round trips of every data value', () => {
  const values = [
    NULL,
    V.bool(true),
    V.bool(false),
    V.byte(255),
    V.sbyte(-128),
    V.int16(-32768),
    V.uint16(65535),
    V.int32(-2147483648),
    V.uint32(4294967295),
    V.int64(-(1n << 63n)),
    V.uint64((1n << 64n) - 1n),
    V.single(Math.fround(1.25)),
    V.double(-0.1),
    V.double(Number.NaN),
    V.decimal(-123456789012345678901234567n, 9),
    V.decimalSpecial(1),
    V.string(''),
    V.string('héllo, wörld ✓ 𝄞'),
    V.char(0x263a),
    V.guid(guidFromString('01234567-89ab-cdef-0123-456789abcdef')),
    V.binary(Buffer.from([0, 1, 2, 255])),
    V.dateTime(638000000000000000n, 1),
    V.dateTimeOffset(638000000000000000n, -330),
    V.timeSpan(-12345678901n),
    V.dateOnly(738000),
    V.timeOnly(863999999999n),
    V.array(Tag.Int32, [2, 2], [V.int32(1), V.int32(2), V.int32(3), V.int32(4)]),
    V.valueError(1, 'Specified cast is not valid.'),
    V.typeRef('System.Int32'),
  ];
  for (const tv of values) {
    const back = roundTrip(tv);
    if (tv.t === Tag.Double && Number.isNaN(tv.v)) {
      assert.ok(Number.isNaN(back.v));
      continue;
    }
    assert.deepEqual(
      JSON.parse(JSON.stringify(back, (k, v) => (typeof v === 'bigint' ? `${v}n` : v))),
      JSON.parse(JSON.stringify(tv, (k, v) => (typeof v === 'bigint' ? `${v}n` : v))),
      `round trip of tag 0x${tv.t.toString(16)}`,
    );
  }
});

test('decimal: zigzag scale and minimal big-endian two\'s complement unscaled value', () => {
  // 1.50 = 150 × 10^-2: scale 2 → zigzag 4; 150 = 0x0096 (the sign bit needs a leading 0x00)
  assert.deepEqual([...encode(V.decimal(150n, 2))], [Tag.Decimal, 0x04, 0x02, 0x00, 0x96]);
  // -1 → 0xFF; -128 → 0x80; -129 → 0xFF 0x7F; 127 → 0x7F; 128 → 0x00 0x80; 0 → one 0x00 byte
  const cases = [
    [-1n, [0xff]],
    [-128n, [0x80]],
    [-129n, [0xff, 0x7f]],
    [127n, [0x7f]],
    [128n, [0x00, 0x80]],
    [0n, [0x00]],
    [-(1n << 95n), [0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]],
  ];
  for (const [n, expected] of cases) {
    assert.deepEqual([...bigIntToBytes(n)], expected, `bytes of ${n}`);
    assert.equal(bytesToBigInt(Buffer.from(expected)), n);
  }
  // negative scale (1.5E+3 with scale -2)
  assert.deepEqual([...encode(V.decimal(15n, -2))], [Tag.Decimal, 0x03, 0x01, 0x0f]);
  // values beyond System.Decimal still travel exactly (PROTOCOL.md 10.2)
  const big = (1n << 200n) + 12345n;
  assert.equal(roundTrip(V.decimal(big, 40)).v, big);
});

test('decimal text helpers keep trailing zeros and normalise like decimal.Parse', () => {
  assert.deepEqual(parseDecimal('1.50'), { unscaled: 150n, scale: 2 });
  assert.deepEqual(parseDecimal('-0.001'), { unscaled: -1n, scale: 3 });
  assert.deepEqual(parseDecimal('1.5E3'), { unscaled: 15n, scale: -2 });
  assert.equal(parseDecimal('abc'), null);
  assert.equal(formatDecimal(150n, 2), '1.50');
  assert.equal(formatDecimal(-1n, 3), '-0.001');
  assert.equal(formatDecimal(15n, -2), '1500');
  assert.equal(toSystemDecimal(1n << 100n, 0), null);
});

test('guid: RFC 4122 (text) byte order on the wire, .NET ToByteArray order converted', () => {
  const text = '00112233-4455-6677-8899-aabbccddeeff';
  const rfc = guidFromString(text);
  assert.deepEqual([...rfc], [0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff]);
  assert.deepEqual([...encode(V.guid(rfc))].slice(1), [...rfc]);
  // Guid.ToByteArray(): the first three groups little-endian
  const net = guidToDotnetBytes(rfc);
  assert.deepEqual([...net], [0x33, 0x22, 0x11, 0x00, 0x55, 0x44, 0x77, 0x66, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff]);
  assert.equal(guidToString(guidFromDotnetBytes(net)), text);
  assert.equal(guidToString(guidFromString('{00112233-4455-6677-8899-AABBCCDDEEFF}')), text);
});

test('day numbers count from 0001-01-01 (proleptic Gregorian)', () => {
  assert.equal(dayNumber(1, 1, 1), 0);
  assert.equal(dayNumber(1970, 1, 1), 719162);
  assert.equal(dayNumber(9999, 12, 31), 3652058);
  assert.deepEqual(fromDayNumber(719162), { year: 1970, month: 1, day: 1 });
});

test('RowBlock: varint column count, u32 row count patched after the rows', () => {
  const w = new WireWriter(16);
  w.tag(Tag.RowBlock);
  w.varint(2);
  const pos = w.reserveUInt32();
  for (let i = 0; i < 3; i++) {
    w.writeValue(V.int32(i));
    w.writeValue(i === 1 ? NULL : V.string(`r${i}`));
  }
  w.patchUInt32(pos, 3);
  const buf = bytes(w);
  assert.equal(buf[0], Tag.RowBlock);
  assert.equal(buf[1], 2);
  assert.equal(buf.readUInt32LE(2), 3, 'row count is a little-endian u32 (not a varint)');
  const block = decode(buf);
  assert.equal(block.columns, 2);
  assert.equal(block.rows.length, 3);
  assert.equal(block.rows[1][1].t, Tag.Null);
  assert.equal(block.rows[2][1].v, 'r2');

  // a count larger than the data is a format error, not a hang
  const bad = Buffer.from(buf);
  bad.writeUInt32LE(4, 2);
  assert.throws(() => decode(bad), WireFormatError);
});

test('Struct, List and Table envelopes', () => {
  const w = new WireWriter(16);
  w.beginStruct();
  w.fieldString(4, 'SELECT 1');
  w.fieldInt32(8, 2);
  w.fieldStringList(9, ['a', 'b']);
  w.field(10);
  w.writeTable({ name: 'T', columns: [{ name: 'c', type: 'System.Int32' }], rows: [[V.int32(5)], [NULL]] });
  w.endStruct();
  const s = decodeBody(bytes(w));
  assert.equal(s.getString(4), 'SELECT 1');
  assert.equal(s.getInt32(8), 2);
  assert.deepEqual(s.getList(9).map((x) => x.v), ['a', 'b']);
  const t = s.get(10);
  assert.equal(t.name, 'T');
  assert.equal(t.columns[0].type, 'System.Int32');
  assert.equal(t.rows.length, 2);
  // unknown fields are skipped by readers, repeated fields are errors
  const dup = new WireWriter(8);
  dup.beginStruct();
  dup.fieldInt32(1, 1);
  dup.fieldInt32(1, 2);
  dup.endStruct();
  assert.throws(() => decodeBody(bytes(dup)), WireFormatError);
});

test('unknown tags and truncated payloads are format errors', () => {
  assert.throws(() => decode(Buffer.from([0x1f])), WireFormatError);
  assert.throws(() => decode(Buffer.from([Tag.Int32, 1, 2])), WireFormatError);
  assert.throws(() => decode(Buffer.from([Tag.String, 5, 0x61])), WireFormatError);
});
