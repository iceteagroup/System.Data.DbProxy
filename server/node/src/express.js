// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Express (4 and 5) / Connect middleware.
//
//   import express from 'express';
//   import { dbproxy } from 'dbproxy-server/express';
//   const app = express();
//   const middleware = dbproxy(config);              // config: object or loadConfigFile(...)
//   middleware.hooks.before(['open'], (ctx) => { ... });
//   app.use(middleware);                             // or app.use(config.basePath, middleware)
//   app.listen(...)                                  // behind TLS (https.createServer(app) or a reverse proxy)
//
// The middleware answers requests below config.basePath and calls next() for everything else. It reads the body
// itself; when a body parser already produced a Buffer (express.raw({ type: 'application/vnd.dbproxy' })), that is used.
// It never calls next(err): every failure is answered with a DbProxy error.

import { DbProxyService } from './service.js';
import { createRequestHandler } from './http.js';

/**
 * @param {object} config raw or normalised configuration (see docs/SERVER-NODE.md)
 * @param {object} [options] { logger, hooks, hideServerErrorDetails, service }
 * @returns {Function & { service: DbProxyService, hooks: import('./hooks.js').DbProxyHooks, close: () => Promise<void> }}
 */
export function dbproxy(config, options = {}) {
  const service = options.service ?? new DbProxyService(config, options);
  const handler = createRequestHandler(service);
  const middleware = function dbproxyMiddleware(req, res, next) {
    // Express 5 awaits the returned promise; the handler never rejects
    return handler(req, res, next);
  };
  middleware.service = service;
  middleware.hooks = service.hooks;
  middleware.close = () => service.close();
  return middleware;
}

export default dbproxy;
