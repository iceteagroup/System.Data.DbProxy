// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Fastify (4 and 5) plugin.
//
//   import Fastify from 'fastify';
//   import { dbproxyFastify } from 'dbproxy-server/fastify';
//   const app = Fastify({ https: { key, cert } });
//   const plugin = dbproxyFastify(config);           // config: object or loadConfigFile(...)
//   plugin.hooks.before(['execute'], (ctx) => { ... });
//   await app.register(plugin);
//   await app.listen({ port: 8443 });
//
// Routes: GET/OPTIONS {basePath} and {basePath}/ (discovery), POST/OPTIONS {basePath}/v1/:op. The plugin reads
// request bodies itself (its content-type parsers hand over the raw stream, scoped to the plugin), so request-size
// limits and every error are answered as DbProxy errors, not as Fastify's JSON errors. The service is closed with
// the Fastify instance (onClose).

import { DbProxyService } from './service.js';
import { readBody } from './http.js';
import { CONTENT_TYPE } from './protocol/constants.js';

/**
 * Creates the plugin.
 * @param {object} config raw or normalised configuration
 * @param {object} [options] { logger, hooks, hideServerErrorDetails, service }
 * @returns {Function & { service: DbProxyService, hooks: import('./hooks.js').DbProxyHooks }}
 */
export function dbproxyFastify(config, options = {}) {
  const service = options.service ?? new DbProxyService(config, options);
  const base = service.basePath;

  async function plugin(fastify) {
    // hand the body stream to the service (it applies its own size limit); scoped to this plugin
    const passThrough = (request, payload, done) => done(null, payload);
    fastify.addContentTypeParser('*', passThrough);
    fastify.addContentTypeParser(CONTENT_TYPE, passThrough);
    fastify.addHook('onClose', async () => {
      await service.close();
    });

    const handler = async (request, reply) => {
      const raw = request.raw;
      const path = String(raw.url ?? request.url).split('?')[0];
      let result;
      try {
        result = await service.handle({
          method: request.method,
          subPath: path === base ? '' : path.slice(base.length),
          headers: request.headers,
          remoteAddress: raw.socket?.remoteAddress,
          encrypted: !!raw.socket?.encrypted,
          readBody: (limit) => {
            const body = request.body;
            if (Buffer.isBuffer(body)) return Promise.resolve(body.length > limit ? null : body);
            return readBody(body && typeof body.on === 'function' ? body : raw, limit);
          },
          raw: request,
        });
      } catch (e) {
        // service.handle does not throw; this is a last line of defence
        service.logger.error('DbProxy request failed.', e);
        result = { status: 500, headers: { 'Cache-Control': 'no-store' }, body: '' };
      }
      if (!result) return reply.callNotFound();
      if (!raw.complete && !raw.readableEnded) raw.resume();
      reply.code(result.status);
      for (const [k, v] of Object.entries(result.headers)) reply.header(k, v);
      const body = typeof result.body === 'string' ? Buffer.from(result.body, 'utf8') : result.body;
      return reply.send(body);
    };

    const discovery = base === '/' ? ['/'] : [base, base + '/'];
    fastify.route({ method: ['GET', 'OPTIONS'], url: discovery[0], handler });
    if (discovery[1]) fastify.route({ method: ['GET', 'OPTIONS'], url: discovery[1], handler });
    fastify.route({ method: ['GET', 'POST', 'OPTIONS', 'PUT', 'DELETE', 'PATCH'], url: (base === '/' ? '' : base) + '/v1/:op', handler });
  }

  plugin.service = service;
  plugin.hooks = service.hooks;
  return plugin;
}

/** Plugin form taking { config, ...options } (fastify.register(dbproxyPlugin, { config })). */
export async function dbproxyPlugin(fastify, opts) {
  const { config, ...options } = opts ?? {};
  await dbproxyFastify(config ?? options.service?.config, options)(fastify);
}

export default dbproxyFastify;
