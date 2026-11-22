// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Sessions (docs/PROTOCOL.md section 5): one real database connection, its transaction and open readers.

import crypto from 'node:crypto';
import { SessionError, LimitError } from './errors.js';

/** Most unacknowledged responses a session keeps for resends (a correct client has at most two requests in flight). */
export const MAX_REPLAY_ENTRIES = 8;
/** Open nonces kept at most, and for how long (PROTOCOL.md 5.4: at least 2 minutes). */
export const MAX_OPEN_NONCES = 10000;
export const OPEN_NONCE_TTL_MS = 2 * 60 * 1000;

/** A response that may still be in the making: { promise, resolve, reject }. Its rejection never goes unhandled. */
export function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  promise.catch(() => {});
  return { promise, resolve, reject };
}

/** One DbProxy session. */
export class Session {
  constructor(id, token, clientAddress, target, connection, { userName = null, items = new Map() } = {}) {
    this.id = id;
    this.key = id.toString('hex');
    this.tokenHash = crypto.createHash('sha256').update(token).digest();
    this.clientAddress = clientAddress;
    this.target = target;
    this.connection = connection; // provider connection
    this.userName = userName;
    this.items = items; // hooks' per-session state
    this.operationAbort = null; // AbortController of the running operation
    this.transactionId = 0;
    this.readers = new Map();
    this.nextIdValue = 0;
    this.busy = 0;
    this.lastActivity = Date.now();
    this.disposed = false;
    this.queue = Promise.resolve();
    this.locked = false;
    /** The client negotiated numbered requests (capability 'replay'). */
    this.replay = false;
    this.replayCache = new Map(); // seq (bigint) -> deferred response
  }

  /**
   * Claims a sequence number (PROTOCOL.md 5.4): the first claim runs the request ({ isNew: true }); a resend gets the
   * entry of the first, whose promise yields its response once the original has finished. Entries with seq <= ack
   * are dropped first; at most MAX_REPLAY_ENTRIES are kept (the oldest go first).
   */
  claimSequence(seq, ack) {
    for (const key of [...this.replayCache.keys()]) if (key <= ack) this.replayCache.delete(key);
    const existing = this.replayCache.get(seq);
    if (existing) return { isNew: false, entry: existing };
    const entry = deferred();
    this.replayCache.set(seq, entry);
    while (this.replayCache.size > MAX_REPLAY_ENTRIES) {
      let oldest = null;
      for (const key of this.replayCache.keys()) if (oldest === null || key < oldest) oldest = key;
      this.replayCache.delete(oldest);
    }
    return { isNew: true, entry };
  }

  get diagnosticId() {
    return this.key.slice(0, 8);
  }

  nextId() {
    this.nextIdValue = (this.nextIdValue + 1) | 0;
    if (this.nextIdValue <= 0) this.nextIdValue = 1;
    return this.nextIdValue;
  }

  verifyToken(token) {
    if (!token || token.length !== 32) return false;
    const h = crypto.createHash('sha256').update(token).digest();
    return crypto.timingSafeEqual(h, this.tokenHash);
  }

  touch() {
    this.lastActivity = Date.now();
  }

  isIdleFor(ms) {
    return this.busy === 0 && !this.locked && Date.now() - this.lastActivity > ms;
  }

  /** Runs fn with the session's connection to itself (operations are serialised in arrival order). */
  run(fn) {
    this.busy++;
    this.touch();
    const result = this.queue.then(async () => {
      this.locked = true;
      try {
        if (this.disposed) throw new SessionError();
        return await fn();
      } finally {
        this.locked = false;
      }
    });
    this.queue = result.then(
      () => undefined,
      () => undefined,
    );
    return result.finally(() => {
      this.touch();
      this.busy--;
    });
  }

  async dispose() {
    if (this.disposed) return;
    this.disposed = true;
    for (const r of this.readers.values()) {
      try {
        await r.close();
      } catch {
        // closing anyway
      }
    }
    this.readers.clear();
    try {
      await this.connection.close();
    } catch {
      // the connection is gone either way
    }
  }
}

/** Holds the sessions and enforces session limits. */
export class SessionManager {
  constructor(config, logger) {
    this.config = config;
    this.logger = logger;
    this.sessions = new Map();
    this.perClient = new Map();
    this.reserved = 0; // open sessions + opens in progress
    this.openAttempts = new Map();
    this.timer = null;
    /** Called (awaited, never throwing) after a session was removed: (session, reason). */
    this.onSessionEnded = null;
    this.opens = new Map(); // open nonce (hex) -> { entry, expires }
  }

  /**
   * Claims an open nonce (PROTOCOL.md 5.4): a resent open (lost response) gets the response of the first, i.e. the
   * same session. Past MAX_OPEN_NONCES a nonce is not remembered (a resend then opens a second session, which the
   * idle timeout closes).
   */
  claimOpen(nonce) {
    const key = nonce.toString('hex');
    const existing = this.opens.get(key);
    if (existing && existing.expires >= Date.now()) return { isNew: false, entry: existing.entry };
    const entry = deferred();
    if (this.opens.size < MAX_OPEN_NONCES || existing) this.opens.set(key, { entry, expires: Date.now() + OPEN_NONCE_TTL_MS });
    return { isNew: true, entry };
  }

  /** Finds a session without throwing (replay bookkeeping happens before normal processing). */
  tryFind(id, token, address) {
    try {
      return this.find(id, token, address);
    } catch {
      return null;
    }
  }

  get count() {
    return this.sessions.size;
  }

  static newId() {
    return crypto.randomBytes(16);
  }

  static newToken() {
    return crypto.randomBytes(32);
  }

  clientKey(address) {
    return address ?? 'unknown';
  }

  /** Counts an open attempt; LimitError (HTTP 429) above limits.maxOpenAttemptsPerMinute (0 = unlimited). */
  countOpenAttempt(address) {
    const max = this.config.limits.maxOpenAttemptsPerMinute;
    if (!max) return;
    const window = Math.floor(Date.now() / 60000);
    const key = this.clientKey(address);
    const e = this.openAttempts.get(key);
    const entry = e && e.window === window ? { window, count: e.count + 1 } : { window, count: 1 };
    this.openAttempts.set(key, entry);
    if (this.openAttempts.size > 10000) {
      for (const [k, v] of this.openAttempts) if (v.window < window) this.openAttempts.delete(k);
    }
    if (entry.count > max) throw new LimitError('Too many connection attempts from this client address; try again later.', 429);
  }

  /** Reserves a session slot for a client address (HTTP 429 when a limit is reached). */
  reserve(address) {
    const limits = this.config.limits;
    if (this.reserved >= limits.maxSessions) {
      throw new LimitError('The DbProxy service has reached its maximum number of sessions.', 429);
    }
    const key = this.clientKey(address);
    const n = (this.perClient.get(key) ?? 0) + 1;
    if (n > limits.maxSessionsPerClient) {
      throw new LimitError('Too many DbProxy sessions are open from this client address.', 429);
    }
    this.perClient.set(key, n);
    this.reserved++;
  }

  release(address) {
    this.reserved = Math.max(0, this.reserved - 1);
    const key = this.clientKey(address);
    const n = (this.perClient.get(key) ?? 0) - 1;
    if (n <= 0) this.perClient.delete(key);
    else this.perClient.set(key, n);
  }

  add(session) {
    this.sessions.set(session.key, session);
  }

  /** Finds a session; unknown id, wrong token and (optionally) other address are indistinguishable. */
  find(id, token, address) {
    if (!id || id.length !== 16) {
      // constant work regardless of the outcome
      crypto.createHash('sha256').update(token ?? Buffer.alloc(0)).digest();
      throw new SessionError();
    }
    const s = this.sessions.get(id.toString('hex'));
    if (!s || s.disposed) {
      crypto.createHash('sha256').update(token ?? Buffer.alloc(0)).digest();
      throw new SessionError();
    }
    if (!s.verifyToken(token)) throw new SessionError();
    if (this.config.bindSessionsToClientAddress && s.clientAddress !== address) throw new SessionError();
    return s;
  }

  async remove(session, reason) {
    let removed = false;
    if (this.sessions.get(session.key) === session) {
      this.sessions.delete(session.key);
      this.release(session.clientAddress);
      removed = true;
      this.logger.info(`DbProxy session ${session.diagnosticId} on target ${session.target.name} closed (${reason}).`);
    }
    await session.dispose();
    if (removed && this.onSessionEnded) {
      try {
        await this.onSessionEnded(session, reason);
      } catch (e) {
        this.logger.error(`DbProxy session-ended notification failed for session ${session.diagnosticId}.`, e);
      }
    }
  }

  startSweeper() {
    const periodMs = Math.min(15, Math.max(1, Math.floor(this.config.idleTimeoutSeconds / 4))) * 1000;
    this.timer = setInterval(() => {
      // nothing escapes the sweeper
      try {
        this.sweep().catch((e) => this.logger.error('DbProxy session sweep failed.', e));
      } catch (e) {
        this.logger.error('DbProxy session sweep failed.', e);
      }
    }, periodMs);
    this.timer.unref();
  }

  async sweep() {
    const now = Date.now();
    for (const [key, v] of this.opens) if (v.expires < now) this.opens.delete(key);
    const idleMs = Math.max(1, this.config.idleTimeoutSeconds) * 1000;
    for (const s of [...this.sessions.values()]) {
      if (s.isIdleFor(idleMs)) {
        // take the session's lock so that no operation starts while it is being closed
        await s.run(async () => {
          if (Date.now() - s.lastActivity >= 0) await this.remove(s, 'idle timeout');
        }).catch((e) => this.logger.error(`DbProxy could not close idle session ${s.diagnosticId}.`, e));
      }
    }
  }

  async closeAll() {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    await Promise.all([...this.sessions.values()].map((s) => this.remove(s, 'server shutdown').catch(() => {})));
  }
}
