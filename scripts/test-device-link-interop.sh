#!/usr/bin/env bash
# The phone's side of the device link (Kotlin) against the real Windows side (C#), over real TLS on this machine.
# usage: scripts/test-device-link-interop.sh WINDOWS_TREE   (needs a .NET 10 SDK: DOTNET=/path/to/dotnet)
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WINDOWS_TREE="${1:?the tree of the Windows app}"
DOTNET="${DOTNET:-dotnet}"
work="$(mktemp -d)"
host=""
trap '[[ -z "$host" ]] || kill "$host" 2>/dev/null || true; rm -rf "$work"' EXIT
export KVN_LINK_HOST_FILE="$work/host"
KVN_LINK_HOST_SECONDS="${KVN_LINK_HOST_SECONDS:-300}" "$DOTNET" test "$WINDOWS_TREE/tests/Kvn.Tests/Kvn.Tests.csproj" -c Release -nologo -v:q \
    -p:EnableWindowsTargeting=true --filter 'FullyQualifiedName~DeviceLinkHostTests' >"$work/host.log" 2>&1 &
host=$!
for _ in $(seq 240); do
    [[ -f "$KVN_LINK_HOST_FILE" ]] && break
    kill -0 "$host" 2>/dev/null || { cat "$work/host.log" >&2; exit 1; }
    sleep 1
done
[[ -f "$KVN_LINK_HOST_FILE" ]] || { echo "the Windows side did not start" >&2; exit 1; }
cd "$PROJECT_ROOT"
./gradlew :device-link:testDebugUnitTest --rerun-tasks -q
python3 - "$PROJECT_ROOT/device-link/build/test-results/testDebugUnitTest" <<'PY'
import pathlib, sys, xml.etree.ElementTree as ET
total = skipped = 0
for path in pathlib.Path(sys.argv[1]).glob("*.xml"):
    suite = ET.parse(path).getroot()
    print(f"{suite.get('name')}: {suite.get('tests')} tests, {suite.get('skipped')} skipped, {suite.get('failures')} failed")
    total += int(suite.get("tests")); skipped += int(suite.get("skipped"))
if skipped or not total:
    sys.exit("the interop tests did not run")
PY
