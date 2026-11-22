// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// A minimal DbProxy protocol client for the tests (the real client is the .NET System.Data.DbProxy).

import { WireWriter, decodeBody } from '../../src/protocol/wire.js';
import { F, CONTENT_TYPE, ExecuteMode } from '../../src/protocol/constants.js';
import { V } from '../../src/protocol/values.js';
import { toJs, fromJs } from '../../src/js-values.js';
import { createServer } from '../../src/http.js';
import { silentLogger } from '../../src/logger.js';

/** Error raised by the test client for an Error Struct (mirrors DbProxyException). */
export class ProxyError extends Error {
  constructor(s, status) {
    super(s.getString(F.ErrMessage));
    this.kind = s.getString(F.ErrKind);
    this.exceptionType = s.getString(F.ErrExceptionType);
    this.number = s.has(F.ErrNumber) ? s.getInt32(F.ErrNumber) : 0;
    this.sqlState = s.getString(F.ErrSqlState);
    this.status = status;
  }
}

export const sqliteConfig = (extra = {}) => ({
  basePath: '/dbproxy',
  allowInsecureLoopback: true,
  logLevel: 'error',
  targets: {
    lite: { provider: 'sqlite', connection: { file: ':memory:' } },
    other: { provider: 'sqlite', connection: { file: ':memory:' } },
  },
  ...extra,
});

/** Starts a server on an ephemeral loopback port; returns { url, server, hooks, close }. */
export async function startServer(config = sqliteConfig(), options = {}) {
  const server = createServer(config, { logger: silentLogger, ...options });
  const address = await server.listen(0, '127.0.0.1');
  return {
    server,
    hooks: server.hooks,
    service: server.service,
    url: `http://127.0.0.1:${address.port}/dbproxy`,
    close: () => server.close(),
  };
}

export async function post(url, op, build) {
  const w = new WireWriter(256);
  w.beginStruct();
  build(w);
  w.endStruct();
  const res = await fetch(`${url}/v1/${op}`, { method: 'POST', headers: { 'Content-Type': CONTENT_TYPE }, body: Buffer.from(w.toBuffer()) });
  const body = Buffer.from(await res.arrayBuffer());
  const s = decodeBody(body);
  if (s.has(F.Error)) throw new ProxyError(s.get(F.Error), res.status);
  return s;
}

const values = (rowBlock) => rowBlock.rows.map((r) => r.map(toJs));

/** A session of the test client. */
export class TestConnection {
  static async open(url, { target = 'lite', user = null, password = null, capabilities = [], nonce = null } = {}) {
    const s = await post(url, 'open', (w) => {
      w.fieldString(F.OpenTarget, target);
      if (user) w.fieldString(F.OpenUser, user);
      if (password) w.fieldString(F.OpenPassword, password);
      w.fieldInt32(F.OpenProtocolVersion, 0);
      if (capabilities.length) w.fieldStringList(F.OpenCapabilities, capabilities);
      if (nonce) w.fieldBinary(F.OpenNonce, nonce);
    });
    const c = new TestConnection();
    c.url = url;
    c.id = s.getBinary(F.OpenRConnectionId);
    c.token = s.getBinary(F.OpenRToken);
    c.dataSource = s.getString(F.OpenRDataSource);
    c.database = s.getString(F.OpenRDatabase);
    c.capabilities = (s.getList(F.OpenRCapabilities) ?? []).map((v) => v.v);
    /** When set ({ seq, ack }), the next request carries these numbers (PROTOCOL.md 5.4). */
    c.numbering = null;
    return c;
  }

  call(op, build = () => {}) {
    const numbering = this.numbering;
    return post(this.url, op, (w) => {
      w.fieldBinary(F.ConnectionId, this.id);
      w.fieldBinary(F.Token, this.token);
      if (numbering) {
        w.field(F.Seq);
        w.writeValue(V.int64(BigInt(numbering.seq)));
        w.field(F.Ack);
        w.writeValue(V.int64(BigInt(numbering.ack ?? 0)));
      }
      build(w);
    });
  }

  /** Runs fn with the given sequence numbers on every request it sends. */
  async numbered(seq, ack, fn) {
    this.numbering = { seq, ack };
    try {
      return await fn();
    } finally {
      this.numbering = null;
    }
  }

  execute(sql, { mode = ExecuteMode.Scalar, parameters = [], transactionId = 0, maxRows = 100, behavior = 0 } = {}) {
    return this.call('execute', (w) => {
      if (transactionId) w.fieldInt32(F.ExecTransactionId, transactionId);
      w.fieldString(F.ExecCommandText, sql);
      w.fieldInt32(F.ExecMode, mode);
      if (behavior) w.fieldInt32(F.ExecBehavior, behavior);
      w.fieldInt32(F.ExecMaxRows, maxRows);
      if (parameters.length) {
        w.field(F.ExecParameters);
        w.beginList(parameters.length);
        for (const p of parameters) {
          w.beginStruct();
          w.fieldString(F.ParamName, p.name);
          w.fieldValue(F.ParamValue, fromJs(p.value));
          w.endStruct();
        }
      }
    });
  }

  async scalar(sql, options = {}) {
    const s = await this.execute(sql, { ...options, mode: ExecuteMode.Scalar });
    return s.has(F.ExecRScalar) ? toJs(s.get(F.ExecRScalar)) : undefined;
  }

  async nonQuery(sql, options = {}) {
    const s = await this.execute(sql, { ...options, mode: ExecuteMode.NonQuery });
    return s.getInt32(F.ExecRRecordsAffected);
  }

  /** Reads a whole result set: { fields, rows }. */
  async query(sql, options = {}) {
    const s = await this.execute(sql, { ...options, mode: ExecuteMode.Reader });
    const readerId = s.getInt32(F.ExecRReaderId);
    const rs = s.getStruct(F.ExecRResult);
    const fields = rs.getList(F.RsFields).map((f) => ({ name: f.getString(F.FieldName), type: f.getString(F.FieldType), dataTypeName: f.getString(F.FieldDataTypeName) }));
    const rows = values(rs.get(F.RsRows));
    let end = rs.getBool(F.RsEndOfResult);
    while (!end) {
      const f = await this.call('fetch', (w) => {
        w.fieldInt32(F.ReaderId, readerId);
        w.fieldInt32(F.FetchMaxRows, options.maxRows ?? 100);
      });
      rows.push(...values(f.get(F.FetchRRows)));
      end = f.getBool(F.FetchREndOfResult);
    }
    await this.call('close-reader', (w) => w.fieldInt32(F.ReaderId, readerId));
    return { fields, rows };
  }

  async begin(isolationLevel = -1) {
    const s = await this.call('begin', (w) => w.fieldInt32(F.BeginIsolationLevel, isolationLevel));
    return { id: s.getInt32(F.BeginRTransactionId), isolationLevel: s.getInt32(F.BeginRIsolationLevel) };
  }

  commit(tx) {
    return this.call('commit', (w) => w.fieldInt32(F.TxId, tx.id));
  }

  async getSchema(collection = null) {
    const s = await this.call('get-schema', (w) => {
      if (collection) w.fieldString(F.GetSchemaCollection, collection);
    });
    return s.get(F.GetSchemaRTable);
  }

  close() {
    return this.call('close');
  }
}

export { V, ExecuteMode };
