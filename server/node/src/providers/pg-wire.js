// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// PostgreSQL frontend/backend protocol after authentication.
//
// The `pg` driver opens the connection (TLS, SCRAM/MD5 authentication, startup parameters). Then this module takes
// over the socket: pg-protocol's parser decodes DataRow fields as UTF-8 strings only and drops some error fields,
// while Npgsql's behaviour needs raw field bytes, every error field and message-level control. Messages are
// queued as they arrive; when the consumer falls behind, the socket is paused, so a reader stays open on the
// connection exactly like Npgsql's (the server blocks on its socket writes).

import net from 'node:net';

const HIGH_WATER = 2048; // queued messages before the socket is paused

export class PgWire {
  /**
   * @param {import('node:net').Socket} stream the connected (and possibly TLS) socket
   */
  constructor(stream, { onNotice, onParameterStatus, onClose }) {
    this.stream = stream;
    this.queue = [];
    this.waiter = null;
    this.buffer = Buffer.alloc(0);
    this.closed = false;
    this.closeError = null;
    this.paused = false;
    this.onNotice = onNotice;
    this.onParameterStatus = onParameterStatus;
    this.onClose = onClose;
    stream.removeAllListeners('data');
    stream.on('data', (chunk) => this.onData(chunk));
    stream.on('close', () => this.fail(new Error('The connection to the PostgreSQL server was closed.')));
    stream.on('error', (e) => this.fail(e));
  }

  fail(err) {
    if (this.closed) return;
    this.closed = true;
    this.closeError = err;
    const w = this.waiter;
    this.waiter = null;
    if (w) w.reject(err);
    this.onClose?.(err);
  }

  onData(chunk) {
    try {
      this.parse(chunk);
    } catch (e) {
      // a malformed message or a failing callback must not escape into the socket's event handler
      this.fail(e);
      this.stream.destroy();
    }
  }

  parse(chunk) {
    let buf = this.buffer.length ? Buffer.concat([this.buffer, chunk]) : chunk;
    let off = 0;
    while (buf.length - off >= 5) {
      const len = buf.readInt32BE(off + 1);
      if (buf.length - off < len + 1) break;
      const type = String.fromCharCode(buf[off]);
      const body = buf.subarray(off + 5, off + 1 + len);
      off += len + 1;
      this.dispatch(type, body);
    }
    this.buffer = off === buf.length ? Buffer.alloc(0) : Buffer.from(buf.subarray(off));
    if (this.queue.length > HIGH_WATER && !this.paused) {
      this.paused = true;
      this.stream.pause();
    }
  }

  dispatch(type, body) {
    switch (type) {
      case 'N':
        this.onNotice?.(parseErrorFields(body));
        return;
      case 'S': {
        const [name, value] = cstrings(body, 2);
        this.onParameterStatus?.(name, value);
        return;
      }
      case 'A':
        return; // LISTEN/NOTIFY notifications are not part of the protocol
      default:
        break;
    }
    const msg = parseMessage(type, body);
    if (this.waiter) {
      const w = this.waiter;
      this.waiter = null;
      w.resolve(msg);
    } else {
      this.queue.push(msg);
    }
  }

  /** Next backend message. Rejects when the connection is lost. */
  next() {
    if (this.queue.length) {
      const m = this.queue.shift();
      if (this.paused && this.queue.length < HIGH_WATER / 4) {
        this.paused = false;
        this.stream.resume();
      }
      return m;
    }
    if (this.closed) return Promise.reject(this.closeError);
    if (this.paused) {
      this.paused = false;
      this.stream.resume();
    }
    return new Promise((resolve, reject) => {
      this.waiter = { resolve, reject };
    });
  }

  write(buf) {
    if (this.closed) throw this.closeError ?? new Error('closed');
    this.stream.write(buf);
  }
}

// ---------------------------------------------------------------------------------------------- parsing

function cstrings(body, count) {
  const out = [];
  let p = 0;
  for (let i = 0; i < count; i++) {
    const e = body.indexOf(0, p);
    out.push(body.toString('utf8', p, e));
    p = e + 1;
  }
  return out;
}

export function parseErrorFields(body) {
  const f = {};
  let p = 0;
  while (p < body.length && body[p] !== 0) {
    const code = String.fromCharCode(body[p]);
    const e = body.indexOf(0, p + 1);
    f[code] = body.toString('utf8', p + 1, e);
    p = e + 1;
  }
  return f;
}

function parseMessage(type, body) {
  switch (type) {
    case 'D': {
      const n = body.readInt16BE(0);
      const fields = new Array(n);
      let p = 2;
      for (let i = 0; i < n; i++) {
        const len = body.readInt32BE(p);
        p += 4;
        if (len < 0) fields[i] = null;
        else {
          fields[i] = body.subarray(p, p + len);
          p += len;
        }
      }
      return { type, fields };
    }
    case 'T': {
      const n = body.readInt16BE(0);
      const columns = [];
      let p = 2;
      for (let i = 0; i < n; i++) {
        const e = body.indexOf(0, p);
        const name = body.toString('utf8', p, e);
        p = e + 1;
        columns.push({
          name,
          tableOid: body.readUInt32BE(p),
          columnAttr: body.readInt16BE(p + 4),
          typeOid: body.readUInt32BE(p + 6),
          typeSize: body.readInt16BE(p + 10),
          typmod: body.readInt32BE(p + 12),
          format: body.readInt16BE(p + 16),
        });
        p += 18;
      }
      return { type, columns };
    }
    case 'C':
      return { type, tag: body.toString('utf8', 0, body.length - 1) };
    case 'E':
      return { type, fields: parseErrorFields(body) };
    case 'Z':
      return { type, status: String.fromCharCode(body[0]) };
    case 't': {
      const n = body.readInt16BE(0);
      const oids = [];
      for (let i = 0; i < n; i++) oids.push(body.readUInt32BE(2 + 4 * i));
      return { type, oids };
    }
    case 'G':
    case 'H':
    case 'W':
      return { type, copy: true };
    default:
      // '1' ParseComplete, '2' BindComplete, '3' CloseComplete, 'n' NoData, 'I' EmptyQueryResponse,
      // 's' PortalSuspended, 'c' CopyDone, 'd' CopyData
      return { type, body };
  }
}

// ---------------------------------------------------------------------------------------------- messages

function message(type, parts) {
  let len = 4;
  for (const p of parts) len += p.length;
  const out = Buffer.allocUnsafe(len + 1);
  out[0] = type.charCodeAt(0);
  out.writeInt32BE(len, 1);
  let o = 5;
  for (const p of parts) {
    p.copy(out, o);
    o += p.length;
  }
  return out;
}

const cstr = (s) => Buffer.concat([Buffer.from(s, 'utf8'), Buffer.from([0])]);
const i16 = (n) => {
  const b = Buffer.allocUnsafe(2);
  b.writeInt16BE(n);
  return b;
};
const i32 = (n) => {
  const b = Buffer.allocUnsafe(4);
  b.writeInt32BE(n);
  return b;
};
const u32 = (n) => {
  const b = Buffer.allocUnsafe(4);
  b.writeUInt32BE(n >>> 0);
  return b;
};

export const msg = {
  /** Parse: statement name, SQL, parameter type OIDs (0 = unspecified). */
  parse(name, sql, oids) {
    return message('P', [cstr(name), cstr(sql), i16(oids.length), ...oids.map(u32)]);
  },
  /**
   * Bind: values are Buffers (null = NULL); formats per parameter (0 text, 1 binary); resultFormat for all columns.
   */
  bind(portal, statement, values, formats, resultFormat = 0) {
    const parts = [cstr(portal), cstr(statement), i16(formats.length), ...formats.map(i16), i16(values.length)];
    for (const v of values) {
      if (v == null) parts.push(i32(-1));
      else {
        parts.push(i32(v.length));
        parts.push(v);
      }
    }
    parts.push(i16(1), i16(resultFormat));
    return message('B', parts);
  },
  describe(kind, name) {
    return message('D', [Buffer.from(kind), cstr(name)]);
  },
  execute(portal, maxRows = 0) {
    return message('E', [cstr(portal), i32(maxRows)]);
  },
  close(kind, name) {
    return message('C', [Buffer.from(kind), cstr(name)]);
  },
  sync() {
    return message('S', []);
  },
  flush() {
    return message('H', []);
  },
  query(sql) {
    return message('Q', [cstr(sql)]);
  },
  copyFail(text) {
    return message('f', [cstr(text)]);
  },
};

/** Sends a CancelRequest for a backend on a new connection (PostgreSQL protocol 3.0). */
export function sendCancelRequest(host, port, processId, secretKey) {
  return new Promise((resolve) => {
    const s = net.connect(port, host, () => {
      const b = Buffer.allocUnsafe(16);
      b.writeInt32BE(16, 0);
      b.writeInt32BE(80877102, 4);
      b.writeInt32BE(processId, 8);
      b.writeInt32BE(secretKey, 12);
      s.end(b);
    });
    s.on('error', () => resolve());
    s.on('close', () => resolve());
    s.setTimeout(5000, () => s.destroy());
  });
}
