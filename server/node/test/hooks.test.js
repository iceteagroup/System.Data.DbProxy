// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Hooks (docs/HOOKS.md): mirrors server/aspnet/tests/DbProxy.Server.Tests/HookTests.cs, over HTTP against SQLite
// in-memory targets, plus the Node-specific guarantees that no exception escapes the service.

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { startServer, sqliteConfig, TestConnection, ProxyError } from './helpers/client.js';
import { IsolationLevel, HookOperation, ResultReader } from '../src/hooks.js';
import { invalidOperation } from '../src/errors.js';
import { toWire } from '../src/js-values.js';
import { DbProxyService } from '../src/service.js';
import { silentLogger } from '../src/logger.js';
import { CONTENT_TYPE, F } from '../src/protocol/constants.js';
import { decodeBody } from '../src/protocol/wire.js';

async function withServer(configure, body, config = sqliteConfig(), options = {}) {
  const s = await startServer(config, options);
  try {
    configure(s.hooks);
    await body(s);
  } finally {
    await s.close();
  }
}

async function rejects(promise, check) {
  try {
    await promise;
  } catch (e) {
    assert.ok(e instanceof ProxyError, `expected a DbProxy error, got ${e}`);
    check(e);
    return;
  }
  assert.fail('expected an error');
}

class ApplicationError extends Error {}

test('before can reject with message, number and SQLSTATE', () =>
  withServer(
    (hooks) =>
      hooks.before(['execute'], (ctx) => {
        if (/DROP/i.test(ctx.command.text)) ctx.reject('DDL is not allowed here.', 50001, '42000');
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      assert.equal(await c.scalar('SELECT 1'), 1n);
      await rejects(c.scalar('DROP TABLE x'), (e) => {
        assert.equal(e.kind, 'rejected');
        assert.equal(e.message, 'DDL is not allowed here.');
        assert.equal(e.number, 50001);
        assert.equal(e.sqlState, '42000');
        assert.equal(e.status, 200);
      });
      assert.equal(await c.scalar('SELECT 1'), 1n); // the session is still usable
      await c.close();
    },
  ));

test('before can change the command and its parameters', () =>
  withServer(
    (hooks) =>
      hooks.before('execute', (ctx) => {
        ctx.command.text = ctx.command.text.replace('@x', '@x * 10');
        if (ctx.command.text.includes('@y')) ctx.command.parameters.push({ name: '@y', value: 5 });
        const x = ctx.command.parameters.find((p) => p.name === '@x');
        if (x && x.value === 7) x.value = 8;
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      assert.equal(await c.scalar('SELECT @x', { parameters: [{ name: '@x', value: 4 }] }), 40n);
      assert.equal(await c.scalar('SELECT @x + @y', { parameters: [{ name: '@x', value: 7 }] }), 85n);
      await c.close();
    },
  ));

test('before can take over with a synthetic reader, scalar or count', () =>
  withServer(
    (hooks) =>
      hooks.before(['execute'], (ctx) => {
        if (ctx.command.text !== 'virtual') return;
        ctx.handled = true;
        switch (ctx.executeMode) {
          case 'nonQuery':
            ctx.result = 7;
            break;
          case 'scalar':
            ctx.result = 'from hook';
            break;
          default:
            ctx.result = {
              columns: [
                { name: 'id', type: 'System.Int32' },
                { name: 'name', type: 'System.String' },
              ],
              rows: [
                [1, 'alpha'],
                [2, 'beta'],
              ],
            };
        }
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      assert.equal(await c.nonQuery('virtual'), 7);
      assert.equal(await c.scalar('virtual'), 'from hook');
      const r = await c.query('virtual');
      assert.deepEqual(
        r.rows.map(([id, name]) => `${id}:${name}`),
        ['1:alpha', '2:beta'],
      );
      assert.equal(r.fields[0].type, 'System.Int32');
      assert.equal(r.fields[0].dataTypeName, 'Int32');
      await c.close();
    },
  ));

test('after can override, cancel or recover', () =>
  withServer(
    (hooks) =>
      hooks.after(['execute'], (ctx) => {
        const sql = ctx.command.text;
        if (sql === 'SELECT 2') ctx.result = 20n; // override a result
        if (sql === 'SELECT 3') ctx.reject('Cancelled after execution.'); // cancel a success
        if (sql === 'SELEC 4' && ctx.error) {
          // recover from a failure
          ctx.error = null;
          ctx.result = 4n;
        }
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      assert.equal(await c.scalar('SELECT 2'), 20n);
      await rejects(c.scalar('SELECT 3'), (e) => assert.equal(e.kind, 'rejected'));
      assert.equal(await c.scalar('SELEC 4'), 4n);
      await rejects(c.scalar('SELEC 5'), (e) => {
        assert.equal(e.kind, 'database'); // unhandled failures still carry the database's own error
        assert.equal(e.exceptionType, 'Microsoft.Data.Sqlite.SqliteException');
      });
      await c.close();
    },
  ));

test('handlers chain in order and the first take-over wins', async () => {
  const log = [];
  await withServer(
    (hooks) =>
      hooks
        .before(['execute'], () => {
          log.push('before1');
        })
        .before(['execute'], (ctx) => {
          log.push('before2');
          ctx.handled = true;
          ctx.result = 99n;
        })
        .before(['execute'], () => {
          log.push('before3');
        })
        .after(['execute'], (ctx) => {
          log.push(`after1:${ctx.result}`);
          ctx.result += 1n;
        })
        .after(['execute'], (ctx) => {
          log.push(`after2:${ctx.result}`);
        }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      assert.equal(await c.scalar('SELECT 1'), 100n);
      assert.deepEqual(log, ['before1', 'before2', 'after1:99', 'after2:100']);
      await c.close();
    },
  );
});

test('open hooks can reject, route and keep session state', () =>
  withServer(
    (hooks) =>
      hooks
        .before(['open'], (ctx) => {
          if (ctx.openRequest.userName === 'mallory') ctx.reject('User not allowed.');
          if (ctx.openRequest.targetName === 'alias') ctx.openRequest.targetName = 'other'; // routing
          ctx.sessionItems.set('tenant', 'acme');
        })
        .before(['execute'], (ctx) => {
          ctx.command.text = `SELECT '${ctx.sessionItems.get('tenant')}:${ctx.targetName}'`;
        }),
    async ({ url, service }) => {
      await rejects(TestConnection.open(url, { user: 'mallory' }), (e) => assert.equal(e.kind, 'rejected'));
      assert.equal(service.sessions.count, 0);
      assert.equal(service.sessions.reserved, 0, 'a rejected open releases its session slot');
      const c = await TestConnection.open(url, { target: 'alias' });
      assert.equal(await c.scalar('SELECT 1'), 'acme:other');
      assert.equal(c.dataSource, 'other');
      await c.close();
    },
  ));

test('every operation is visible and session end is notified', async () => {
  const log = [];
  let ended;
  const endedReason = new Promise((resolve) => {
    ended = resolve;
  });
  const all = Object.values(HookOperation).filter((o) => o !== HookOperation.SessionEnded);
  await withServer(
    (hooks) =>
      hooks
        .after(all, (ctx) => {
          log.push(`${ctx.operation}${ctx.error ? '!' : ''}`);
        })
        .after(['sessionEnded'], (ctx) => ended(ctx.sessionEndReason)),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      const tx = await c.begin();
      const r = await c.query('WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 500) SELECT i FROM n', {
        transactionId: tx.id,
        maxRows: 200,
      });
      assert.equal(r.rows.length, 500);
      await c.commit(tx);
      await c.close();
      assert.equal(await endedReason, 'closed by client');
      assert.deepEqual(log, ['open', 'beginTransaction', 'execute', 'fetch', 'fetch', 'closeReader', 'commit', 'close']);
    },
  );
});

test('exceptions thrown by hooks reach the client', () =>
  withServer(
    (hooks) =>
      hooks.before(['execute'], async (ctx) => {
        if (ctx.command.text === 'boom') throw new ApplicationError('custom failure in a hook');
        if (ctx.command.text === 'invalid') throw invalidOperation('not now');
        if (ctx.command.text === 'type') null.property; // eslint-disable-line no-unused-expressions
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      await rejects(c.scalar('boom'), (e) => {
        assert.equal(e.kind, 'server');
        assert.equal(e.message, 'custom failure in a hook');
        assert.equal(e.exceptionType, 'ApplicationError');
        assert.equal(e.status, 500);
      });
      await rejects(c.scalar('invalid'), (e) => {
        assert.equal(e.kind, 'exception');
        assert.equal(e.exceptionType, 'System.InvalidOperationException');
      });
      await rejects(c.scalar('type'), (e) => {
        assert.equal(e.kind, 'server');
        assert.equal(e.exceptionType, 'TypeError');
      });
      assert.equal(await c.scalar('SELECT 1'), 1n);
      await c.close();
    },
  ));

test('server error details can be hidden', () =>
  withServer(
    (hooks) =>
      hooks.before(['execute'], () => {
        throw new ApplicationError('secret detail');
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      await rejects(c.scalar('SELECT 1'), (e) => {
        assert.equal(e.kind, 'server');
        assert.ok(!e.message.includes('secret'));
        assert.equal(e.exceptionType, null);
      });
      await c.close();
    },
    sqliteConfig({ hideServerErrorDetails: true }),
  ));

test('hook objects can be registered and post-process results', async () => {
  const log = [];
  await withServer(
    (hooks) =>
      hooks.add({
        operations: new Set(['execute', 'getSchema']),
        before(ctx) {
          log.push(`before ${ctx.operation}`);
        },
        after(ctx) {
          if (ctx.operation === 'getSchema' && ctx.result) ctx.result.name = 'audited';
          log.push(`after ${ctx.operation}`);
        },
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      await c.scalar('SELECT 1');
      const schema = await c.getSchema();
      assert.equal(schema.name, 'audited');
      assert.deepEqual(log, ['before execute', 'after execute', 'before getSchema', 'after getSchema']);
      await c.close();
    },
  );
});

test('transaction hooks can change the isolation level or block commits', () =>
  withServer(
    (hooks) =>
      hooks
        .before(['beginTransaction'], (ctx) => {
          ctx.isolationLevel = IsolationLevel.Serializable;
        })
        .before(['commit'], (ctx) => ctx.reject('Read-only service: commits are refused.')),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      const tx = await c.begin(IsolationLevel.ReadUncommitted);
      assert.equal(tx.isolationLevel, IsolationLevel.Serializable);
      await rejects(c.commit(tx), (e) => assert.equal(e.kind, 'rejected'));
      // the refused commit ended the transaction (rolled back), as disposing it does natively
      await c.begin();
      await c.close();
    },
  ));

// ------------------------------------------------------------------------------------------ Node-specific

test('an unchanged scalar keeps its exact type; replaced values are converted by JavaScript type', () =>
  withServer(
    (hooks) =>
      hooks.after(['execute'], (ctx) => {
        if (ctx.command.text === 'SELECT 2.5') assert.equal(ctx.result, 2.5);
        if (ctx.command.text === "SELECT 'dec'") ctx.result = toWire('1.50', 'System.Decimal');
        if (ctx.command.text === "SELECT 'none'") ctx.result = undefined; // no rows
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      assert.equal(await c.scalar('SELECT 2.5'), 2.5);
      assert.equal(await c.scalar('SELECT 3.0'), 3); // still a Double on the wire (not converted to Int32)
      const s = await c.execute('SELECT 3.0');
      assert.equal(s.get(F.ExecRScalar).t, 0x0c);
      assert.equal(await c.scalar("SELECT 'dec'"), '1.50');
      assert.equal(await c.scalar("SELECT 'none'"), undefined);
      await c.close();
    },
  ));

test('a replaced reader is closed and the synthetic one is read like a driver reader', () =>
  withServer(
    (hooks) =>
      hooks.after(['execute'], (ctx) => {
        if (ctx.executeMode === 'reader') {
          ctx.result = new ResultReader([
            { columns: ['a', 'b'], rows: [{ a: 1, b: 'x' }, { a: 2.5, b: null }] },
            { columns: [{ name: 'when', type: 'System.DateTime' }], rows: [[new Date('2020-01-02T03:04:05Z')]] },
          ]);
        }
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      await c.nonQuery('CREATE TABLE t (x)');
      const r = await c.query('SELECT * FROM t');
      assert.deepEqual(r.fields.map((f) => f.type), ['System.Double', 'System.String']);
      assert.deepEqual(r.rows, [
        [1, 'x'],
        [2.5, null],
      ]);
      // the driver's reader was closed: the table can be dropped (SQLite refuses while a statement is pending)
      assert.equal(await c.nonQuery('DROP TABLE t'), 0);
      await c.close();
    },
  ));

test('a wrong result type from a hook is reported, not thrown', () =>
  withServer(
    (hooks) =>
      hooks.before(['execute'], (ctx) => {
        ctx.handled = true;
        ctx.result = ctx.executeMode === 'nonQuery' ? 'seven' : 42;
      }),
    async ({ url }) => {
      const c = await TestConnection.open(url);
      await rejects(c.nonQuery('x'), (e) => {
        assert.equal(e.kind, 'exception');
        assert.equal(e.exceptionType, 'System.InvalidOperationException');
      });
      await rejects(c.query('x'), (e) => assert.equal(e.exceptionType, 'System.InvalidOperationException'));
      await c.close();
    },
  ));

test('sessionEnded hooks see idle timeouts, and their failures are only logged', async () => {
  const reasons = [];
  const errors = [];
  const logger = { ...silentLogger, error: (m, e) => errors.push(String(e?.message ?? m)) };
  await withServer(
    (hooks) =>
      hooks.after(['sessionEnded'], (ctx) => {
        reasons.push(ctx.sessionEndReason);
        throw new Error('notification failed');
      }),
    async ({ url, service }) => {
      const c = await TestConnection.open(url);
      await c.scalar('SELECT 1');
      const session = [...service.sessions.sessions.values()][0];
      session.lastActivity -= 5000;
      await service.sessions.sweep();
      assert.deepEqual(reasons, ['idle timeout']);
      assert.ok(errors.includes('notification failed'));
      await rejects(c.scalar('SELECT 1'), (e) => assert.equal(e.kind, 'session'));
    },
    sqliteConfig({ idleTimeoutSeconds: 1 }),
    { logger },
  );
});

test('the service never throws: failures of the HTTP plumbing become error responses', async () => {
  const service = new DbProxyService(sqliteConfig(), { logger: silentLogger });
  try {
    const res = await service.handle({
      method: 'POST',
      subPath: '/v1/open',
      headers: { 'content-type': CONTENT_TYPE },
      remoteAddress: '127.0.0.1',
      encrypted: false,
      readBody: async () => {
        throw new Error('The request was aborted by the client.');
      },
    });
    assert.equal(res.status, 500);
    const err = decodeBody(res.body).get(F.Error);
    assert.equal(err.getString(F.ErrKind), 'server');
    assert.equal(err.getString(F.ErrMessage), 'The request was aborted by the client.');
    // a malformed request object is answered as well
    const res2 = await service.handle(null);
    assert.equal(res2.status, 500);
  } finally {
    await service.close();
  }
});

test('hook registration validates operation names', () => {
  const service = new DbProxyService(sqliteConfig(), { logger: silentLogger });
  try {
    assert.throws(() => service.hooks.before(['exec'], () => {}), TypeError);
    assert.throws(() => service.hooks.after('execute', 'not a function'), TypeError);
    service.hooks.before(['begin', 'next-result'], () => {}); // protocol names are accepted aliases
    assert.ok(service.hooks.has('beginTransaction'));
    assert.ok(service.hooks.has('nextResult'));
  } finally {
    service.close();
  }
});
