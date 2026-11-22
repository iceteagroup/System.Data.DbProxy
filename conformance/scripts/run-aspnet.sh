#!/usr/bin/env bash
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# Builds and starts the standalone ASP.NET Core server with the conformance targets, runs the suite against it
# over HTTP, and stops the server.   run-aspnet.sh [extra xunit args...]
# DBPROXY_SERVE_ONLY=1: start the server and keep it running instead of running the suite.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
export PATH="/opt/dotnet:$PATH" DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
PORT="${DBPROXY_ASPNET_PORT:-5100}"
PASSWORD="${DBPROXY_TEST_PASSWORD:-DbProxy_Test_2026!}"
ARTIFACTS="$ROOT/conformance/.build/aspnet-host"
dotnet build "$ROOT/server/aspnet/src/DbProxy.Server.Host" -c Release --artifacts-path "$ARTIFACTS" -v quiet -nologo 1>/dev/null

# conformance.json -> ASP.NET configuration through environment variables
eval "$(python3 "$HERE/config-from-json.py" | python3 "$HERE/aspnet-env.py")"

DLL=$(find "$ARTIFACTS/bin/DbProxy.Server.Host" -name DbProxy.Server.Host.dll | head -1)
LOG="$ROOT/conformance/results/aspnet-host.log"
mkdir -p "$(dirname "$LOG")"
ASPNETCORE_URLS="http://127.0.0.1:$PORT" Logging__LogLevel__Default=Warning dotnet "$DLL" > "$LOG" 2>&1 &
PID=$!
trap 'kill $PID 2>/dev/null || true' EXIT
for i in $(seq 1 60); do curl -fs "http://127.0.0.1:$PORT/dbproxy/" >/dev/null && break; sleep 0.5; done
if [ -n "${DBPROXY_SERVE_ONLY:-}" ]; then
  # Keep serving (benchmarks, manual tests) until the script is stopped.
  echo "Serving on http://localhost:$PORT/dbproxy (database ${DBPROXY_DATABASE_NAME:-dbproxy_test}); stop with Ctrl+C."
  wait $PID
  exit 0
fi
"$HERE/run-suite.sh" "http://localhost:$PORT/dbproxy" aspnet "$@"
