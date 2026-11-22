#!/usr/bin/env bash
# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# Runs the conformance suite against a running DbProxy server.
#   run-suite.sh <server-url> <server-name> [extra xunit args...]
# Environment:
#   DBPROXY_DATABASE_NAME  database (and SQLite file) used by the run; the server must use the same (default dbproxy_test)
#   DBPROXY_DATABASES      comma list of databases to test (default: all four)
#   DBPROXY_TRACE_DIR      where native/proxy traces are written (default: conformance/results/<server-name>)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
URL="$1"; NAME="$2"; shift 2
export PATH="/opt/dotnet:$PATH" DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
PROJECT="$ROOT/conformance/dotnet/DbProxy.Conformance"
# Each server gets its own build output so that concurrent runs do not share bin/obj.
ARTIFACTS="${DBPROXY_ARTIFACTS:-$ROOT/conformance/.build/$NAME}"
dotnet build "$PROJECT" -c Release --artifacts-path "$ARTIFACTS" -v quiet -nologo 1>/dev/null
export DBPROXY_SERVER_URL="$URL" DBPROXY_SERVER_NAME="$NAME"
export DBPROXY_TRACE_DIR="${DBPROXY_TRACE_DIR:-$ROOT/conformance/results/$NAME}"
rm -rf "$DBPROXY_TRACE_DIR"
DLL=$(find "$ARTIFACTS/bin/DbProxy.Conformance" -name DbProxy.Conformance.dll | head -1)
cd "$(dirname "$DLL")"
dotnet DbProxy.Conformance.dll "$@"
