#!/usr/bin/env bash
# Real-data test of hold_stable_core.py: the real freeze and the real core inputs of this checkout, copied to a temp root.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/core-patches"
cp "$ROOT/core-release-freeze.json" "$ROOT/core.properties" "$TMP/"
cp "$ROOT/core-patches/series.sha256" "$ROOT/core-patches/0005-official-amnezia-wg-unified.patch" "$TMP/core-patches/"
OLD="$(python3 -c "import json,sys;print(json.load(open(sys.argv[1]))['releases']['android'])" "$TMP/core-release-freeze.json")"
python3 "$ROOT/scripts/hold_stable_core.py" v9.9.9 --root "$TMP" | grep -q "Held on the frozen core"
python3 "$ROOT/scripts/check_core_release_freeze.py" android v9.9.9 --root "$TMP" > /dev/null
python3 -c "
import json,sys
f=json.load(open(sys.argv[1])); o=json.load(open(sys.argv[2]))
assert f['releases']['android']=='v9.9.9' and f['hold']['carried_from_android']==sys.argv[3]
assert f['singbox']==o['singbox'] and f['inputs']==o['inputs'] and f['amnezia']==o['amnezia']
" "$TMP/core-release-freeze.json" "$ROOT/core-release-freeze.json" "$OLD"
# a changed core input is a core change, not a hold
printf '\n# changed\n' >> "$TMP/core.properties"
if python3 "$ROOT/scripts/hold_stable_core.py" v9.9.10 --root "$TMP" 2>/dev/null; then echo "hold accepted a changed core input" >&2; exit 1; fi
# --patch-change (owner 2026-12-14): the same core versions with a changed patch series are frozen anew...
cp "$ROOT/core.properties" "$TMP/core.properties"
printf '\n' >> "$TMP/core-patches/series.sha256"
python3 "$ROOT/scripts/hold_stable_core.py" v9.9.11 --patch-change --root "$TMP" | grep -q "same core"
python3 "$ROOT/scripts/check_core_release_freeze.py" android v9.9.11 --root "$TMP" > /dev/null
python3 -c "
import json,sys
f=json.load(open(sys.argv[1])); o=json.load(open(sys.argv[2]))
assert f['singbox']==o['singbox'] and f['amnezia']==o['amnezia'] and 'hold' not in f and f['patch_change']['carried_from_android']=='v9.9.9'
" "$TMP/core-release-freeze.json" "$ROOT/core-release-freeze.json"
# ...but a changed core VERSION is refused and the receipt stays as it was.
cp "$TMP/core-release-freeze.json" "$TMP/before.json"
sed -i 's/^CORE_TAG=.*/CORE_TAG=v1.14.9-extended-2.7.5/' "$TMP/core.properties"
if python3 "$ROOT/scripts/hold_stable_core.py" v9.9.12 --patch-change --root "$TMP" 2>/dev/null; then echo "patch-change accepted a version change" >&2; exit 1; fi
cmp -s "$TMP/core-release-freeze.json" "$TMP/before.json" || { echo "patch-change left a changed receipt" >&2; exit 1; }
echo "hold_stable_core.py: ok"
