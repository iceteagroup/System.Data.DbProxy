// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// GetSchema("DataTypes") for PostgreSQL (Npgsql's GetDataTypes over its type-loading query), without a database:
// rows as the query returns them ([nspname, oid, typname, typtype, typnotnull, elemtypoid]).

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { loadNpgsqlTypes, npgsqlDataTypes, npgsqlDbType, npgsqlTypesQuery } from '../src/providers/pg-datatypes.js';
import { toJs } from '../src/js-values.js';

const rows = [
  // group 0: base types, enums, pseudo-types (in the server's order)
  ['pg_catalog', '23', 'int4', 'b', 'f', null],
  ['pg_catalog', '25', 'text', 'b', 'f', null],
  ['pg_catalog', '1043', 'varchar', 'b', 'f', null],
  ['pg_catalog', '1700', 'numeric', 'b', 'f', null],
  ['pg_catalog', '18', 'char', 'b', 'f', null],
  ['pg_catalog', '2249', 'record', 'p', 'f', null],
  ['pg_catalog', '1033', 'aclitem', 'b', 'f', null], // not a type Npgsql reads: no row
  ['public', '20001', 'mood', 'e', 'f', null],
  ['public', '20100', 'citext', 'b', 'f', null],
  // group 1: composites
  ['public', '20003', 'pair', 'c', 'f', null],
  // group 2: ranges
  ['pg_catalog', '3904', 'int4range', 'r', 'f', '23'],
  ['public', '20005', 'myrange', 'r', 'f', '23'], // user-defined range: no row
  // group 4: domains over non-arrays (posint2 comes before its base: retried after the others)
  ['public', '20011', 'posint2', 'd', 'f', '20010'],
  ['public', '20010', 'posint', 'd', 'f', '23'],
  ['public', '20012', 'moodd', 'd', 'f', '20001'],
  ['public', '20013', 'paird', 'd', 'f', '20003'],
  // group 5: arrays
  ['pg_catalog', '1007', '_int4', 'a', 'f', '23'],
  ['public', '20000', '_mood', 'a', 'f', '20001'],
  ['public', '20101', '_citext', 'a', 'f', '20100'],
  ['public', '20002', '_pair', 'a', 'f', '20003'],
  ['public', '20009', '_posint', 'a', 'f', '20010'],
  // group 6: domains over arrays
  ['public', '20020', 'intarr', 'd', 'f', '1007'],
];

const table = () => {
  const t = npgsqlDataTypes(loadNpgsqlTypes(rows));
  const cols = t.columns.map((c) => c.name);
  return t.rows.map((r) => Object.fromEntries(r.map((v, i) => [cols[i], toJs(v)])));
};

test('rows follow GetDataTypes: base types, enums, composites, arrays, ranges, multiranges, domains', () => {
  const t = table();
  assert.deepEqual(
    t.map((r) => r.TypeName),
    [
      'integer', 'text', 'character varying', 'numeric', 'char', 'record', 'public.citext', 'public.mood',
      'integer[]', 'public.mood[]', 'public.citext[]',
      'int4range',
      'public.posint', 'public.moodd', 'public.intarr',
    ],
  );
});

test('row contents: hard-coded facts, CLR types and NpgsqlDbType', () => {
  const t = Object.fromEntries(table().map((r) => [r.TypeName, r]));
  assert.equal(t.integer.IsUnsigned, false);
  assert.equal(t.integer.ProviderDbType, 9);
  assert.equal(t.integer.DataType, 'System.Int32');
  assert.equal(t.text.CreateFormat, 'TEXT({0})');
  assert.equal(t.text.LiteralPrefix, "'");
  assert.equal(t['character varying'].CreateFormat, 'CHARACTER VARYING'); // Npgsql matches "varchar", never the display name
  assert.equal(t.char.IsBestMatch, false);
  assert.equal(t.char.DataType, 'System.Char');
  assert.equal(t.numeric.CreateFormat, 'NUMERIC({0},{1})');
  assert.equal(t.numeric.MaximumScale, 16383);
  assert.equal(t['public.citext'].IsCaseSensitive, false);
  assert.equal(t['public.citext[]'].IsCaseSensitive, false);
  assert.equal(t['public.citext[]'].ProviderDbType, 51 | -2147483648);
  assert.equal(t['public.mood'].DataType, 'System.String');
  assert.equal(t['public.mood'].ProviderDbType, null);
  assert.equal(t['public.mood'].CreateFormat, 'PUBLIC.MOOD');
  assert.equal(t['public.mood[]'].DataType, 'System.String[]');
  assert.equal(t['integer[]'].CreateFormat, 'INTEGER[]');
  assert.equal(t['integer[]'].IsUnsigned, false);
  assert.equal(t.int4range.CreateFormat, 'INT4RANGE');
  assert.equal(t['public.posint'].IsBestMatch, false);
  assert.equal(t['public.posint'].CreateFormat, 'INTEGER');
  assert.equal(t['public.posint'].ProviderDbType, 9);
  assert.equal(t['public.posint'].OID, 20010);
  assert.equal(t['public.intarr'].DataType, 'System.Int32[]');
  assert.equal(t['public.intarr'].CreateFormat, 'INTEGER[]');
  assert.equal(t['public.intarr'].IsUnsigned, null);
  assert.equal(t['public.moodd'].CreateFormat, 'PUBLIC.MOOD');
});

test('NpgsqlDbType by unqualified name, arrays, unknown', () => {
  assert.equal(npgsqlDbType('int4'), 9);
  assert.equal(npgsqlDbType('_int4'), 9 | -2147483648);
  assert.equal(npgsqlDbType('_int4range'), 1073741833 | -2147483648);
  assert.equal(npgsqlDbType('mood'), null);
  assert.equal(npgsqlDbType('_mood'), null);
  assert.equal(npgsqlDbType('unknown'), 40);
  assert.equal(npgsqlDbType('my_unknown_thing'), 40);
  assert.equal(npgsqlDbType('_unknown'), null);
  assert.equal(npgsqlDbType('regproc'), null);
});

test('the type query omits multiranges before PostgreSQL 14', () => {
  assert.match(npgsqlTypesQuery(16), /rngmultitypid/);
  assert.doesNotMatch(npgsqlTypesQuery(13), /rngmultitypid/);
});
