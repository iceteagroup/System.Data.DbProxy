// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Server configuration: loading, defaults and validation.
//
// {
//   "basePath": "/dbproxy",
//   "listen": { "host": "0.0.0.0", "port": 8443 },
//   "tls": { "cert": "cert.pem", "key": "key.pem" },          // standalone server only
//   "allowInsecureLoopback": false,
//   "trustedProxies": [],                                     // addresses or networks (10.0.0.0/8) whose X-Forwarded-Proto is trusted
//   "idleTimeoutSeconds": 300,
//   "allowedOrigins": [],
//   "bindSessionsToClientAddress": false,
//   "logCommandText": false,
//   "hideServerErrorDetails": false,                         // generic message instead of type/message (kind server)
//   "logLevel": "info",
//   "limits": { ... PROTOCOL.md 14 ... },
//   "targets": { "<name>": { "provider": "postgresql", "connection": { "host": ..., "port": ..., "database": ... },
//                            "allowedOptions": ["Application Name"], "allowChangeDatabase": false,
//                            "revealDataSource": false, "allowUnsafeOptions": false, "maxConnectTimeoutSeconds": 30 } }
// }

import fs from 'node:fs';
import path from 'node:path';

export const PROVIDERS = ['sqlite', 'postgresql', 'sqlserver', 'mysql', 'oracle'];

const PROVIDER_ALIASES = {
  sqlite: 'sqlite',
  postgresql: 'postgresql',
  postgres: 'postgresql',
  npgsql: 'postgresql',
  pg: 'postgresql',
  sqlserver: 'sqlserver',
  mssql: 'sqlserver',
  mysql: 'mysql',
  mariadb: 'mysql',
  oracle: 'oracle',
  odp: 'oracle',
};

/** Keywords that choose where or as whom the server connects (ProviderAdapter.cs). Never accepted by default. */
export const UNSAFE_OPTIONS = new Set([
  'server', 'host', 'data source', 'datasource', 'address', 'addr', 'network address', 'port', 'file', 'filename',
  'attachdbfilename', 'initial file name', 'extended properties', 'pipe', 'pipename', 'unix socket', 'socket',
  'integrated security', 'trusted_connection', 'kerberos', 'gss', 'kerberos service name', 'include realm',
  'sslkey', 'ssl key', 'sslcert', 'ssl cert', 'ssl certificate', 'sslrootcert', 'root certificate',
  'ssl ca', 'sslca', 'certificate file', 'certificatefile', 'certificate password', 'passfile',
  'user id', 'userid', 'uid', 'user', 'username', 'user name', 'password', 'pwd', 'authentication',
  'credential', 'keytab', 'load balance hosts', 'target session attributes', 'failover partner',
  'multi subnet failover', 'multisubnetfailover', 'plugin', 'allowloadlocalinfile', 'allow load local infile',
  'server rsa public key file', 'serverrsapublickeyfile', 'host recheck seconds', 'mode', 'vfs',
  'dba privilege', 'proxy user id', 'proxy password', 'tns_admin', 'wallet_location', 'wallet location',
  'token authentication', 'token location', 'connectstring', 'connect string', 'connectionstring',
]);

export function isUnsafeOption(key) {
  return UNSAFE_OPTIONS.has(String(key).trim().toLowerCase());
}

/**
 * Canonical keyword spellings of the reference drivers (synonyms resolved), per provider. The key is the
 * lower-cased keyword the client may send; the value is the canonical name used for allow-list matching and
 * for mapping to the Node driver (see providers/*.js applyOption).
 */
export const KEYWORD_SYNONYMS = {
  sqlserver: {
    'application name': 'Application Name',
    app: 'Application Name',
    'workstation id': 'Workstation ID',
    wsid: 'Workstation ID',
    'current language': 'Current Language',
    language: 'Current Language',
    'packet size': 'Packet Size',
    encrypt: 'Encrypt',
    trustservercertificate: 'Trust Server Certificate',
    'trust server certificate': 'Trust Server Certificate',
    'initial catalog': 'Initial Catalog',
    database: 'Initial Catalog',
    'application intent': 'Application Intent',
    applicationintent: 'Application Intent',
    'connect retry count': 'Connect Retry Count',
    'connect retry interval': 'Connect Retry Interval',
    pooling: 'Pooling',
    'max pool size': 'Max Pool Size',
    'min pool size': 'Min Pool Size',
  },
  postgresql: {
    'application name': 'Application Name',
    applicationname: 'Application Name',
    'search path': 'Search Path',
    searchpath: 'Search Path',
    timezone: 'Timezone',
    'client encoding': 'Client Encoding',
    clientencoding: 'Client Encoding',
    options: 'Options',
    'include error detail': 'Include Error Detail',
    includeerrordetail: 'Include Error Detail',
    database: 'Database',
    db: 'Database',
    pooling: 'Pooling',
    'minimum pool size': 'Minimum Pool Size',
    minpoolsize: 'Minimum Pool Size',
    'maximum pool size': 'Maximum Pool Size',
    maxpoolsize: 'Maximum Pool Size',
    keepalive: 'Keepalive',
    'tcp keepalive': 'Tcp Keepalive',
    tcpkeepalive: 'Tcp Keepalive',
  },
  mysql: {
    'application name': 'Application Name',
    applicationname: 'Application Name',
    'allow user variables': 'Allow User Variables',
    allowuservariables: 'Allow User Variables',
    'character set': 'Character Set',
    charset: 'Character Set',
    database: 'Database',
    'initial catalog': 'Database',
    'use affected rows': 'Use Affected Rows',
    useaffectedrows: 'Use Affected Rows',
    'treat tiny as boolean': 'Treat Tiny As Boolean',
    treattinyasboolean: 'Treat Tiny As Boolean',
    pooling: 'Pooling',
    'maximum pool size': 'Maximum Pool Size',
    'minimum pool size': 'Minimum Pool Size',
  },
  oracle: {
    'connection timeout': 'Connection Timeout',
    'connect timeout': 'Connection Timeout',
    'statement cache size': 'Statement Cache Size',
    pooling: 'Pooling',
    'max pool size': 'Max Pool Size',
    'min pool size': 'Min Pool Size',
  },
  sqlite: {
    'foreign keys': 'Foreign Keys',
    foreignkeys: 'Foreign Keys',
    'recursive triggers': 'Recursive Triggers',
    recursivetriggers: 'Recursive Triggers',
    'default timeout': 'Default Timeout',
    defaulttimeout: 'Default Timeout',
    'command timeout': 'Default Timeout',
    cache: 'Cache',
    pooling: 'Pooling',
  },
};

export function canonicalKeyword(provider, key) {
  const k = String(key).trim();
  return KEYWORD_SYNONYMS[provider]?.[k.toLowerCase()] ?? k;
}

const DEFAULT_LIMITS = {
  maxRequestBytes: 16 * 1024 * 1024,
  maxRowsPerFetch: 65536,
  maxBytesPerFetch: 8 * 1024 * 1024,
  maxOpenReadersPerSession: 16,
  maxSessionsPerClient: 32,
  maxSessions: 1000,
  maxCommandTimeoutSeconds: 0,
  maxValueBytes: 256 * 1024 * 1024,
  maxOpenAttemptsPerMinute: 0,
};

const CREDENTIAL_KEYS = new Set(['user', 'username', 'userid', 'uid', 'password', 'pwd', 'authentication']);

export class ConfigError extends Error {
  constructor(message) {
    super(message);
    this.name = 'ConfigError';
  }
}

/** Reads a JSON configuration file. Relative TLS/SQLite paths are resolved against the file's directory. */
export function loadConfigFile(file) {
  const text = fs.readFileSync(file, 'utf8');
  let raw;
  try {
    raw = JSON.parse(text);
  } catch (e) {
    throw new ConfigError(`Configuration file ${file} is not valid JSON: ${e.message}`);
  }
  return normalizeConfig(raw, path.dirname(path.resolve(file)));
}

/** Applies defaults and validates. Throws ConfigError. */
export function normalizeConfig(raw, baseDir = process.cwd()) {
  if (!raw || typeof raw !== 'object') throw new ConfigError('The configuration must be a JSON object.');
  const c = {
    basePath: normalizeBasePath(raw.basePath ?? '/dbproxy'),
    listen: { host: raw.listen?.host ?? '0.0.0.0', port: raw.listen?.port ?? 8443 },
    tls: raw.tls ? resolveTls(raw.tls, baseDir) : null,
    allowInsecureLoopback: !!raw.allowInsecureLoopback,
    trustedProxies: Array.isArray(raw.trustedProxies) ? raw.trustedProxies.map(String) : [],
    idleTimeoutSeconds: positiveInt(raw.idleTimeoutSeconds ?? 300, 'idleTimeoutSeconds'),
    allowedOrigins: Array.isArray(raw.allowedOrigins) ? raw.allowedOrigins.map((o) => String(o)) : [],
    bindSessionsToClientAddress: !!raw.bindSessionsToClientAddress,
    logCommandText: !!raw.logCommandText,
    hideServerErrorDetails: !!raw.hideServerErrorDetails,
    logLevel: raw.logLevel ?? 'info',
    shutdownGraceSeconds: raw.shutdownGraceSeconds ?? 10,
    limits: { ...DEFAULT_LIMITS },
    targets: new Map(),
  };
  for (const [k, v] of Object.entries(raw.limits ?? {})) {
    if (!(k in DEFAULT_LIMITS)) throw new ConfigError(`Unknown limit '${k}'.`);
    if (!Number.isInteger(v) || v < 0) throw new ConfigError(`Limit '${k}' must be a non-negative integer.`);
    c.limits[k] = v;
  }
  if (!raw.targets || typeof raw.targets !== 'object' || Object.keys(raw.targets).length === 0) {
    throw new ConfigError('The configuration names no targets.');
  }
  for (const [name, t] of Object.entries(raw.targets)) {
    c.targets.set(name.toLowerCase(), normalizeTarget(name, t, baseDir));
  }
  return c;
}

function normalizeBasePath(p) {
  p = String(p).trim();
  if (!p.startsWith('/')) p = '/' + p;
  return p.replace(/\/+$/, '');
}

function positiveInt(v, name) {
  if (!Number.isInteger(v) || v <= 0) throw new ConfigError(`${name} must be a positive integer.`);
  return v;
}

function resolveTls(tls, baseDir) {
  const out = { ...tls };
  for (const k of ['cert', 'key', 'ca', 'pfx']) {
    if (typeof tls[k] === 'string' && !tls[k].includes('-----BEGIN')) {
      out[k] = fs.readFileSync(path.resolve(baseDir, tls[k]));
    }
  }
  return out;
}

function normalizeTarget(name, t, baseDir) {
  if (!t || typeof t !== 'object') throw new ConfigError(`Target '${name}' must be an object.`);
  const provider = PROVIDER_ALIASES[String(t.provider ?? '').toLowerCase()];
  if (!provider) throw new ConfigError(`Target '${name}': unknown provider '${t.provider}'. Use sqlite, postgresql, sqlserver, mysql or oracle.`);
  const connection = { ...(t.connection ?? {}) };
  for (const k of Object.keys(connection)) {
    if (CREDENTIAL_KEYS.has(k.toLowerCase())) {
      throw new ConfigError(`Target '${name}': connection settings must not contain credentials ('${k}'); user and password come from the client.`);
    }
  }
  if (provider === 'sqlite') {
    if (!connection.file) throw new ConfigError(`Target '${name}': SQLite targets need connection.file.`);
    if (connection.file !== ':memory:') connection.file = path.resolve(baseDir, connection.file);
  } else if (!connection.host && !connection.server) {
    throw new ConfigError(`Target '${name}': connection.host is required.`);
  }
  const allowedOptions = Array.isArray(t.allowedOptions) ? t.allowedOptions.map((o) => String(o).trim()) : [];
  const target = {
    name,
    provider,
    connection,
    allowedOptions,
    allowChangeDatabase: !!t.allowChangeDatabase,
    revealDataSource: !!t.revealDataSource,
    allowUnsafeOptions: !!t.allowUnsafeOptions,
    maxConnectTimeoutSeconds: t.maxConnectTimeoutSeconds ?? 30,
  };
  if (!target.allowUnsafeOptions) {
    for (const o of allowedOptions) {
      if (isUnsafeOption(o)) {
        throw new ConfigError(
          `DbProxy target '${name}' allow-lists the connection-string keyword '${o}', which would let clients choose ` +
            'the host, file or credentials. Remove it or set allowUnsafeOptions=true for this target.');
      }
    }
  }
  return target;
}

/**
 * Validates and canonicalises the client's pass-through options against the target's allow-list.
 * Returns [{ key: canonical keyword, value }]. Throws the message of PROTOCOL.md 6.1.1 for a refused key.
 */
export function checkOptions(target, options) {
  const out = [];
  const allowed = new Set(target.allowedOptions.map((o) => canonicalKeyword(target.provider, o).toLowerCase()));
  for (const { key, value } of options) {
    const k = String(key).trim();
    const canonical = canonicalKeyword(target.provider, k);
    let ok = allowed.has(canonical.toLowerCase()) || allowed.has(k.toLowerCase());
    if (ok && isUnsafeOption(k) && !target.allowUnsafeOptions) ok = false;
    const lc = canonical.toLowerCase();
    if (ok && (lc === 'database' || lc === 'initial catalog') && !target.allowChangeDatabase) ok = false;
    if (!ok) return { refused: k };
    out.push({ key: canonical, value: String(value ?? '') });
  }
  return { options: out };
}
