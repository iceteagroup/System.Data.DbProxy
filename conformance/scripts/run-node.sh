#!/usr/bin/env bash
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# Installs and starts the Node.js server with the conformance targets, runs the suite against it over HTTP, and
# stops the server.   run-node.sh [extra xunit args...]
# Environment: DBPROXY_NODE_PORT (default 5300), DBPROXY_DATABASE_NAME (e.g. dbproxy_node), DBPROXY_DATABASES.
# DBPROXY_SERVE_ONLY=1: start the server and keep it running instead of running the suite.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
export PATH="/opt/dotnet:$PATH" DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
PORT="${DBPROXY_NODE_PORT:-5300}"
SERVER="$ROOT/server/node"

if [ ! -d "$SERVER/node_modules" ]; then
  if [ -f "$SERVER/package-lock.json" ]; then (cd "$SERVER" && npm ci --no-audit --no-fund >/dev/null); else (cd "$SERVER" && npm install --no-audit --no-fund >/dev/null); fi
fi

# conformance.json -> Node server configuration
mkdir -p "$ROOT/conformance/results"
CONFIG="$ROOT/conformance/results/node-server.json"
python3 "$HERE/config-from-json.py" | python3 -c '
import json, sys
c = json.load(sys.stdin)
port = int(sys.argv[1])
targets = {}
for t in c["targets"]:
    p = t["provider"]
    if p == "sqlite":
        conn = {"file": t["file"]}
    elif p == "sqlserver":
        conn = {"host": t["host"], "port": t["port"], "database": t["database"], "encrypt": True, "trustServerCertificate": True}
    elif p == "oracle":
        conn = {"host": t["host"], "port": t["port"], "service": t["service"]}
    else:
        conn = {"host": t["host"], "port": t["port"], "database": t["database"]}
    targets[t["name"]] = {"provider": p, "connection": conn, "allowedOptions": t["allowedOptions"],
                          "allowChangeDatabase": c["allowChangeDatabase"]}
json.dump({"basePath": "/dbproxy", "listen": {"host": "127.0.0.1", "port": port}, "allowInsecureLoopback": True,
           "idleTimeoutSeconds": c["idleTimeoutSeconds"], "allowedOrigins": c["allowedOrigins"], "logLevel": "warn",
           "targets": targets}, sys.stdout, indent=2)
' "$PORT" > "$CONFIG"

LOG="$ROOT/conformance/results/node-server.log"
node "$SERVER/bin/dbproxy-server.js" --config "$CONFIG" > "$LOG" 2>&1 &
PID=$!
trap 'kill $PID 2>/dev/null || true' EXIT
for i in $(seq 1 60); do curl -fs "http://127.0.0.1:$PORT/dbproxy/" >/dev/null && break; sleep 0.5; done
if [ -n "${DBPROXY_SERVE_ONLY:-}" ]; then
  # Keep serving (benchmarks, manual tests) until the script is stopped.
  echo "Serving on http://localhost:$PORT/dbproxy (database ${DBPROXY_DATABASE_NAME:-dbproxy_test}); stop with Ctrl+C."
  wait $PID
  exit 0
fi
"$HERE/run-suite.sh" "http://localhost:$PORT/dbproxy" node "$@"
