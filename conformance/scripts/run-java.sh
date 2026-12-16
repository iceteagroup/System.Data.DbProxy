#!/usr/bin/env bash
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# Builds and starts the standalone Java server with the conformance targets, runs the suite against it over HTTP,
# and stops the server.   run-java.sh [extra xunit args...]
# Environment: DBPROXY_JAVA_PORT (default 5200), DBPROXY_DATABASE_NAME (default dbproxy_java), plus those of run-suite.sh.
# DBPROXY_SERVE_ONLY=1: start the server and keep it running instead of running the suite.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
export PATH="/opt/dotnet:$PATH" DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
PORT="${DBPROXY_JAVA_PORT:-5200}"
export DBPROXY_DATABASE_NAME="${DBPROXY_DATABASE_NAME:-dbproxy_java}"
(cd "$ROOT/server/java" && mvn -q -B package -DskipTests)
JAR=$(ls "$ROOT"/server/java/target/dbproxy-server-*-standalone.jar | head -1)

# conformance.json -> Java server configuration (JSON)
BUILD="$ROOT/conformance/.build/java"
mkdir -p "$BUILD"
CONFIG="$BUILD/dbproxy-java.json"
python3 "$HERE/config-from-json.py" | python3 -c '
import json, sys
c = json.load(sys.stdin)
port = int(sys.argv[1])
out = {"basePath": "/dbproxy", "listen": {"host": "127.0.0.1", "port": port}, "allowInsecureLoopback": True,
       "idleTimeoutSeconds": c["idleTimeoutSeconds"], "allowedOrigins": c["allowedOrigins"], "targets": {}}
for t in c["targets"]:
    p = t["provider"]
    if p == "sqlite":
        url = "jdbc:sqlite:" + t["file"]
    elif p == "postgresql":
        url = "jdbc:postgresql://%s:%s/%s" % (t["host"], t["port"], t["database"])
    elif p == "sqlserver":
        url = "jdbc:sqlserver://%s:%s;databaseName=%s;encrypt=true;trustServerCertificate=true" % (t["host"], t["port"], t["database"])
    elif p == "oracle":
        url = "jdbc:oracle:thin:@//%s:%s/%s" % (t["host"], t["port"], t["service"])
    else:
        url = "jdbc:mariadb://%s:%s/%s" % (t["host"], t["port"], t["database"])
    out["targets"][t["name"]] = {"provider": p, "url": url, "allowedOptions": t["allowedOptions"],
                                 "allowChangeDatabase": c["allowChangeDatabase"]}
json.dump(out, sys.stdout, indent=2)
' "$PORT" > "$CONFIG"

LOG="$ROOT/conformance/results/java-server.log"
mkdir -p "$(dirname "$LOG")"
java ${DBPROXY_JAVA_OPTS:-} -jar "$JAR" --config "$CONFIG" > "$LOG" 2>&1 &
PID=$!
trap 'kill $PID 2>/dev/null || true' EXIT
UP=0
for i in $(seq 1 60); do
  if curl -fs "http://127.0.0.1:$PORT/dbproxy/" >/dev/null; then UP=1; break; fi
  kill -0 $PID 2>/dev/null || break
  sleep 0.5
done
if [ "$UP" != 1 ]; then echo "The Java server did not start; see $LOG" >&2; tail -20 "$LOG" >&2; exit 1; fi
if [ -n "${DBPROXY_SERVE_ONLY:-}" ]; then
  # Keep serving (benchmarks, manual tests) until the script is stopped.
  echo "Serving on http://localhost:$PORT/dbproxy (database ${DBPROXY_DATABASE_NAME:-dbproxy_test}); stop with Ctrl+C."
  wait $PID
  exit 0
fi
"$HERE/run-suite.sh" "http://localhost:$PORT/dbproxy" java "$@"
