// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Security-relevant behaviour of the service (docs/SECURITY.md): limits, session binding, transport rules,
// configuration refusals, TLS.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import https from 'node:https';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { startServer, sqliteConfig, TestConnection, ProxyError } from './helpers/client.js';
import { DbProxyService } from '../src/service.js';
import { createServer } from '../src/http.js';
import { normalizeConfig, ConfigError } from '../src/config.js';
import { silentLogger } from '../src/logger.js';
import { WireWriter, decodeBody } from '../src/protocol/wire.js';
import { CONTENT_TYPE, F } from '../src/protocol/constants.js';

async function expectError(promise, check) {
  try {
    await promise;
  } catch (e) {
    assert.ok(e instanceof ProxyError, String(e));
    check(e);
    return;
  }
  assert.fail('expected an error');
}

function body(build) {
  const w = new WireWriter(64);
  w.beginStruct();
  build(w);
  w.endStruct();
  return Buffer.from(w.toBuffer());
}

const request = (service, op, payload, extra = {}) =>
  service.handle({
    method: 'POST',
    subPath: `/v1/${op}`,
    headers: { 'content-type': CONTENT_TYPE },
    remoteAddress: '127.0.0.1',
    encrypted: false,
    readBody: async () => payload,
    ...extra,
  });

test('sessions per client address are limited (HTTP 429) and released on close', async () => {
  const s = await startServer(sqliteConfig({ limits: { maxSessionsPerClient: 2 } }));
  try {
    const a = await TestConnection.open(s.url);
    const b = await TestConnection.open(s.url);
    await expectError(TestConnection.open(s.url), (e) => {
      assert.equal(e.kind, 'limit');
      assert.equal(e.status, 429);
    });
    await a.close();
    const c = await TestConnection.open(s.url);
    await b.close();
    await c.close();
  } finally {
    await s.close();
  }
});

test('open readers per session are limited', async () => {
  const s = await startServer(sqliteConfig({ limits: { maxOpenReadersPerSession: 1 } }));
  try {
    const c = await TestConnection.open(s.url);
    await c.execute('SELECT 1 UNION ALL SELECT 2', { mode: 3, maxRows: 1 });
    await expectError(c.execute('SELECT 1', { mode: 3 }), (e) => assert.equal(e.kind, 'limit'));
    await c.close();
  } finally {
    await s.close();
  }
});

test('open attempts per client address and minute are limited when configured', async () => {
  const s = await startServer(sqliteConfig({ limits: { maxOpenAttemptsPerMinute: 2 } }));
  try {
    await expectError(TestConnection.open(s.url, { target: 'nope' }), (e) => assert.equal(e.kind, 'target'));
    const c = await TestConnection.open(s.url);
    await expectError(TestConnection.open(s.url), (e) => assert.equal(e.status, 429));
    await c.close();
  } finally {
    await s.close();
  }
});

test('a wrong token and an unknown session id get the same answer', async () => {
  const s = await startServer();
  try {
    const c = await TestConnection.open(s.url);
    const wrongToken = Object.assign(Object.create(TestConnection.prototype), c, { token: Buffer.alloc(32, 7) });
    const unknownId = Object.assign(Object.create(TestConnection.prototype), c, { id: Buffer.alloc(16, 7) });
    const messages = [];
    for (const conn of [wrongToken, unknownId]) {
      await expectError(conn.scalar('SELECT 1'), (e) => messages.push(`${e.status} ${e.kind} ${e.message}`));
    }
    assert.equal(messages[0], messages[1]);
    assert.equal(await c.scalar('SELECT 1'), 1n);
    await c.close();
  } finally {
    await s.close();
  }
});

test('sessions can be bound to the address that opened them', async () => {
  const service = new DbProxyService(sqliteConfig({ bindSessionsToClientAddress: true }), { logger: silentLogger });
  try {
    const opened = decodeBody((await request(service, 'open', body((w) => w.fieldString(F.OpenTarget, 'lite')))).body);
    const id = opened.getBinary(F.OpenRConnectionId);
    const token = opened.getBinary(F.OpenRToken);
    const ping = body((w) => {
      w.fieldBinary(F.ConnectionId, id);
      w.fieldBinary(F.Token, token);
    });
    const same = decodeBody((await request(service, 'ping', ping)).body);
    assert.ok(!same.has(F.Error));
    // another loopback address (allowed transport, different client)
    const other = decodeBody((await request(service, 'ping', ping, { remoteAddress: '127.0.0.2' })).body);
    assert.equal(other.get(F.Error).getString(F.ErrKind), 'session');
  } finally {
    await service.close();
  }
});

test('plain HTTP is refused unless from loopback with allowInsecureLoopback; trusted proxies may vouch for HTTPS', async () => {
  const strict = new DbProxyService(sqliteConfig({ allowInsecureLoopback: false, trustedProxies: ['10.0.0.5'] }), { logger: silentLogger });
  const loose = new DbProxyService(sqliteConfig({ allowInsecureLoopback: true }), { logger: silentLogger });
  try {
    const get = (service, extra) => service.handle({ method: 'GET', subPath: '/', headers: {}, remoteAddress: '127.0.0.1', encrypted: false, readBody: async () => null, ...extra });
    assert.equal((await get(strict, {})).status, 403);
    assert.equal((await get(strict, { encrypted: true })).status, 200);
    assert.equal((await get(strict, { remoteAddress: '10.0.0.5', headers: { 'x-forwarded-proto': 'https' } })).status, 200);
    assert.equal((await get(strict, { remoteAddress: '10.0.0.6', headers: { 'x-forwarded-proto': 'https' } })).status, 403);
    assert.equal((await get(strict, { remoteAddress: '10.0.0.5', headers: { 'x-forwarded-proto': 'http' } })).status, 403);
    assert.equal((await get(loose, {})).status, 200);
    assert.equal((await get(loose, { remoteAddress: '192.168.1.9' })).status, 403);
    assert.equal((await get(loose, { remoteAddress: '::ffff:127.0.0.1' })).status, 200);
    const op = await request(strict, 'open', body((w) => w.fieldString(F.OpenTarget, 'lite')));
    assert.equal(op.status, 403);
  } finally {
    await strict.close();
    await loose.close();
  }
});

test('trusted proxies may be given as networks (containers whose proxy address is not fixed)', async () => {
  const service = new DbProxyService(sqliteConfig({ allowInsecureLoopback: false, trustedProxies: ['172.16.0.0/12', 'fd00::/8'] }), { logger: silentLogger });
  try {
    const get = (remoteAddress) => service.handle({ method: 'GET', subPath: '/', headers: { 'x-forwarded-proto': 'https' }, remoteAddress, encrypted: false, readBody: async () => null });
    assert.equal((await get('172.18.0.3')).status, 200);
    assert.equal((await get('::ffff:172.31.255.254')).status, 200);
    assert.equal((await get('fd00::17')).status, 200);
    assert.equal((await get('172.32.0.1')).status, 403);
    assert.equal((await get('10.0.0.5')).status, 403);
  } finally {
    await service.close();
  }
});

test('behind a trusted proxy, limits and hooks use the X-Forwarded-For client address', async () => {
  const service = new DbProxyService(sqliteConfig({ allowInsecureLoopback: false, trustedProxies: ['10.0.0.5'], limits: { maxSessionsPerClient: 1 } }), {
    logger: silentLogger,
  });
  const seen = [];
  service.hooks.before(['open'], (ctx) => {
    seen.push(ctx.clientAddress);
  });
  try {
    const open = (forwardedFor) =>
      request(service, 'open', body((w) => w.fieldString(F.OpenTarget, 'lite')), {
        remoteAddress: '::ffff:10.0.0.5',
        headers: { 'content-type': CONTENT_TYPE, 'x-forwarded-proto': 'https', 'x-forwarded-for': forwardedFor },
      });
    assert.equal((await open('203.0.113.7')).status, 200);
    assert.equal((await open('198.51.100.1, 203.0.113.7:4711')).status, 429); // same client (last entry), limit 1
    assert.equal((await open('[2001:db8::1]:443')).status, 200); // another client
    assert.deepEqual(seen, ['203.0.113.7', '2001:db8::1']); // the limit is checked before the Open hooks
  } finally {
    await service.close();
  }
});

test('configuration: credentials and unsafe allow-listed keywords are refused at startup', () => {
  const base = sqliteConfig();
  assert.throws(
    () => normalizeConfig({ ...base, targets: { pg: { provider: 'postgresql', connection: { host: 'h', password: 'x' } } } }),
    ConfigError,
  );
  for (const keyword of ['Host', 'Data Source', 'User ID', 'Password', 'Integrated Security', 'AttachDbFilename']) {
    assert.throws(
      () => normalizeConfig({ ...base, targets: { pg: { provider: 'postgresql', connection: { host: 'h' }, allowedOptions: [keyword] } } }),
      ConfigError,
      keyword,
    );
  }
  assert.doesNotThrow(() =>
    normalizeConfig({ ...base, targets: { pg: { provider: 'postgresql', connection: { host: 'h' }, allowedOptions: ['Host'], allowUnsafeOptions: true } } }),
  );
});

test('options outside the allow-list are refused', async () => {
  const s = await startServer(sqliteConfig({ targets: { lite: { provider: 'sqlite', connection: { file: ':memory:' }, allowedOptions: ['Foreign Keys'] } } }));
  try {
    const open = (key) =>
      import('./helpers/client.js').then(({ post }) =>
        post(s.url, 'open', (w) => {
          w.fieldString(F.OpenTarget, 'lite');
          w.field(F.OpenOptions);
          w.beginList(1);
          w.beginStruct();
          w.fieldString(F.KvKey, key);
          w.fieldString(F.KvValue, 'true');
          w.endStruct();
        }),
      );
    await open('foreign keys'); // allowed (keyword matching is case-insensitive)
    await expectError(open('Recursive Triggers'), (e) => {
      assert.equal(e.kind, 'target');
      assert.match(e.message, /Recursive Triggers/);
    });
  } finally {
    await s.close();
  }
});

let opensslAvailable = true;
try {
  execFileSync('openssl', ['version'], { stdio: 'ignore' });
} catch {
  opensslAvailable = false;
}

test('TLS: the standalone server serves HTTPS with the configured certificate', { skip: !opensslAvailable && 'openssl not available' }, async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dbproxy-tls-'));
  try {
    const key = path.join(dir, 'key.pem');
    const cert = path.join(dir, 'cert.pem');
    execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', key, '-out', cert, '-days', '1', '-subj', '/CN=localhost'], { stdio: 'ignore' });
    const config = normalizeConfig({ ...sqliteConfig({ allowInsecureLoopback: false }), tls: { cert: 'cert.pem', key: 'key.pem' } }, dir);
    const server = createServer(config, { logger: silentLogger });
    const address = await server.listen(0, '127.0.0.1');
    try {
      const get = () =>
        new Promise((resolve, reject) => {
          const req = https.request({ host: '127.0.0.1', port: address.port, path: '/dbproxy/', method: 'GET', ca: fs.readFileSync(cert), servername: 'localhost' }, (res) => {
            let data = '';
            res.on('data', (d) => (data += d));
            res.on('end', () => resolve({ status: res.statusCode, data }));
          });
          req.on('error', reject);
          req.end();
        });
      const res = await get();
      assert.equal(res.status, 200);
      assert.equal(JSON.parse(res.data).protocol, 'dbproxy');
    } finally {
      await server.close();
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
