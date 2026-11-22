// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

// Minimal leveled logger writing to stderr. Never receives credentials; SQL text only when logCommandText is on.

const LEVELS = { error: 0, warn: 1, info: 2, debug: 3 };

export function createLogger(level = 'info', sink = (line) => process.stderr.write(line + '\n')) {
  const max = LEVELS[level] ?? LEVELS.info;
  const log = (lvl) => (message, err) => {
    if (LEVELS[lvl] > max) return;
    try {
      let line = `${new Date().toISOString()} ${lvl.toUpperCase()} ${message}`;
      if (err) line += ' ' + (err && err.stack ? err.stack : String(err));
      sink(line);
    } catch {
      // logging never fails a request
    }
  };
  return { error: log('error'), warn: log('warn'), info: log('info'), debug: log('debug') };
}

export const silentLogger = { error() {}, warn() {}, info() {}, debug() {} };
