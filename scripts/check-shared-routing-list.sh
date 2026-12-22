#!/usr/bin/env bash
set -euo pipefail

# The list of domains that always go through the VPN (googlevideo.com and friends) is ONE canonical file kept
# byte-identical in both repositories:
#   android/shared/always-proxy-domains.json
#   next/shared/always-proxy-domains.json   (the Windows app; the Python archive windows/ is gone since 2026-12-03)
# Each repository's tests check that its own consumers (the Kotlin list; next's AlwaysProxyListTests on the shipped template) match its copy;
# this script checks that the two copies match each other. Run by scripts/prepare-release.sh before a release.
#
# Without arguments it also compares shared/outage-cases.json, the cases both outage modules are tested on, and
# shared/region-locked-domains.json, the names of the services that refuse a Russian address themselves.
#
# Usage: scripts/check-shared-routing-list.sh [ANDROID_FILE WINDOWS_FILE]   (defaults to the two repository paths)
# Exit codes: 0 identical; 1 different or missing; 2 usage. A missing Windows repository is reported, not ignored.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
WINDOWS_ROOT="${ZAPRET_WINDOWS_REPO:-$PROJECT_ROOT/../next}"

if [[ $# -eq 0 ]]; then
    ANDROID_FILE="$PROJECT_ROOT/shared/always-proxy-domains.json"
    WINDOWS_FILE="$WINDOWS_ROOT/shared/always-proxy-domains.json"
elif [[ $# -eq 2 ]]; then
    ANDROID_FILE="$1"
    WINDOWS_FILE="$2"
else
    echo "Usage: $0 [ANDROID_FILE WINDOWS_FILE]" >&2
    exit 2
fi

if [[ $# -eq 0 ]] && ! cmp "$PROJECT_ROOT/shared/outage-cases.json" "$WINDOWS_ROOT/shared/outage-cases.json"; then
    echo "check-shared-routing-list: the outage cases (the :outage module and Kvn.Outage are held to one file) differ or are missing" >&2
    exit 1
fi

if [[ $# -eq 0 ]] && ! cmp "$PROJECT_ROOT/shared/device-link-cases.json" "$WINDOWS_ROOT/shared/device-link-cases.json"; then
    echo "check-shared-routing-list: the device link cases (the :device-link module and Kvn.Link speak one protocol) differ or are missing" >&2
    exit 1
fi

if [[ $# -eq 0 ]] && ! cmp "$PROJECT_ROOT/shared/region-locked-domains.json" "$WINDOWS_ROOT/shared/region-locked-domains.json"; then
    echo "check-shared-routing-list: the names of the services that refuse a Russian address (RegionLockedDomains, Kvn.Slots/RegionLocked) differ or are missing" >&2
    exit 1
fi

# The cases of the links of our own service (LinkDevices in both apps). The Windows file comes with the branch that has the Windows part; until it is on main its absence is said, not failed.
if [[ $# -eq 0 && ! -f "$WINDOWS_ROOT/shared/link-devices-cases.json" ]]; then
    echo "check-shared-routing-list: note: the Windows app has no shared/link-devices-cases.json yet"
elif [[ $# -eq 0 ]] && ! cmp "$PROJECT_ROOT/shared/link-devices-cases.json" "$WINDOWS_ROOT/shared/link-devices-cases.json"; then
    echo "check-shared-routing-list: the cases of the links of our service (LinkDevices of both apps) differ" >&2
    exit 1
fi

for file in "$ANDROID_FILE" "$WINDOWS_FILE"; do
    if [[ ! -f "$file" ]]; then
        echo "check-shared-routing-list: missing $file" >&2
        exit 1
    fi
done

android_hash="$(sha256sum "$ANDROID_FILE" | cut -d' ' -f1)"
windows_hash="$(sha256sum "$WINDOWS_FILE" | cut -d' ' -f1)"
if [[ "$android_hash" != "$windows_hash" ]]; then
    echo "check-shared-routing-list: the two copies differ" >&2
    echo "  android: $android_hash  $ANDROID_FILE" >&2
    echo "  windows: $windows_hash  $WINDOWS_FILE" >&2
    echo "  Fix: copy the edited file over the other one, then update ForcedProxyDomains.suffixes and the four Windows templates (their tests say what is missing)." >&2
    exit 1
fi
echo "shared routing list: identical in both repositories ($android_hash)"
