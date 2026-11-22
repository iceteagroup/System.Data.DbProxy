// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Numbered requests (capability 'replay', PROTOCOL.md 5.4): resends are answered from the replay cache and run once.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { startServer, TestConnection } from './helpers/client.js';
import { MAX_REPLAY_ENTRIES } from '../src/sessions.js';

async function withServer(body) {
  const s = await startServer();
  try {
    await body(s);
  } finally {
    await s.close();
  }
}

const count = (c) => c.scalar('SELECT COUNT(*) FROM t');

test('replay is offered only when the client asks for it', () =>
  withServer(async ({ url }) => {
    const plain = await TestConnection.open(url);
    assert.deepEqual(plain.capabilities, []);
    const numbered = await TestConnection.open(url, { capabilities: ['replay', 'batch', 'unknown'] });
    assert.deepEqual(numbered.capabilities, ['replay']);
    await plain.close();
    await numbered.close();
  }));

test('a resent open (same nonce) returns the same session and runs the open hooks once', () =>
  withServer(async ({ url, hooks, service }) => {
    let opens = 0;
    hooks.before(['open'], () => {
      opens++;
    });
    const nonce = crypto.randomBytes(16);
    const a = await TestConnection.open(url, { capabilities: ['replay'], nonce });
    const b = await TestConnection.open(url, { capabilities: ['replay'], nonce });
    assert.deepEqual(b.id, a.id);
    assert.deepEqual(b.token, a.token);
    assert.equal(opens, 1);
    assert.equal(service.sessions.count, 1);
    // another nonce is another Open() call
    const c = await TestConnection.open(url, { capabilities: ['replay'], nonce: crypto.randomBytes(16) });
    assert.notDeepEqual(c.id, a.id);
    assert.equal(opens, 2);
    await a.close();
    await c.close();
  }));

test('a resent request gets the stored response and runs (with its hooks) once', () =>
  withServer(async ({ url, hooks }) => {
    let executes = 0;
    hooks.before(['execute'], () => {
      executes++;
    });
    const c = await TestConnection.open(url, { capabilities: ['replay'] });
    await c.numbered(1, 0, () => c.nonQuery('CREATE TABLE t (id int)'));
    const first = await c.numbered(2, 1, () => c.nonQuery('INSERT INTO t VALUES (1)'));
    const resent = await c.numbered(2, 1, () => c.nonQuery('INSERT INTO t VALUES (1)'));
    assert.equal(first, 1);
    assert.equal(resent, 1);
    assert.equal(await c.numbered(3, 2, () => count(c)), 1n);
    assert.equal(executes, 3);
    // scalars and errors are replayed as they were answered
    const err1 = await c.numbered(4, 3, () => c.scalar('SELEC 1')).catch((e) => e);
    const err2 = await c.numbered(4, 3, () => c.scalar('SELEC 1')).catch((e) => e);
    assert.equal(err1.kind, 'database');
    assert.equal(err2.message, err1.message);
    assert.equal(executes, 4); // the failing statement ran once
    await c.close();
  }));

test('a resend waits for the original that is still running', () =>
  withServer(async ({ url, hooks }) => {
    let executes = 0;
    hooks.before(['execute'], async (ctx) => {
      executes++;
      if (ctx.command.text.startsWith('INSERT')) await new Promise((r) => setTimeout(r, 300));
    });
    const c = await TestConnection.open(url, { capabilities: ['replay'] });
    await c.numbered(1, 0, () => c.nonQuery('CREATE TABLE t (id int)'));
    c.numbering = { seq: 2, ack: 1 };
    const original = c.nonQuery('INSERT INTO t VALUES (1)'); // still running when the resend arrives
    await new Promise((r) => setTimeout(r, 50));
    const resend = c.nonQuery('INSERT INTO t VALUES (1)');
    c.numbering = null;
    assert.deepEqual(await Promise.all([original, resend]), [1, 1]);
    assert.equal(await c.numbered(3, 2, () => count(c)), 1n);
    assert.equal(executes, 3);
    await c.close();
  }));

test('acknowledged responses are dropped; the cache is bounded', () =>
  withServer(async ({ url, service }) => {
    const c = await TestConnection.open(url, { capabilities: ['replay'] });
    const session = [...service.sessions.sessions.values()][0];
    await c.numbered(1, 0, () => c.nonQuery('CREATE TABLE t (id int)'));
    await c.numbered(2, 1, () => c.nonQuery('INSERT INTO t VALUES (1)'));
    assert.deepEqual([...session.replayCache.keys()], [2n]);
    // a client that sends ack = 2 has the response of seq 2: a later request with seq 2 is new (runs again)
    await c.numbered(2, 2, () => c.nonQuery('INSERT INTO t VALUES (1)'));
    assert.equal(await c.numbered(3, 2, () => count(c)), 2n);
    // without acknowledgements, only the most recent entries are kept
    for (let seq = 10; seq < 10 + 2 * MAX_REPLAY_ENTRIES; seq++) await c.numbered(seq, 3, () => c.scalar('SELECT 1'));
    assert.equal(session.replayCache.size, MAX_REPLAY_ENTRIES);
    assert.equal([...session.replayCache.keys()].sort((a, b) => (a < b ? -1 : 1))[0], BigInt(10 + MAX_REPLAY_ENTRIES));
    await c.close();
  }));

test('a session without replay ignores sequence numbers', () =>
  withServer(async ({ url }) => {
    const c = await TestConnection.open(url);
    await c.numbered(1, 0, () => c.nonQuery('CREATE TABLE t (id int)'));
    await c.numbered(2, 1, () => c.nonQuery('INSERT INTO t VALUES (1)'));
    await c.numbered(2, 1, () => c.nonQuery('INSERT INTO t VALUES (1)'));
    assert.equal(await count(c), 2n);
    await c.close();
  }));

test('a resend with another session token is not answered from the cache', () =>
  withServer(async ({ url }) => {
    const c = await TestConnection.open(url, { capabilities: ['replay'] });
    await c.numbered(1, 0, () => c.scalar('SELECT 42'));
    const stranger = Object.assign(Object.create(TestConnection.prototype), c, { token: Buffer.alloc(32, 1) });
    const e = await stranger.numbered(1, 0, () => stranger.scalar('SELECT 42')).catch((x) => x);
    assert.equal(e.kind, 'session');
    await c.close();
  }));
