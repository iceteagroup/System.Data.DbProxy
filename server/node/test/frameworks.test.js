// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Express middleware and Fastify plugin: same service, same answers as the standalone server.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import express from 'express';
import Fastify from 'fastify';
import { dbproxy } from '../src/express.js';
import { dbproxyFastify } from '../src/fastify.js';
import { sqliteConfig, TestConnection, ProxyError } from './helpers/client.js';
import { silentLogger } from '../src/logger.js';
import { CONTENT_TYPE } from '../src/protocol/constants.js';

async function exercise(base) {
  const discovery = await fetch(`${base}/`);
  assert.equal(discovery.status, 200);
  assert.equal(discovery.headers.get('cache-control'), 'no-store');
  assert.equal((await discovery.json()).protocol, 'dbproxy');

  const c = await TestConnection.open(base);
  assert.equal(await c.scalar('SELECT 6 * 7'), 42n);
  assert.equal(await c.scalar('SELECT @a', { parameters: [{ name: '@a', value: 'hooked' }] }), 'HOOKED');
  await c.close();

  const unknown = await fetch(`${base}/v1/nope`, { method: 'POST', headers: { 'Content-Type': CONTENT_TYPE }, body: Buffer.alloc(1) });
  assert.equal(unknown.status, 404);

  const wrongType = await fetch(`${base}/v1/open`, { method: 'POST', headers: { 'Content-Type': 'text/plain' }, body: 'x' });
  assert.equal(wrongType.status, 415);

  const tooLarge = await fetch(`${base}/v1/open`, { method: 'POST', headers: { 'Content-Type': CONTENT_TYPE }, body: Buffer.alloc(70000) });
  assert.equal(tooLarge.status, 413);

  try {
    await TestConnection.open(base, { target: 'missing' });
    assert.fail('expected an error');
  } catch (e) {
    assert.ok(e instanceof ProxyError);
    assert.equal(e.kind, 'target');
  }
}

const config = () => sqliteConfig({ limits: { maxRequestBytes: 65536 } });
const upper = (hooks) =>
  hooks.after(['execute'], (ctx) => {
    if (typeof ctx.result === 'string') ctx.result = ctx.result.toUpperCase();
  });

test('Express middleware', async () => {
  const app = express();
  const middleware = dbproxy(config(), { logger: silentLogger });
  upper(middleware.hooks);
  app.use(middleware);
  app.get('/other', (req, res) => res.send('not dbproxy'));
  const server = http.createServer(app);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    const port = server.address().port;
    await exercise(`http://127.0.0.1:${port}/dbproxy`);
    assert.equal(await (await fetch(`http://127.0.0.1:${port}/other`)).text(), 'not dbproxy');
  } finally {
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(resolve));
    await middleware.close();
  }
});

test('Express middleware mounted at the base path, with express.raw()', async () => {
  const app = express();
  const middleware = dbproxy(config(), { logger: silentLogger });
  upper(middleware.hooks);
  app.use('/dbproxy', express.raw({ type: CONTENT_TYPE, limit: '1mb' }), middleware);
  const server = http.createServer(app);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    await exercise(`http://127.0.0.1:${server.address().port}/dbproxy`);
  } finally {
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(resolve));
    await middleware.close();
  }
});

test('Fastify plugin', async () => {
  const app = Fastify();
  const plugin = dbproxyFastify(config(), { logger: silentLogger });
  upper(plugin.hooks);
  await app.register(plugin);
  app.get('/other', async () => 'not dbproxy');
  await app.listen({ port: 0, host: '127.0.0.1' });
  try {
    const port = app.server.address().port;
    await exercise(`http://127.0.0.1:${port}/dbproxy`);
    assert.equal(await (await fetch(`http://127.0.0.1:${port}/other`)).text(), 'not dbproxy');
  } finally {
    await app.close();
  }
});
