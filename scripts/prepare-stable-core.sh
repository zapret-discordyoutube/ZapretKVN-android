#!/usr/bin/env bash
set -euo pipefail

# Подготовка ядер к стабильному релизу Android одной командой.
#
# Версии ядер у Windows и Android замораживаются парой. Скрипт сам находит
# последний стабильный релиз Windows и запускает общую подготовку: она сверяет
# upstream, при отставании Android перегенерирует серию патчей Hysteria
# (scripts/update_hysteria_core.py) и записывает core-release-freeze.json в оба
# репозитория. Ничего не коммитит и не публикует: изменения нужно проверить
# сборкой и закоммитить до тега.
#
#   scripts/prepare-stable-core.sh v0.4.11
#   scripts/prepare-stable-core.sh v0.6.84 --hold    # carry the frozen core pair over, no upstream lookup

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TAG="${1:-}"
WINDOWS_ROOT="${ZAPRET_WINDOWS_ROOT:-$PROJECT_ROOT/../windows}"

if [[ ! "$TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Usage: $0 vMAJOR.MINOR.PATCH" >&2
    exit 2
fi
# Owner decision 2026-12-02: freeze the new tag on the core pair that is already frozen and verified, without resolving
# upstream (used while the patch series is not ported to the newest sing-box-extended; see scripts/hold_stable_core.py).
if [[ "${2:-}" == "--hold" ]]; then
    exec python3 "$PROJECT_ROOT/scripts/hold_stable_core.py" "$TAG" --root "$PROJECT_ROOT"
fi
[[ -f "$WINDOWS_ROOT/scripts/prepare_core_release.py" ]] || {
    echo "Windows repository not found: $WINDOWS_ROOT (set ZAPRET_WINDOWS_ROOT)" >&2
    exit 1
}

git -C "$WINDOWS_ROOT" fetch --quiet --tags origin
# Only stable tags pair: the Windows repository also carries dev tags (v0.9.0-devN) that sort above the stable ones.
WINDOWS_TAG="$(git -C "$WINDOWS_ROOT" tag --list 'v[0-9]*.[0-9]*.[0-9]*' --sort=-v:refname | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -n 1 || true)"
[[ "$WINDOWS_TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || {
    echo "No stable Windows tag found in $WINDOWS_ROOT" >&2
    exit 1
}

exec python3 "$WINDOWS_ROOT/scripts/prepare_core_release.py" \
    --windows-version "${WINDOWS_TAG#v}" \
    --android-tag "$TAG" \
    --android-root "$PROJECT_ROOT"
