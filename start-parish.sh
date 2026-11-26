#!/usr/bin/env bash
set -euo pipefail
/opt/java/openjdk/bin/java -Xms24m -Xmx152m -jar parish-backend.jar &
java_pid=$!
dotnet ParishFrontend.dll &
frontend_pid=$!
cleanup() { kill "$java_pid" "$frontend_pid" 2>/dev/null || true; }
trap cleanup EXIT
trap 'exit 0' INT TERM
wait -n "$java_pid" "$frontend_pid"
