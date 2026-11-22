// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Hooks into tedious so that DbProxy can reproduce Microsoft.Data.SqlClient exactly.
//
// tedious converts decimal/numeric/money to JavaScript numbers and date/time types to Date objects (losing
// precision beyond 15-17 digits and below 1 ms), and does not expose the CurCmd field of DONE tokens. The hooks
// below keep the exact TDS bytes of those values next to tedious' value and report DONE tokens with all fields.
// They act only on connections whose config.options carry the DBPROXY symbol (connections opened by DbProxy);
// other users of the same tedious copy in the process are unaffected.

import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const valueParser = require('tedious/lib/value-parser.js');
const handlerModule = require('tedious/lib/token/handler.js');

export const DBPROXY = Symbol.for('dbproxy.tedious');
export const RAW = Symbol.for('dbproxy.tedious.raw');

/** Types whose exact bytes are needed (tedious' JS values lose precision for them). */
const RAW_TYPES = new Set([
  'DecimalN', 'NumericN', 'Decimal', 'Numeric', 'Money', 'SmallMoney', 'MoneyN', 'DateTime', 'SmallDateTime',
  'DateTimeN', 'Date', 'Time', 'DateTime2', 'DateTimeOffset', 'Variant',
]);

let installed = false;

export function installTediousHooks() {
  if (installed) return;
  installed = true;
  const original = valueParser.readValue;
  valueParser.readValue = function dbproxyReadValue(buf, offset, metadata, options) {
    const result = original(buf, offset, metadata, options);
    if (options && options[DBPROXY] && result.value !== null && RAW_TYPES.has(metadata.type.name)) {
      result.value = { [RAW]: Buffer.from(buf.subarray(offset, result.offset)), value: result.value };
    }
    return result;
  };
  const proto = handlerModule.RequestTokenHandler.prototype;
  for (const kind of ['onDone', 'onDoneInProc', 'onDoneProc']) {
    const fn = proto[kind];
    proto[kind] = function dbproxyDone(token) {
      if (this.connection.config.options[DBPROXY] && !this.request.canceled) {
        this.request.emit('dbproxyDone', kind, token, this.connection.procReturnStatusValue);
      }
      return fn.call(this, token);
    };
  }
}
