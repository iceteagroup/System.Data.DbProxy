#!/usr/bin/env node
// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// dbproxy-server --config <file.json> [--port N] [--host H] [--base-path /dbproxy] [--allow-insecure-loopback]

import { loadConfigFile, ConfigError } from '../src/config.js';
import { createServer, installProcessGuards } from '../src/http.js';

function usage(code) {
  process.stderr.write(
    'Usage: dbproxy-server --config <file.json> [--host <address>] [--port <port>] [--base-path <path>] [--allow-insecure-loopback]\n',
  );
  process.exit(code);
}

const args = process.argv.slice(2);
let configFile = null;
const overrides = {};
for (let i = 0; i < args.length; i++) {
  const a = args[i];
  const next = () => {
    if (i + 1 >= args.length) usage(2);
    return args[++i];
  };
  switch (a) {
    case '--config':
    case '-c':
      configFile = next();
      break;
    case '--port':
      overrides.port = parseInt(next(), 10);
      break;
    case '--host':
      overrides.host = next();
      break;
    case '--base-path':
      overrides.basePath = next();
      break;
    case '--allow-insecure-loopback':
      overrides.allowInsecureLoopback = true;
      break;
    case '--help':
    case '-h':
      usage(0);
      break;
    default:
      process.stderr.write(`Unknown argument ${a}\n`);
      usage(2);
  }
}
if (!configFile) usage(2);

let config;
try {
  config = loadConfigFile(configFile);
} catch (e) {
  process.stderr.write(`dbproxy-server: ${e instanceof ConfigError ? e.message : e.stack ?? e}\n`);
  process.exit(1);
}
if (overrides.port) config.listen.port = overrides.port;
if (overrides.host) config.listen.host = overrides.host;
if (overrides.basePath) config.basePath = overrides.basePath.replace(/\/+$/, '') || '/';
if (overrides.allowInsecureLoopback) config.allowInsecureLoopback = true;

if (!config.tls && !config.allowInsecureLoopback) {
  process.stderr.write('dbproxy-server: no TLS certificate is configured (tls.cert/tls.key). Plain HTTP is only possible for loopback clients with allowInsecureLoopback.\n');
  process.exit(1);
}

const app = createServer(config);
installProcessGuards(app.service.logger);
let address;
try {
  address = await app.listen();
} catch (e) {
  process.stderr.write(`dbproxy-server: cannot listen on ${config.listen.host}:${config.listen.port}: ${e.message}\n`);
  process.exit(1);
}
app.service.logger.info(
  `DbProxy server listening on ${config.tls ? 'https' : 'http'}://${address.address}:${address.port}${config.basePath}/ ` +
    `(targets: ${[...config.targets.values()].map((t) => `${t.name}=${t.provider}`).join(', ')})`,
);

let stopping = false;
async function shutdown(signal) {
  if (stopping) return;
  stopping = true;
  app.service.logger.info(`Received ${signal}; closing sessions.`);
  const timer = setTimeout(() => process.exit(0), (config.shutdownGraceSeconds ?? 10) * 1000);
  timer.unref();
  await app.close().catch(() => {});
  process.exit(0);
}
process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
