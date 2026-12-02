#!/usr/bin/env python3
"""Freeze an Android stable release on the core pair that is ALREADY frozen and verified (owner decision 2026-12-02).

prepare-stable-core.sh follows upstream: it moves the pin to the latest sing-box-extended and fails closed when the
patch series needs a port. On 2026-12-02 upstream moved to v1.14.6-extended-2.7.4, the series did not apply, and the owner
chose to release the next stable on the frozen core v1.14.3-extended-2.7.3 and to port the core as a separate task.

This tool does NOT resolve anything upstream and does NOT change a pin. It re-verifies the previous freeze against the
files on disk (every frozen input digest, core.properties against the frozen sing-box/Amnezia/Xray/Hysteria), and only then
writes the same freeze for the new tag with a "hold" record. A changed core input (core.properties, the patch series, patch
0005) stops it: that is a core change and needs the real preparation.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_core_release_freeze import verify  # noqa: E402


def hold(root: Path, tag: str, reason: str, now: datetime | None = None) -> dict:
    if re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag) is None:
        raise ValueError("Only exact stable tags can be frozen")
    receipt = root / "core-release-freeze.json"
    previous = json.loads(receipt.read_text(encoding="utf-8"))
    if previous["releases"]["android"] == tag:
        return verify(root, "android", tag)
    # The frozen core must be exactly what is on disk now, otherwise this is a core change, not a hold.
    verify(root, "android", previous["releases"]["android"])
    freeze = dict(previous)
    freeze["releases"] = {**previous["releases"], "android": tag}
    freeze["checked_at_utc"] = (now or datetime.now(timezone.utc)).isoformat()
    freeze["hold"] = {
        "carried_from_android": previous["releases"]["android"],
        "owner_decision": "2026-12-02",
        "reason": reason,
    }
    receipt.write_text(json.dumps(freeze, indent=2, ensure_ascii=False) + "\n", encoding="utf-8", newline="\n")
    return verify(root, "android", tag)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument(
        "--reason",
        default="upstream core moved on and the patch series is not ported yet; the verified core pair is carried over",
    )
    args = parser.parse_args()
    freeze = hold(args.root, args.tag, args.reason)
    print(f'Held on the frozen core {freeze["singbox"]["version"]} for Android {args.tag} (carried from {freeze["hold"]["carried_from_android"]})')
