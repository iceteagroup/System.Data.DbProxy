// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Provider registry. Each provider module exports open(target, settings) returning a connection object with:
//   provider, serverVersion, database, dataSource, dialect, inTransaction
//   execute(command) -> { recordsAffected } | { scalar } | { reader }
//   begin(isolationLevel) -> { isolationLevel, supportsSavepoints }; commit(); rollback(); rollbackTo(name);
//   save(name); release(name); changeDatabase(name); getSchema(collection, restrictions); cancel(mode);
//   takeNotices(); close()
// and readers with fields, hasRows, recordsAffected, visibleFieldCount?, read(), nextResult(), close(),
// schemaTable(), columnSchema().
// Drivers are loaded lazily so that a deployment only needs the drivers of the providers it configures.

const loaders = {
  sqlite: () => import('./sqlite.js'),
  postgresql: () => import('./postgres.js'),
  sqlserver: () => import('./sqlserver.js'),
  mysql: () => import('./mysql.js'),
  oracle: () => import('./oracle.js'),
};

export async function openConnection(target, settings) {
  const mod = await loaders[target.provider]();
  return mod.open(target, settings);
}

/** Common notice handling for provider connections. */
export class NoticeSink {
  constructor() {
    this.notices = [];
  }

  addNotice(info) {
    this.notices.push(info);
  }

  takeNotices() {
    const n = this.notices;
    this.notices = [];
    return n;
  }
}
