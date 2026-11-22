// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// node:http / node:https adapter and the standalone server.

import http from 'node:http';
import https from 'node:https';
import { DbProxyService } from './service.js';

/**
 * Reads a request body up to `limit` bytes. Resolves null (after draining the rest) when the body is larger.
 * @param {import('node:http').IncomingMessage} req
 */
export function readBody(req, limit) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    let over = false;
    req.on('data', (chunk) => {
      if (over) return;
      size += chunk.length;
      if (size > limit) {
        over = true;
        chunks.length = 0;
        resolve(null);
        return;
      }
      chunks.push(chunk);
    });
    let ended = false;
    req.on('end', () => {
      ended = true;
      if (!over) resolve(Buffer.concat(chunks, size));
    });
    req.on('error', (e) => {
      if (!over) reject(e);
    });
    req.on('close', () => {
      // the client went away before sending the whole body
      if (!ended && !over) reject(new Error('The request was aborted by the client.'));
    });
  });
}

/**
 * Returns a (req, res, next) handler for node:http-style servers (also usable as Express/Connect middleware).
 * Requests outside the base path call next() (or get 404 when no next is given). The handler never rejects:
 * every failure is answered (or, when the connection is gone, logged).
 * @param {DbProxyService} service
 */
export function createRequestHandler(service) {
  const base = service.basePath;
  return async function dbproxyHandler(req, res, next) {
    try {
      const url = req.originalUrl ?? req.url ?? '/';
      const path = url.split('?')[0];
      if (!(path === base || path.startsWith(base + '/'))) {
        if (next) return next();
        res.statusCode = 404;
        res.end();
        return;
      }
      const result = await service.handle({
        method: req.method,
        subPath: path.slice(base.length),
        headers: req.headers,
        remoteAddress: req.socket?.remoteAddress,
        encrypted: !!req.socket?.encrypted,
        readBody: (limit) => (Buffer.isBuffer(req.body) ? Promise.resolve(req.body.length > limit ? null : req.body) : readBody(req, limit)),
        raw: req,
      });
      if (!result) {
        if (next) return next();
        res.statusCode = 404;
        res.setHeader('Cache-Control', 'no-store');
        res.end();
        return;
      }
      // an unread (too large) body is drained so that the client can finish sending and read the answer
      if (!req.complete && !req.readableEnded) req.resume();
      send(res, result);
    } catch (e) {
      // only reached when the response itself cannot be written (the client went away) or next() threw
      try {
        service.logger.error('DbProxy request failed.', e);
        if (!res.headersSent) {
          res.statusCode = 500;
          res.setHeader('Cache-Control', 'no-store');
          res.end();
        } else {
          res.destroy();
        }
      } catch {
        // nobody left to tell
      }
    }
  };
}

function send(res, result) {
  res.statusCode = result.status;
  for (const [k, v] of Object.entries(result.headers)) res.setHeader(k, v);
  const body = typeof result.body === 'string' ? Buffer.from(result.body, 'utf8') : result.body;
  res.setHeader('Content-Length', body.length);
  res.end(body);
}

/**
 * Logs unhandled promise rejections instead of letting them end the process (the standalone server installs it).
 * Embedding applications decide this for themselves; DbProxy's own code and driver callbacks handle their errors.
 * @returns {() => void} removes the guard
 */
export function installProcessGuards(logger) {
  const onRejection = (reason) => logger.error('Unhandled promise rejection (ignored by DbProxy).', reason);
  process.on('unhandledRejection', onRejection);
  return () => process.off('unhandledRejection', onRejection);
}

/**
 * Creates the standalone server (HTTPS when config.tls is set, else HTTP — which only loopback clients may use,
 * and only with allowInsecureLoopback).
 * @param {object} config raw or normalised configuration
 * @param {object} [options] { logger, hooks, hideServerErrorDetails, service } (see DbProxyService)
 * @returns {{ server: import('node:http').Server, service: DbProxyService, hooks: import('./hooks.js').DbProxyHooks,
 *             listen: () => Promise<object>, close: () => Promise<void> }}
 */
export function createServer(config, options = {}) {
  const service = options.service ?? new DbProxyService(config, options);
  const handler = createRequestHandler(service);
  const cfg = service.config;
  const server = cfg.tls ? https.createServer(cfg.tls, handler) : http.createServer(handler);
  server.keepAliveTimeout = 65000;
  server.on('clientError', (err, socket) => {
    try {
      if (socket.writable) socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      else socket.destroy();
    } catch {
      // the socket is gone
    }
  });
  return {
    server,
    service,
    hooks: service.hooks,
    listen(port = cfg.listen.port, host = cfg.listen.host) {
      return new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(port, host, () => {
          server.off('error', reject);
          resolve(server.address());
        });
      });
    },
    async close() {
      const closed = new Promise((resolve) => server.close(() => resolve()));
      server.closeIdleConnections?.();
      await closed;
      await service.close();
    },
  };
}
