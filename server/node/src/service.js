// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// The DbProxy protocol service, independent of the HTTP framework (docs/PROTOCOL.md sections 3, 6 and 7).
// http.js, express.js and fastify.js adapt it to node:http(s), Express and Fastify.

import net from 'node:net';
import { WireWriter, decodeBody, WireFormatError } from './protocol/wire.js';
import {
  Tag, F, Ops, ALL_OPS, CONTENT_TYPE, ErrorKinds, PROTOCOL_MINOR, ExecuteMode, CommandBehavior, Direction, Capabilities,
} from './protocol/constants.js';
import {
  ClientError, TargetError, LimitError, ProtocolError, SessionError, invalidOperation,
  writeError, writeErrorStruct, writeInfo, httpStatusOf, isUnexpected,
} from './errors.js';
import { Session, SessionManager } from './sessions.js';
import { normalizeConfig, checkOptions } from './config.js';
import { openConnection } from './providers/index.js';
import { createLogger } from './logger.js';
import {
  DbProxyHooks, HookContext, HookOperation, HookParameter, runHooked, notifyHooks, asReader, asTable, describe, isolationLevelOf,
} from './hooks.js';
import { toJs, fromJs } from './js-values.js';

export const IMPLEMENTATION_NAME = 'DbProxy.Server.Node/1.0.0-preview.2';

const DISCOVERY = JSON.stringify({ protocol: 'dbproxy', versions: [1], server: IMPLEMENTATION_NAME });

export class DbProxyService {
  /**
   * @param {object} config raw configuration object (as in the JSON file) or the result of normalizeConfig
   * @param {{logger?: object, hooks?: DbProxyHooks|((hooks: DbProxyHooks) => void), hideServerErrorDetails?: boolean}} [options]
   */
  constructor(config, options = {}) {
    this.config = config.targets instanceof Map ? config : normalizeConfig(config);
    this.logger = options.logger ?? createLogger(this.config.logLevel);
    /** Hooks that pre- and post-process operations (docs/HOOKS.md). */
    this.hooks = options.hooks instanceof DbProxyHooks ? options.hooks : new DbProxyHooks();
    if (typeof options.hooks === 'function') options.hooks(this.hooks);
    this.hideServerErrorDetails = options.hideServerErrorDetails ?? this.config.hideServerErrorDetails ?? false;
    this.sessions = new SessionManager(this.config, this.logger);
    this.sessions.onSessionEnded = (session, reason) => this.notifySessionEnded(session, reason);
    this.sessions.startSweeper();
    this.closing = false;
  }

  get basePath() {
    return this.config.basePath;
  }

  /** Closes every session (rolling back open transactions) and stops the sweeper. */
  async close() {
    this.closing = true;
    await this.sessions.closeAll();
  }

  get errorOptions() {
    return { hideServerDetails: this.hideServerErrorDetails };
  }

  // ------------------------------------------------------------------ HTTP-level handling

  /**
   * Handles one HTTP request whose path is below the base path. Never throws: every failure becomes a response.
   * @param {{method: string, subPath: string, headers: object, remoteAddress: string|undefined, encrypted: boolean,
   *          readBody: (limit: number) => Promise<Buffer|null>, raw?: object}} req
   *   subPath is the path after the base path ('' or '/' for discovery, '/v1/<op>' for operations);
   *   readBody resolves null when the body exceeds the limit; raw is the framework's request (hooks see it).
   * @returns {Promise<{status: number, headers: object, body: Buffer|string}|null>} null when the path is not
   *   a DbProxy route (middleware passes the request on).
   */
  async handle(req) {
    try {
      return await this.handleCore(req);
    } catch (e) {
      this.logger.error('DbProxy request failed.', e);
      try {
        return {
          status: httpStatusOf(e),
          headers: { 'Cache-Control': 'no-store', 'Content-Type': CONTENT_TYPE },
          body: errorBody(e, this.errorOptions),
        };
      } catch {
        return { status: 500, headers: { 'Cache-Control': 'no-store' }, body: '' };
      }
    }
  }

  async handleCore(req) {
    const headers = { 'Cache-Control': 'no-store' };
    const sub = String(req.subPath ?? '').split('?')[0];
    const method = String(req.method ?? 'GET').toUpperCase();

    if (sub === '' || sub === '/') {
      if (method === 'OPTIONS') {
        this.applyCors(req, headers, true);
        return { status: 204, headers, body: '' };
      }
      if (method !== 'GET' && method !== 'HEAD') return { status: 405, headers: { ...headers, Allow: 'GET' }, body: '' };
      this.applyCors(req, headers, false);
      if (!this.isSecure(req)) return { status: 403, headers, body: '' };
      headers['Content-Type'] = 'application/json';
      return { status: 200, headers, body: method === 'HEAD' ? '' : DISCOVERY };
    }

    const m = /^\/v1\/([^/]+)$/.exec(sub);
    if (!m) return null;
    let op;
    try {
      op = decodeURIComponent(m[1]);
    } catch {
      op = m[1];
    }

    if (method === 'OPTIONS') {
      this.applyCors(req, headers, true);
      return { status: 204, headers, body: '' };
    }
    this.applyCors(req, headers, false);
    headers['Content-Type'] = CONTENT_TYPE;
    if (!ALL_OPS.has(op)) {
      return { status: 404, headers, body: simpleError(ErrorKinds.Protocol, `Unknown DbProxy operation '${op}'.`) };
    }
    if (method !== 'POST') {
      headers.Allow = 'POST, OPTIONS';
      return { status: 405, headers, body: simpleError(ErrorKinds.Protocol, 'DbProxy operations use POST.') };
    }
    if (!this.isSecure(req)) {
      return { status: 403, headers, body: simpleError(ErrorKinds.Protocol, 'DbProxy accepts HTTPS requests only.') };
    }
    if (this.closing) {
      return { status: 503, headers, body: simpleError(ErrorKinds.Server, 'The DbProxy service is shutting down.') };
    }
    const contentType = String(req.headers['content-type'] ?? '');
    if (!contentType.toLowerCase().startsWith(CONTENT_TYPE)) {
      return { status: 415, headers, body: simpleError(ErrorKinds.Protocol, `Content-Type must be ${CONTENT_TYPE}.`) };
    }
    const declared = Number(req.headers['content-length']);
    const limit = this.config.limits.maxRequestBytes;
    let body = null;
    if (!(declared > limit)) body = await req.readBody(limit);
    if (body === null) {
      return { status: 413, headers, body: simpleError(ErrorKinds.Limit, 'The request is larger than the service accepts.') };
    }
    const { status, payload } = await this.process(op, body, req);
    return { status, headers, body: payload };
  }

  applyCors(req, headers, preflight) {
    const origin = req.headers.origin;
    if (!origin) return false;
    const allowed = this.config.allowedOrigins.some((o) => o === '*' || o.replace(/\/+$/, '').toLowerCase() === String(origin).toLowerCase());
    if (!allowed) return false;
    headers['Access-Control-Allow-Origin'] = origin;
    headers.Vary = 'Origin';
    if (preflight) {
      headers['Access-Control-Allow-Methods'] = 'POST, GET';
      headers['Access-Control-Allow-Headers'] = 'Content-Type, Accept';
      headers['Access-Control-Max-Age'] = '600';
    }
    return true;
  }

  /**
   * The client as the service sees it: the socket's peer, or — when the peer is a trusted proxy — the last
   * X-Forwarded-For address and X-Forwarded-Proto value (as ASP.NET Core's ForwardedHeaders with ForwardLimit 1).
   */
  peerOf(req) {
    const socket = normalizeAddress(req?.remoteAddress);
    if (socket && this.config.trustedProxies.length > 0 && this.isTrustedProxy(socket)) {
      const last = (name) => {
        const parts = String(req.headers?.[name] ?? '').split(',').map((s) => s.trim()).filter(Boolean);
        return parts.length ? parts[parts.length - 1] : null;
      };
      const forwardedFor = last('x-forwarded-for');
      return { address: forwardedFor ? normalizeAddress(stripPort(forwardedFor)) : socket, proto: last('x-forwarded-proto')?.toLowerCase() ?? null };
    }
    return { address: socket, proto: null };
  }

  /** True when the address is a trusted proxy: an entry of trustedProxies, or inside one of its networks (172.16.0.0/12). */
  isTrustedProxy(address) {
    if (!this._trustedProxies) {
      const list = new net.BlockList();
      for (const entry of this.config.trustedProxies) {
        const [addr, prefix] = String(entry).split('/');
        const a = normalizeAddress(addr);
        const type = net.isIPv6(a) ? 'ipv6' : 'ipv4';
        if (prefix === undefined) list.addAddress(a, type);
        else list.addSubnet(a, Number(prefix), type);
      }
      this._trustedProxies = list;
    }
    if (!net.isIP(address)) return false;
    return this._trustedProxies.check(address, net.isIPv6(address) ? 'ipv6' : 'ipv4');
  }

  isSecure(req) {
    if (req.encrypted) return true;
    const peer = this.peerOf(req);
    if (peer.proto === 'https') return true;
    return this.config.allowInsecureLoopback && isLoopback(peer.address);
  }

  // ------------------------------------------------------------------ protocol processing

  async process(op, body, http) {
    let request;
    try {
      request = decodeBody(body);
    } catch (e) {
      const msg = e instanceof WireFormatError ? e.message : 'invalid body';
      return { status: 400, payload: simpleError(ErrorKinds.Protocol, 'Malformed DbProxy request: ' + msg) };
    }
    const client = this.peerOf(http).address;

    // Numbered requests (PROTOCOL.md 5.4): a resent request is answered from the replay cache, never run twice
    // (hooks included).
    if (op === Ops.Open) {
      const nonce = request.getBinary(F.OpenNonce);
      if (nonce && nonce.length === 16) return this.withReplay(this.sessions.claimOpen(nonce), () => this.runOperation(op, request, client, http));
    } else if (op !== Ops.Cancel && request.has(F.Seq)) {
      const s = this.sessions.tryFind(request.getBinary(F.ConnectionId), request.getBinary(F.Token), client);
      if (s && s.replay) {
        s.touch();
        const claim = s.claimSequence(request.getInt64(F.Seq), request.getInt64(F.Ack, 0n));
        return this.withReplay(claim, () => this.runOperation(op, request, client, http));
      }
    }
    return this.runOperation(op, request, client, http);
  }

  /** Runs a claimed request once and stores its response, or answers a resend with the stored response. */
  async withReplay(claim, run) {
    if (!claim.isNew) return claim.entry.promise;
    try {
      const response = await run();
      claim.entry.resolve(response);
      return response;
    } catch (e) {
      claim.entry.reject(e);
      throw e;
    }
  }

  /** Processes a decoded request: { status, payload }. */
  async runOperation(op, request, client, http) {
    const w = new WireWriter(1024);
    let session = null;
    w.beginStruct();
    try {
      if (op === Ops.Open) {
        await this.open(request, w, client, http);
      } else {
        session = this.sessions.find(request.getBinary(F.ConnectionId), request.getBinary(F.Token), client);
        if (op === Ops.Cancel) {
          await this.cancel(session, request, http);
        } else {
          const s = session;
          await s.run(async () => {
            const abort = new AbortController();
            s.operationAbort = abort;
            try {
              return await this.dispatch(op, s, request, w, http);
            } finally {
              s.operationAbort = null;
            }
          });
        }
      }
    } catch (err) {
      w.reset();
      w.beginStruct();
      writeError(w, err, this.errorOptions);
      if (isUnexpected(err)) {
        this.logger.error(`DbProxy operation ${op} failed on session ${session?.diagnosticId ?? '-'}.`, err);
      }
      if (session) this.writeNoticesSafely(w, session);
      w.endStruct();
      return { status: httpStatusOf(err), payload: Buffer.from(w.toBuffer()) };
    }
    if (session) this.writeNoticesSafely(w, session);
    w.endStruct();
    return { status: 200, payload: Buffer.from(w.toBuffer()) };
  }

  writeNoticesSafely(w, session) {
    try {
      writeNotices(w, session);
    } catch (e) {
      this.logger.error(`DbProxy could not report the notices of session ${session.diagnosticId}.`, e);
    }
  }

  async dispatch(op, session, req, w, http) {
    switch (op) {
      case Ops.Execute:
        return this.execute(session, req, w, http);
      case Ops.Fetch:
        return this.fetch(session, req, w, http);
      case Ops.NextResult:
        return this.nextResult(session, req, w, http);
      case Ops.CloseReader:
        return this.closeReader(session, req, w, http);
      case Ops.ReaderSchema:
        return this.readerSchema(session, req, w, http);
      case Ops.Begin:
        return this.begin(session, req, w, http);
      case Ops.Commit:
        return this.endTransaction(session, req, true, http);
      case Ops.Rollback:
        return this.rollback(session, req, http);
      case Ops.Savepoint:
        return this.savepoint(session, req, http);
      case Ops.GetSchema:
        return this.getSchema(session, req, w, http);
      case Ops.ChangeDatabase:
        return this.changeDatabase(session, req, w, http);
      case Ops.Ping:
        return this.hooked(this.context(HookOperation.Ping, session, http), async () => undefined);
      case Ops.Close:
        return this.hooked(this.context(HookOperation.Close, session, http), () => this.sessions.remove(session, 'closed by client'), {
          canTakeOver: false,
        });
      default:
        throw new ProtocolError(`Unknown DbProxy operation '${op}'.`);
    }
  }

  // ------------------------------------------------------------------ hooks

  /** A hook context with the session's identity filled in. */
  context(operation, session, http) {
    return new HookContext(operation, {
      request: http?.raw ?? null,
      clientAddress: (http ? this.peerOf(http).address : null) ?? null,
      targetName: session.target.name,
      target: session.target,
      sessionId: session.diagnosticId,
      userName: session.userName,
      sessionItems: session.items,
      connection: session.connection,
      transactionId: session.transactionId,
      signal: session.operationAbort?.signal ?? null,
    });
  }

  /** Runs an operation through the hooks (directly when none are registered). */
  hooked(ctx, operation, options) {
    if (this.hooks.isEmpty) return operation();
    return runHooked(this.hooks, ctx, operation, options);
  }

  async notifySessionEnded(session, reason) {
    if (!this.hooks.has(HookOperation.SessionEnded)) return;
    const ctx = new HookContext(HookOperation.SessionEnded, {
      clientAddress: session.clientAddress ?? null,
      targetName: session.target.name,
      target: session.target,
      sessionId: session.diagnosticId,
      userName: session.userName,
      sessionItems: session.items,
    });
    ctx.sessionEndReason = reason;
    const failure = await notifyHooks(this.hooks, ctx);
    if (failure) this.logger.error(`A DbProxy sessionEnded hook failed for session ${session.diagnosticId}.`, failure);
  }

  // ------------------------------------------------------------------ open / cancel

  resolveTarget(name) {
    const target = name == null ? undefined : this.config.targets.get(String(name).toLowerCase());
    if (!target) throw new TargetError(`Unknown DbProxy target '${name}'.`);
    return target;
  }

  async open(req, w, client, http) {
    this.sessions.countOpenAttempt(client);
    const targetName = req.getString(F.OpenTarget);
    if (targetName == null) throw new ProtocolError('open without target');
    const options = [];
    for (const item of req.getList(F.OpenOptions) ?? []) {
      if (item && typeof item.getString === 'function' && item.getString(F.KvKey) != null) {
        options.push({ key: item.getString(F.KvKey), value: item.getString(F.KvValue) ?? '' });
      }
    }
    const ctx = new HookContext(HookOperation.Open, { request: http?.raw ?? null, clientAddress: client ?? null });
    ctx.openRequest = {
      targetName,
      userName: req.getString(F.OpenUser),
      password: req.getString(F.OpenPassword),
      options,
      connectTimeout: req.getInt32(F.OpenConnectTimeout, 0),
    };
    ctx.userName = ctx.openRequest.userName;
    const requested = this.config.targets.get(targetName.toLowerCase());
    if (requested) {
      ctx.targetName = requested.name;
      ctx.target = requested;
    }

    this.sessions.reserve(client);
    let connection = null;
    try {
      const result = await this.hooked(ctx, async () => {
        // resolved after the Before-hooks, which may route the request to another target
        const o = ctx.openRequest;
        const target = this.resolveTarget(o.targetName);
        ctx.targetName = target.name;
        ctx.target = target;
        const checked = checkOptions(target, Array.isArray(o.options) ? o.options : []);
        if (checked.refused) {
          throw new TargetError(`Connection string keyword '${checked.refused}' is not allowed for target '${target.name}'.`);
        }
        let connectTimeout = Number(o.connectTimeout) | 0;
        if (connectTimeout > 0) connectTimeout = Math.min(connectTimeout, target.maxConnectTimeoutSeconds);
        const c = await openConnection(target, {
          user: o.userName ?? null,
          password: o.password ?? null,
          options: checked.options,
          connectTimeout,
          logger: this.logger,
          config: this.config,
        });
        ctx.connection = c;
        return c;
      });
      connection = result;
      if (!connection || typeof connection.execute !== 'function' || typeof connection.close !== 'function') {
        throw invalidOperation(`The DbProxy hooks of operation open produced a result of type ${describe(result)}; expected an open connection.`);
      }
      const target = this.resolveTarget(ctx.openRequest.targetName);
      const id = SessionManager.newId();
      const token = SessionManager.newToken();
      const session = new Session(id, token, client, target, connection, { userName: ctx.openRequest.userName ?? null, items: ctx.sessionItems });
      const asked = (req.getList(F.OpenCapabilities) ?? []).map((v) => (v && v.t === Tag.String ? v.v : null));
      const capabilities = [];
      if (asked.includes(Capabilities.Replay)) {
        capabilities.push(Capabilities.Replay);
        session.replay = true;
      }
      this.sessions.add(session);
      this.logger.info(`DbProxy session ${session.diagnosticId} opened on target ${target.name}.`);
      const limits = this.config.limits;
      w.fieldBinary(F.OpenRConnectionId, id);
      w.fieldBinary(F.OpenRToken, token);
      w.fieldString(F.OpenRServerVersion, connection.serverVersion);
      w.fieldString(F.OpenRDatabase, connection.database);
      w.fieldString(F.OpenRDataSource, target.revealDataSource ? connection.dataSource : target.name);
      w.fieldInt32(F.OpenRProtocolVersion, Math.min(req.getInt32(F.OpenProtocolVersion, 0), PROTOCOL_MINOR));
      w.fieldStringList(F.OpenRCapabilities, capabilities);
      w.fieldInt32(F.OpenRIdleTimeout, this.config.idleTimeoutSeconds);
      w.fieldString(F.OpenRProvider, target.provider);
      w.field(F.OpenRDialect);
      writeDialect(w, connection.dialect ?? {});
      w.field(F.OpenRLimits);
      w.beginStruct();
      w.fieldInt32(F.LimitMaxRequestBytes, clampInt(limits.maxRequestBytes));
      w.fieldInt32(F.LimitMaxRowsPerFetch, clampInt(limits.maxRowsPerFetch));
      w.fieldInt32(F.LimitMaxBytesPerFetch, clampInt(limits.maxBytesPerFetch));
      w.fieldInt32(F.LimitMaxOpenReaders, clampInt(limits.maxOpenReadersPerSession));
      w.fieldInt32(F.LimitMaxSessionsPerClient, clampInt(limits.maxSessionsPerClient));
      w.fieldInt32(F.LimitMaxSessions, clampInt(limits.maxSessions));
      w.fieldInt32(F.LimitMaxCommandTimeout, clampInt(limits.maxCommandTimeoutSeconds));
      w.endStruct();
      w.fieldString(F.OpenRServerName, IMPLEMENTATION_NAME);
      writeNotices(w, session);
    } catch (e) {
      this.sessions.release(client);
      if (connection && typeof connection.close === 'function') {
        try {
          await connection.close();
        } catch {
          // already failing
        }
      }
      throw e;
    }
  }

  /** Cancel runs outside the session's lock (it must not wait for the operation it cancels). */
  async cancel(session, req, http) {
    const ctx = this.context(HookOperation.Cancel, session, http);
    ctx.cancelMode = req.getInt32(F.CancelMode, 1);
    await this.hooked(ctx, async () => {
      try {
        session.operationAbort?.abort();
      } catch {
        // nothing to abort
      }
      try {
        session.connection.cancel(ctx.cancelMode === 2 ? 2 : 1);
      } catch (e) {
        this.logger.debug?.('DbProxy cancel failed.', e);
      }
    });
  }

  // ------------------------------------------------------------------ execute

  capTimeout(seconds) {
    const max = this.config.limits.maxCommandTimeoutSeconds;
    if (max <= 0) return seconds;
    return seconds === 0 ? max : Math.min(seconds, max);
  }

  async execute(session, req, w, http) {
    const conn = session.connection;
    const txId = req.getInt32(F.ExecTransactionId, 0);
    if (txId !== 0 && (txId !== session.transactionId || !conn.inTransaction)) {
      throw invalidOperation('The transaction is either not associated with the current connection or has been completed.');
    }
    const mode = req.getInt32(F.ExecMode, ExecuteMode.NonQuery);
    if (mode === ExecuteMode.Reader && session.readers.size >= this.config.limits.maxOpenReadersPerSession) {
      throw new LimitError(`A DbProxy session may have at most ${this.config.limits.maxOpenReadersPerSession} open data readers.`);
    }
    if (mode !== ExecuteMode.NonQuery && mode !== ExecuteMode.Scalar && mode !== ExecuteMode.Reader) {
      throw new ProtocolError('Unknown execute mode ' + mode);
    }
    const ctx = this.context(HookOperation.Execute, session, http);
    // the hooks' view of the command; parameters wrap the provider-facing objects
    ctx.command = {
      text: req.getString(F.ExecCommandText) ?? '',
      type: req.getInt32(F.ExecCommandType, 1),
      timeout: this.capTimeout(req.getInt32(F.ExecCommandTimeout, 30)),
      parameters: decodeParameters(req.getList(F.ExecParameters)).map((p) => new HookParameter(null, p)),
      prepare: req.getBool(F.ExecPrepare),
    };
    ctx.executeMode = MODE_NAMES[mode];
    ctx.behavior = req.getInt32(F.ExecBehavior, 0);
    let scalarWire;
    let scalarJs;
    const result = await this.hooked(ctx, async () => {
      const view = ctx.command;
      const command = {
        text: String(view.text ?? ''),
        type: Number(view.type) | 0,
        timeout: Math.max(0, Number(view.timeout) | 0),
        parameters: providerParameters(view.parameters),
        mode,
        behavior: Number(ctx.behavior) | 0,
        prepare: !!view.prepare,
        inTransaction: txId !== 0,
      };
      if (this.config.logCommandText) this.logger.debug?.(`Session ${session.diagnosticId} executes: ${command.text}`);
      const r = await conn.execute(command);
      if (mode === ExecuteMode.NonQuery) return r.recordsAffected;
      if (mode === ExecuteMode.Scalar) {
        scalarWire = r.scalar;
        scalarJs = toJs(r.scalar);
        return scalarJs;
      }
      return r.reader;
    });
    const parameters = providerParameters(ctx.command?.parameters ?? []);
    switch (mode) {
      case ExecuteMode.NonQuery: {
        const n = typeof result === 'bigint' ? Number(result) : result;
        if (!Number.isInteger(n)) {
          throw invalidOperation(`The DbProxy hooks of operation execute produced a result of type ${describe(result)}; expected a number of records affected.`);
        }
        w.fieldInt32(F.ExecRRecordsAffected, n | 0);
        writeOutputs(w, F.ExecROutputs, parameters);
        break;
      }
      case ExecuteMode.Scalar: {
        writeOutputs(w, F.ExecROutputs, parameters);
        // the driver's exact value unless a hook replaced it; undefined = no rows
        const value = Object.is(result, scalarJs) && scalarWire !== undefined ? scalarWire : result === undefined ? undefined : fromJs(result);
        if (value !== undefined) w.fieldValue(F.ExecRScalar, value);
        break;
      }
      case ExecuteMode.Reader: {
        let reader;
        try {
          reader = asReader(result, HookOperation.Execute);
        } catch (e) {
          if (result && typeof result.close === 'function') await Promise.resolve(result.close()).catch(() => {});
          throw e;
        }
        const state = { id: session.nextId(), reader, parameters, command: ctx.command, behavior: Number(ctx.behavior) | 0, endOfResult: false, pendingError: null, closed: false, recordsAffected: -1 };
        session.readers.set(state.id, state);
        state.close = async () => {
          if (state.closed) return;
          state.closed = true;
          await reader.close();
        };
        try {
          w.fieldInt32(F.ExecRReaderId, state.id);
          w.field(F.ExecRResult);
          await this.writeResultSet(w, state, req.getInt32(F.ExecMaxRows, 100), req.getInt32(F.ExecMaxBytes, 256 * 1024));
          w.fieldInt32(F.ExecRRecordsAffected, reader.recordsAffected ?? -1);
          writeOutputs(w, F.ExecROutputs, parameters);
        } catch (e) {
          session.readers.delete(state.id);
          await state.close().catch(() => {});
          throw e;
        }
        break;
      }
    }
  }

  async writeResultSet(w, state, maxRows, maxBytes) {
    const reader = state.reader;
    const fields = reader.fields;
    state.endOfResult = false;
    w.beginStruct();
    w.field(F.RsFields);
    w.beginList(fields.length);
    for (const f of fields) {
      w.beginStruct();
      w.fieldString(F.FieldName, f.name);
      w.fieldString(F.FieldDataTypeName, f.dataTypeName);
      w.fieldString(F.FieldType, f.fieldType);
      if (f.dynamic) w.fieldBool(F.FieldDynamicType, true);
      w.fieldString(F.FieldTypeError, f.fieldTypeError);
      if (f.dataTypeFromValue) w.fieldBool(F.FieldDataTypeFromValue, true);
      if (f.precision != null) w.fieldInt32(F.FieldPrecision, f.precision);
      if (f.scale != null) w.fieldInt32(F.FieldScale, f.scale);
      w.endStruct();
    }
    if (state.behavior & (CommandBehavior.KeyInfo | CommandBehavior.SchemaOnly)) {
      const table = await reader.schemaTable();
      w.field(F.RsSchemaTable);
      if (table) w.writeTable(table);
      else w.writeNull();
    }
    w.field(F.RsRows);
    const end = await this.writeRows(w, state, maxRows, maxBytes);
    w.fieldBool(F.RsHasRows, !!reader.hasRows);
    w.fieldBool(F.RsEndOfResult, end);
    writePendingError(w, F.RsPendingError, state);
    w.fieldInt32(F.RsRecordsAffected, reader.recordsAffected ?? -1);
    if (reader.visibleFieldCount != null && reader.visibleFieldCount !== fields.length) {
      w.fieldInt32(F.RsVisibleFieldCount, reader.visibleFieldCount);
    }
    w.endStruct();
  }

  async writeRows(w, state, maxRows, maxBytes) {
    const limits = this.config.limits;
    maxRows = Math.min(Math.max(maxRows, 1), limits.maxRowsPerFetch);
    maxBytes = Math.min(Math.max(maxBytes, 1024), limits.maxBytesPerFetch);
    const reader = state.reader;
    const columns = reader.fields.length;
    w.tag(Tag.RowBlock);
    w.varint(columns);
    const countPos = w.reserveUInt32();
    const start = w.length;
    let rows = 0;
    let rowStart = w.length;
    try {
      while (!state.endOfResult && rows < maxRows && w.length - start < maxBytes) {
        rowStart = w.length;
        let row = reader.read();
        if (row && typeof row.then === 'function') row = await row;
        if (row == null) {
          state.endOfResult = true;
          break;
        }
        for (let i = 0; i < columns; i++) w.writeValue(row[i]);
        rows++;
      }
    } catch (e) {
      if (!(e instanceof ClientError)) throw e;
      // Errors raised while reading ahead are delivered after the rows read before them (PROTOCOL.md 7.4).
      w.truncate(rowStart);
      state.endOfResult = true;
      state.pendingError = e;
    }
    w.patchUInt32(countPos, rows);
    return state.endOfResult;
  }

  getReader(session, req) {
    const id = req.getInt32(F.ReaderId, 0);
    const state = session.readers.get(id);
    if (!state) throw invalidOperation('Invalid attempt to read when the reader is closed.');
    return state;
  }

  readerContext(operation, session, state, http) {
    const ctx = this.context(operation, session, http);
    ctx.reader = state.reader;
    ctx.command = state.command ?? null;
    return ctx;
  }

  async fetch(session, req, w, http) {
    const state = this.getReader(session, req);
    await this.hooked(this.readerContext(HookOperation.Fetch, session, state, http), async () => {
      w.field(F.FetchRRows);
      const end = await this.writeRows(w, state, req.getInt32(F.FetchMaxRows, 100), req.getInt32(F.FetchMaxBytes, 256 * 1024));
      w.fieldBool(F.FetchREndOfResult, end);
      writePendingError(w, F.FetchRPendingError, state);
    }, { canTakeOver: false });
  }

  async nextResult(session, req, w, http) {
    const state = this.getReader(session, req);
    await this.hooked(this.readerContext(HookOperation.NextResult, session, state, http), async () => {
      if (await state.reader.nextResult()) {
        w.fieldBool(F.NextRHasResult, true);
        w.field(F.NextRResult);
        await this.writeResultSet(w, state, req.getInt32(F.FetchMaxRows, 100), req.getInt32(F.FetchMaxBytes, 256 * 1024));
        return true;
      }
      w.fieldBool(F.NextRHasResult, false);
      const recordsAffected = await this.closeState(session, state);
      w.fieldInt32(F.NextRRecordsAffected, recordsAffected);
      writeOutputs(w, F.NextROutputs, state.parameters);
      return false;
    }, { canTakeOver: false });
  }

  async closeReader(session, req, w, http) {
    const id = req.getInt32(F.ReaderId, 0);
    const state = session.readers.get(id);
    if (!state) return;
    await this.hooked(this.readerContext(HookOperation.CloseReader, session, state, http), async () => {
      const recordsAffected = await this.closeState(session, state);
      w.fieldInt32(F.CloseRRecordsAffected, recordsAffected);
      writeOutputs(w, F.CloseROutputs, state.parameters);
    }, { canTakeOver: false });
  }

  async closeState(session, state) {
    session.readers.delete(state.id);
    await state.close();
    return state.reader.recordsAffected ?? -1;
  }

  async readerSchema(session, req, w, http) {
    const state = this.getReader(session, req);
    const columns = req.getInt32(F.ReaderSchemaKind, 1) === 2;
    const ctx = this.readerContext(HookOperation.ReaderSchema, session, state, http);
    const result = await this.hooked(ctx, async () => (columns ? state.reader.columnSchema() : state.reader.schemaTable()));
    if (columns) {
      if (!Array.isArray(result)) {
        throw invalidOperation(`The DbProxy hooks of operation readerSchema produced a result of type ${describe(result)}; expected an array of columns.`);
      }
      w.field(F.SchemaRColumns);
      w.beginList(result.length);
      for (const c of result) writeColumn(w, c);
      return;
    }
    w.field(F.SchemaRTable);
    if (result == null) w.writeNull();
    else w.writeTable(asTable(result, HookOperation.ReaderSchema));
  }

  // ------------------------------------------------------------------ transactions

  async begin(session, req, w, http) {
    const ctx = this.context(HookOperation.BeginTransaction, session, http);
    ctx.isolationLevel = req.getInt32(F.BeginIsolationLevel, -1);
    const result = await this.hooked(ctx, () => session.connection.begin(isolationLevelOf(ctx.isolationLevel)));
    if (!result || typeof result.isolationLevel !== 'number') {
      throw invalidOperation(
        `The DbProxy hooks of operation beginTransaction produced a result of type ${describe(result)}; expected { isolationLevel, supportsSavepoints }.`,
      );
    }
    session.transactionId = session.nextId();
    w.fieldInt32(F.BeginRTransactionId, session.transactionId);
    w.fieldInt32(F.BeginRIsolationLevel, result.isolationLevel);
    w.fieldBool(F.BeginRSupportsSavepoints, !!result.supportsSavepoints);
  }

  currentTransaction(session, req) {
    const id = req.getInt32(F.TxId, 0);
    if (!session.connection.inTransaction || session.transactionId === 0 || id !== session.transactionId) {
      throw invalidOperation('This transaction has completed; it is no longer usable.');
    }
  }

  /** Commit or rollback of the whole transaction. Handled by a hook means the hook ended it itself. */
  async endTransaction(session, req, commit, http) {
    this.currentTransaction(session, req);
    const conn = session.connection;
    const ctx = this.context(commit ? HookOperation.Commit : HookOperation.Rollback, session, http);
    try {
      await this.hooked(ctx, () => (commit ? conn.commit() : conn.rollback()));
    } finally {
      // a failed (or refused) commit still ends the transaction, as disposing the DbTransaction does natively
      session.transactionId = 0;
      if (conn.inTransaction) {
        try {
          await conn.rollback();
        } catch {
          // the connection reports its own state on the next operation
        }
      }
    }
  }

  async rollback(session, req, http) {
    const savepoint = req.getString(F.RollbackSavepoint);
    if (savepoint == null) return this.endTransaction(session, req, false, http);
    this.currentTransaction(session, req);
    const ctx = this.context(HookOperation.Rollback, session, http);
    ctx.savepointName = savepoint;
    await this.hooked(ctx, () => session.connection.rollbackTo(ctx.savepointName));
  }

  async savepoint(session, req, http) {
    this.currentTransaction(session, req);
    const name = req.getString(F.SavepointName);
    if (name == null) throw new ProtocolError('savepoint without name');
    const ctx = this.context(HookOperation.Savepoint, session, http);
    ctx.savepointName = name;
    const release = req.getInt32(F.SavepointAction, 1) === 2;
    await this.hooked(ctx, () => (release ? session.connection.release(ctx.savepointName) : session.connection.save(ctx.savepointName)));
  }

  // ------------------------------------------------------------------ misc

  async getSchema(session, req, w, http) {
    const ctx = this.context(HookOperation.GetSchema, session, http);
    ctx.schemaCollection = req.getString(F.GetSchemaCollection);
    const list = req.getList(F.GetSchemaRestrictions);
    ctx.schemaRestrictions = list ? list.map((v) => (v && v.t === Tag.String ? v.v : null)) : null;
    const result = await this.hooked(ctx, () => session.connection.getSchema(ctx.schemaCollection, ctx.schemaRestrictions));
    w.field(F.GetSchemaRTable);
    w.writeTable(asTable(result, HookOperation.GetSchema));
  }

  async changeDatabase(session, req, w, http) {
    const name = req.getString(F.Database);
    if (name == null) throw new ProtocolError('change-database without database');
    const ctx = this.context(HookOperation.ChangeDatabase, session, http);
    ctx.databaseName = name;
    const result = await this.hooked(ctx, async () => {
      if (!session.target.allowChangeDatabase) throw new TargetError('Changing the database is not allowed for this target.');
      await session.connection.changeDatabase(String(ctx.databaseName));
      return session.connection.database;
    });
    w.fieldString(F.Database, typeof result === 'string' ? result : session.connection.database);
  }
}

const MODE_NAMES = { [ExecuteMode.NonQuery]: 'nonQuery', [ExecuteMode.Scalar]: 'scalar', [ExecuteMode.Reader]: 'reader' };

/** The provider-facing parameters of the hooks' view (hooks may add plain { name, value, ... } objects). */
function providerParameters(list) {
  if (!Array.isArray(list)) throw invalidOperation('command.parameters must be an array.');
  return list.map((p) => (p instanceof HookParameter ? p : new HookParameter(p ?? {})).internal);
}

function errorBody(err, options) {
  const w = new WireWriter(256);
  w.beginStruct();
  writeError(w, err, options);
  w.endStruct();
  return Buffer.from(w.toBuffer());
}

// ---------------------------------------------------------------------- helpers

function clampInt(v) {
  return Math.min(v, 0x7fffffff);
}

function simpleError(kind, message) {
  const w = new WireWriter(128);
  w.beginStruct();
  w.field(F.Error);
  writeInfo(w, { kind, message });
  w.endStruct();
  return Buffer.from(w.toBuffer());
}

function writeDialect(w, d) {
  w.beginStruct();
  w.fieldString(F.DialectQuotePrefix, d.quotePrefix);
  w.fieldString(F.DialectQuoteSuffix, d.quoteSuffix);
  w.fieldString(F.DialectParameterMarker, d.parameterMarker ?? '@');
  w.fieldBool(F.DialectSupportsNamedParameters, d.supportsNamedParameters ?? true);
  w.fieldBool(F.DialectSupportsSavepoints, d.supportsSavepoints ?? true);
  w.fieldBool(F.DialectCanCreateBatch, !!d.canCreateBatch);
  w.fieldString(F.DialectCatalogSeparator, d.catalogSeparator ?? '.');
  w.fieldString(F.DialectSchemaSeparator, d.schemaSeparator ?? '.');
  w.endStruct();
}

function writeNotices(w, session) {
  const notices = session.connection.takeNotices?.() ?? [];
  if (notices.length === 0) return;
  w.field(F.Notices);
  w.beginList(notices.length);
  for (const n of notices) writeInfo(w, { ...n, kind: ErrorKinds.Notice }, false);
}

function writePendingError(w, field, state) {
  const e = state.pendingError;
  if (!e) return;
  state.pendingError = null;
  w.field(field);
  writeErrorStruct(w, e);
}

/** Decodes the parameter list of an execute request (PROTOCOL.md 6.8.1). */
export function decodeParameters(list) {
  if (!list || list.length === 0) return [];
  return list.map((s, index) => {
    if (!s || typeof s.getString !== 'function') throw new ProtocolError('Invalid parameter entry.');
    const p = {
      index,
      name: s.getString(F.ParamName) ?? '',
      direction: s.getInt32(F.ParamDirection, Direction.Input),
      dbType: s.has(F.ParamDbType) ? s.getInt32(F.ParamDbType) : undefined,
      size: s.getInt32(F.ParamSize, 0),
      precision: s.getInt32(F.ParamPrecision, 0),
      scale: s.getInt32(F.ParamScale, 0),
      isNullable: s.getBool(F.ParamIsNullable),
      value: s.has(F.ParamValue) ? s.get(F.ParamValue) : undefined,
      dataTypeName: s.getString(F.ParamDataTypeName),
    };
    // Output values default to what the application sent; providers overwrite them as their driver would.
    p.outValue = p.value;
    return p;
  });
}

function writeOutputs(w, field, parameters) {
  let count = 0;
  for (const p of parameters) if (p.direction !== Direction.Input && p.index >= 0) count++;
  if (count === 0) return;
  w.field(field);
  w.beginList(count);
  for (const p of parameters) {
    if (p.direction === Direction.Input || p.index < 0) continue;
    w.beginStruct();
    w.fieldInt32(F.OutIndex, p.index);
    if (p.outValue !== undefined) w.fieldValue(F.OutValue, p.outValue);
    w.endStruct();
  }
}

function writeColumn(w, c) {
  w.beginStruct();
  w.fieldString(F.ColColumnName, c.ColumnName);
  if (c.ColumnOrdinal != null) w.fieldInt32(F.ColColumnOrdinal, c.ColumnOrdinal);
  if (c.ColumnSize != null) w.fieldInt32(F.ColColumnSize, c.ColumnSize);
  if (c.NumericPrecision != null) w.fieldInt32(F.ColNumericPrecision, c.NumericPrecision);
  if (c.NumericScale != null) w.fieldInt32(F.ColNumericScale, c.NumericScale);
  if (c.DataType != null) {
    w.field(F.ColDataType);
    w.writeTypeRef(c.DataType);
  }
  w.fieldString(F.ColDataTypeName, c.DataTypeName);
  const bool = (id, v) => {
    if (v != null) w.fieldBool(id, !!v);
  };
  bool(F.ColAllowDBNull, c.AllowDBNull);
  w.fieldString(F.ColBaseCatalogName, c.BaseCatalogName);
  w.fieldString(F.ColBaseColumnName, c.BaseColumnName);
  w.fieldString(F.ColBaseSchemaName, c.BaseSchemaName);
  w.fieldString(F.ColBaseServerName, c.BaseServerName);
  w.fieldString(F.ColBaseTableName, c.BaseTableName);
  bool(F.ColIsAliased, c.IsAliased);
  bool(F.ColIsAutoIncrement, c.IsAutoIncrement);
  bool(F.ColIsExpression, c.IsExpression);
  bool(F.ColIsHidden, c.IsHidden);
  bool(F.ColIsIdentity, c.IsIdentity);
  bool(F.ColIsKey, c.IsKey);
  bool(F.ColIsLong, c.IsLong);
  bool(F.ColIsReadOnly, c.IsReadOnly);
  bool(F.ColIsUnique, c.IsUnique);
  w.fieldString(F.ColUdtAssemblyQualifiedName, c.UdtAssemblyQualifiedName);
  w.endStruct();
}

export function normalizeAddress(a) {
  if (!a) return undefined;
  a = String(a);
  if (a.startsWith('::ffff:') && net.isIPv4(a.slice(7))) return a.slice(7);
  return a;
}

export function isLoopback(a) {
  if (!a) return false;
  if (a === '::1') return true;
  if (net.isIPv4(a)) return a.startsWith('127.');
  return false;
}

/** "1.2.3.4:5678" → "1.2.3.4", "[::1]:80" → "::1" (X-Forwarded-For entries may carry ports). */
function stripPort(a) {
  const bracketed = /^\[([^\]]+)\](?::\d+)?$/.exec(a);
  if (bracketed) return bracketed[1];
  const v4 = /^(\d{1,3}(?:\.\d{1,3}){3}):\d+$/.exec(a);
  return v4 ? v4[1] : a;
}

export { SessionError };
