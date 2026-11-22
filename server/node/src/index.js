// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// dbproxy-server: the DbProxy protocol (docs/PROTOCOL.md) for Node.js.
//
//   import { createServer, loadConfigFile } from 'dbproxy-server';
//   const server = createServer(loadConfigFile('dbproxy.json'));
//   server.hooks.before(['execute'], (ctx) => { ... });
//   await server.listen();
//
// Express: 'dbproxy-server/express'; Fastify: 'dbproxy-server/fastify'.

export { DbProxyService, IMPLEMENTATION_NAME } from './service.js';
export { createServer, createRequestHandler, installProcessGuards, readBody } from './http.js';
export { loadConfigFile, normalizeConfig, ConfigError, PROVIDERS } from './config.js';
export {
  DbProxyHooks, HookContext, HookOperation, HookParameter, ResultReader, IsolationLevel, CommandBehavior, DbProxyRejectedError,
} from './hooks.js';
export {
  ClientError, dbError, exceptionError, invalidOperation, argumentError, notSupported, GENERIC_SERVER_MESSAGE,
} from './errors.js';
export { toWire, toJs, fromJs, isWireValue } from './js-values.js';
export { V as wireValues } from './protocol/values.js';
export { createLogger, silentLogger } from './logger.js';
