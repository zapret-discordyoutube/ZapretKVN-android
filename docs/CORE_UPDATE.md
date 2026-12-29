# Обновление встроенных модулей ядра (Hysteria и другие Go-зависимости патчей)

sing-box-extended на Android собирается из исходников с серией патчей
`core-patches/0001…0025`. Часть зависимостей живёт не в `core.properties`, а в
`go.mod`/`go.sum`, которые эти патчи добавляют. Так устроена официальная
Hysteria: `github.com/apernet/hysteria/{core,extras}/v2` вшиты в libbox патчем
`0003-official-hysteria2-core.patch`, а `0005` снова трогает соседние строки
`go.mod`. Поэтому новая версия Hysteria — это перегенерация серии, а не правка
одной строки.

Какую версию брать, решает Windows: `scripts/resolve_core_versions.py` в
репозитории windows выбирает последний стабильный `app/vX.Y.Z`, а
`check_core_release_freeze.py` требует тот же `HYSTERIA_CORE_TAG` на Android.
Отставание останавливает подготовку Android-релиза, незаметно отстать нельзя.

## Автоматически

Обычно делать руками ничего не нужно. Подготовка стабильного релиза сама
находит отставание и перегенерирует серию:

```bash
scripts/prepare-stable-core.sh vMAJOR.MINOR.PATCH
```

Она берёт последний стабильный релиз Windows, запускает общую
`prepare_core_release.py`, а та при отставании Android вызывает
`scripts/update_hysteria_core.py --tag app/vX.Y.Z --write`. Скрипт выполняет
процедуру ниже во временной копии и пишет в репозиторий, только если прежние
патчи воспроизводятся байт в байт, `go mod tidy -diff` не требует изменений
`go.mod`, а затронутые пакеты компилируются с боевыми тегами. `libbox.aar`
после смены пинов пересобирает preBuild-хук Gradle. Отдельно обновление
запускается так же: без `--write` — только проверка.

Автоматика отказывает и ничего не пишет, когда новая Hysteria меняет состав
модулей `go.mod`, требует новых `// indirect`-строк, конфликтует с патчами вне
`go.mod`/`go.sum` или не компилируется. Тогда остаётся ручная процедура.

## Процедура (вручную, если автоматика отказала)

1. Копия исходников ядра (не `git clone --shared`: `core-build/source` —
   неглубокий клон), в скриптах только `git -C "$SB"`:

   ```bash
   cp -a core-build/source "$SB"
   ```

2. Серия патчей цепочкой коммитов с тегами `p0000`…`p0005` (`git apply` +
   `commit` по порядку из `core-patches/series.sha256`). Проверка настройки
   диффа: `git -C "$SB" diff --abbrev=8 p0002 p0003` байт в байт совпадает с
   `0003-official-hysteria2-core.patch` — тогда в новых патчах изменится только
   то, что вы поменяли.

3. На `p0003`, с тем Go, что в `GO_VERSION` (`GOTOOLCHAIN=local`):

   ```bash
   go get github.com/apernet/hysteria/core/v2@vX.Y.Z github.com/apernet/hysteria/extras/v2@vX.Y.Z
   ```

   `go get` поднимает и транзитивные зависимости (quic-go, testify). Проверьте
   `go mod tidy -diff`: если он требует новую `// indirect`-строку в `go.mod`,
   добавьте только её. Полный `tidy` на этом шаге не запускать — он перестраивает
   блоки из `0001`. Из `go.sum` уберите только хеши прежней Hysteria и прежнего
   quic-go.

4. `git cherry-pick p0004 p0005`. В `0005` ожидаем конфликт в `go.mod`: он
   переносит amneziawg-go из косвенных в прямые, а рядом стоит quic-go. Итог:
   строки amneziawg в блоке `// indirect` нет, quic-go — новый.

5. На финальном состоянии (после `protocol/xraycore/prepare.sh`):
   `go mod tidy -diff` не требует изменений `go.mod`, а
   `go test -count=1 -run '^$' -tags … ./protocol/hysteria2 ./protocol/xraycore
   ./parser/link ./route/rule ./transport/wireguard` компилируется.

6. Новые патчи — `git diff --abbrev=8` между соседними тегами; пересчитать
   `core-patches/series.sha256`, `CORE_PATCH_SHA256`, `HYSTERIA_CORE_TAG`,
   `HYSTERIA_CORE_COMMIT` (`go mod download -json …@vX.Y.Z` → `Origin.Hash`),
   обновить версию в `docs/THIRD_PARTY_NOTICES.md` и
   `app/src/main/res/raw/third_party_notices.txt` (файлы одинаковые).

7. Полный `scripts/build-core.sh` (Go из `GO_VERSION` первым в `PATH`,
   `ANDROID_HOME`), затем unit-тесты и `scripts/verify-project.sh`.

## Что умеет и чего не умеет автоматика (2026-11-15, переход на app/v2.14.0)

Первый запуск `update_hysteria_core.py` после перехода на sing-box-extended 2.7.3 показал четыре скрытых дефекта; все
исправлены и покрыты `scripts/test-update-hysteria-core.sh` (входит в `verify-project.sh`):

- Серия писалась в несколько заходов: патчи 0001-0008 с 7-символьными хешами в строках `index`, 0009 и дальше с 8.
  Доказательство «каждый патч воспроизводится из цепочки коммитов» теперь сравнивает всё, кроме самих хешей `index`
  (их `git apply` не читает, а перенесённые на новую базу патчи хранят хеши старой), и диффит каждый патч той длиной
  хеша, с которой он записан. Изменённый хунк или режим файла по-прежнему отказ.
- Подмена версии при конфликте `go.mod` теперь не зависит от `// indirect`: патч 0006 переносит quic-go из косвенных в
  прямые, и старая версия оставалась в итоговом `go.mod`.
- Пустая строка контекста в `go mod tidy -diff` считалась изменением.
- Новая Hysteria может перестать нуждаться в косвенных зависимостях серии (2.14.0: пять строк). Если `tidy` требует
  только удалить строки `// indirect`, они удаляются в последнем патче серии (его дифф показывает удаление, прежние
  патчи не меняются). Любое другое требование `tidy` остаётся отказом.

`--keep КАТАЛОГ` оставляет рабочую копию (каталог не должен существовать) для разбора отказа.

Если новая Hysteria меняет API, нужен ПОВТОРНЫЙ патч серии, а не правка выпущенных. Для 2.14.0 это
`0015-hysteria-2-14-api-and-xray-quic-go.patch`: тестовый двойник `server.Outbound` под новую сигнатуру
(`*RequestInfo` в `TCP`/`UDP`/`CheckUDP`) и `protocol/xraycore/xray-quic-go-http-stream.patch`, который `prepare.sh`
применяет к скопированному исходнику Xray. Это ПЕРВОЕ локальное изменение кода протокола Xray и исключение из правила
«копируется без правок» (решение владельца 2026-11-15): официальная Hysteria 2.14.0 требует apernet/quic-go v0.65.1,
а Xray v26.11.9 написан под v0.61.1, и один вызов транспорта MASQUE (`HTTPStream()`) возвращает лишнюю ошибку.
`git apply` отказывает, если контекст исходника Xray изменился. Исключение снимается, когда закреплённый Xray
собирается с quic-go, который требует Hysteria: тогда удалить патч Xray и шаг в `prepare.sh`.

## Версия Go

`GO_VERSION` на Android и `amnezia.toolchain` в `core-lock.windows-x64.json`
обязаны совпадать (`check_core_release_freeze.py`). Поднимаются вместе: toolchain
ставится в `~/.local/share/toolchains/go-X.Y.Z` (SHA-256 из
`https://go.dev/dl/?mode=json`), `/usr/local/bin/go` переключается после коммита
пинов, в `.forgejo/workflows/*.yml` меняется `go-version`.

## Xray pin (added 2026-11-09)

Android builds Xray from source, so its pin is moved by hand: edit `XRAY_CORE_MODULE` / `XRAY_CORE_COMMIT` in `core.properties`
(Xray stopped publishing Go-module tags after `v1.260327.0`, so use the commit's pseudo-version from
`go list -m -json github.com/xtls/xray-core@<commit>`), add a NEW core patch for any source or `go.mod` change (see `0014`), and
check which Go version the release needs (`go` line of its `go.mod`; the pair shares one toolchain). The freeze
(`next/tools/cores/scripts/prepare_core_release.py`) now compares the Android commit with the commit of the Windows-selected Xray tag and
stops when Android lags, so the pin cannot fall behind silently again.

## Releasing on the frozen core (hold), owner decision 2026-12-02

`scripts/prepare-stable-core.sh vX` follows upstream and fails closed when the newest sing-box-extended needs a port (a new sing
version without a verified UDP patch entry, or a core patch that no longer applies). On 2026-12-02 upstream moved to
`v1.14.6-extended-2.7.4` while the pin was `v1.14.3-extended-2.7.3`: the sing `v0.9.7-extended-1.2.2` passes the UDP patch check,
but about a dozen patches of the series (0001 go.mod/go.sum, hysteria2 outbound, xraycore, dialer resolve.go, 0036) need hand
rebasing and a libbox rebuild. The owner chose to release the next stable on the frozen core and to port the core as its own task.

`scripts/prepare-stable-core.sh vX --hold` (`scripts/hold_stable_core.py`, test `scripts/test-hold-stable-core.sh`, run by
`verify-project.sh`) resolves nothing upstream and changes no pin. It re-verifies the previous freeze against the files on disk
(frozen input digests, `core.properties` against the frozen sing-box/Amnezia/Xray/Hysteria) and writes the same freeze for the new
tag with a `hold` record (carried-from tag, date, reason). Any change to a core input stops it: that is a core change and needs
the real preparation. The Windows half of the pair is not touched: the Windows app is the C# app now and keeps its own core locks.

**A core patch between two releases: freeze for the next version in the same push.** `scripts/test-hold-stable-core.sh` compares the freeze
with the files of the checkout, so a commit that changes `core.properties` or `core-patches/` alone makes `verify-project.sh` and the
Forgejo build stop with `Frozen core input changed: core.properties` before anything is compiled (runs 876 on 2026-12-28 and 881, 882 on
2026-12-29, patch 0067). The release does not have to be near: run `scripts/prepare-stable-core.sh v<next version> --patch-change` and push
the new `core-release-freeze.json` together with the patch. Run it again for the same version after every further patch, never for a version
that is already published.

## The port to sing-box-extended v1.14.6-extended-2.7.4 (2026-12-02)

The hold of 0.6.84 was a stop-gap; the core was ported the same day. Record of what the port needed, for the next one:

- **Method.** The 36 patches were applied one commit each on the old base (`d9442d14`), then cherry-picked onto the new tag in order (git needs no
  shared history for a cherry-pick: the parent of each commit is its merge base). Both are shallow clones. go.mod/go.sum conflicts were taken
  from upstream and rebuilt once at the end (`go mod edit` of the series' requirements, then `go mod tidy`), which became ONE new patch,
  `0037-go-mod-for-1-14-6`: the ported patches no longer carry go.mod/go.sum hunks. Patches were regenerated with `git diff --abbrev=8`
  and checked with `scripts/check-core-patches.sh` (strict, no fuzz).
- **What upstream had changed under our patches.** (1) `resolveDialer.ListenPacketWithDestination` and the `PacketDialerWithDestination`
  interface now exist upstream, so the dialer part of 0003/0004 collapsed to upstream's code. (2) Dialing was refactored:
  `DefaultDialer.DialParallelNetwork` takes the primary family from `addresses[0].Is6()` and the package function with a `preferIPv6`
  flag is gone, so the family memory of 0020 now reorders the address list (`familymemory.Default.Order`/`OrderPacket`) before the race
  and records the winner; `dialRemembered` and `RememberSucceeded` stay. (3) `protocol/vless/outbound.go` changed upstream; 0004 deletes
  it (Xray owns VLESS), so the change was dropped with it. (4) libbox: `PlatformInterface.useProcFS` was removed, connection owner is
  platform-only now, so `AndroidPlatformAdapter` lost its override (it forced exactly that). Everything else (hysteria2 official client,
  xraycore, naivecore, WARP patches) applied with textual merges and compiled unchanged.
- **UDP patch.** `core-patches/sing-udp.json` got the entry for sing `v0.9.7-extended-1.2.2` (commit `a5934bcc`, same `sing-udp-v9.patch`);
  the file is byte-identical in the Windows repository (sha256 `67f93bcf…`).
- **Gate.** The real `scripts/build-core.sh` (all Go tests, host sing-box, 3-ABI libbox) passes; `-race` tests of dialer, familymemory,
  xraycore, naivecore, hysteria2 and kvndesync pass; the Windows test executables of the patched packages pass on win10.
- **Freeze.** The Windows half of the pair is now `next/tools/cores` (lock, series and scripts moved there on 2026-12-02);
  `prepare-stable-core.sh` points there and reads the Windows stable from the `v0.9.N` tags of `next/`. Owner rule 2026-12-02: the
  frozen cores must be the same on both platforms.

## The port to sing-box-extended v1.14.9-extended-2.7.5 (2026-12-14)

Owner decision 2026-12-14: port now (after Android 0.6.101 shipped the speed check, patch 0041, on v1.14.6 with `hold_stable_core.py --patch-change`). Same method as the 1.14.6 port: the 41 patches as commits on `ec8956ae`, cherry-picked onto `4a77e8f9` (`-X patience`, go.mod/go.sum conflicts take upstream), then `0037-go-mod-for-1-14-9` rebuilt once (the series' requirements re-applied with `go mod edit`, `go mod tidy` with `third_party/xray-core` prepared, not part of the patch).

- Conflicts: only `0020-ipv6-first-family-memory` (`protocol/direct/outbound.go`): upstream dropped `networkType`/`fallbackNetworkType` from `DialParallelNetwork`; `dialParallelRemembered` follows the new signature, behaviour unchanged. The Windows `address-family-memory.patch` had the same conflict and the same fix; `kvn-desync.patch` re-based by the 3-way merge.
- Tests: upstream `trafficcontrol.NewManager()` lost its argument; the tests added by 0006/0011/0013 call `NewManager()` now. Go `-race` on the 13 packages with our tests passes; the Windows patch tests pass as `.exe` on win10.
- sing: upstream moved to `shtorm-7/sing v0.9.7-extended-1.2.3`; `sing-udp.json` (byte-identical on both platforms) gained its entry, `sing-udp-v9.patch` applies unchanged.
- libbox API: `PlatformInterface.underAppStore()` (Apple App Store builds; always false on Android, like upstream Linux/Windows).
- The paired preparation (dry run on copies first) moved only sing-box (and the RU rules data on Windows); Xray, Hysteria and Amnezia stayed.
- Disk: the port and two libbox builds need ~8 GB on CT 201; the shared Go build cache had grown to 19 GB and was cleared with the owner's word (`go clean -cache`).

## The port to sing-box-extended v1.14.10-extended-2.7.6 (2026-12-23)

Same method as the two ports before: the 48 patches as commits on `4a77e8f9`, cherry-picked onto `e9c1af75` (`-X patience`), then go.mod and go.sum rebuilt once as `0037-go-mod-for-1-14-10`.

- Conflicts: none in code, only `0037` itself. On Windows two of the 18 patches changed their blob ids and nothing else.
- `http2legacy`: upstream adds this build tag for Go 1.27 and later. Without it `golang.org/x/net/http2` is replaced by the implementation of the standard library, and connection reuse and resets behave differently. libbox gets the tag from the upstream builder, the host verifier from `scripts/build-core.sh`, Windows from `release/DEFAULT_BUILD_TAGS`.
- Upstream removed the `ccm` and `ocm` services, so `with_ccm` and `with_ocm` left the Windows list of unused tags (`own_build_tags` stops on a tag that upstream no longer has).
- `route-options` and `reject` rule actions now refuse unknown fields.
- sing: `shtorm-7/sing v0.9.7-extended-1.2.4`, new entry in `sing-udp.json` (byte-identical on both platforms), `sing-udp-v9.patch` applies unchanged.
- Hysteria 2.14.1: a reached stream limit no longer closes the whole connection. `scripts/update_hysteria_core.py` cannot move it by itself since go.mod lives in `0037`: it runs `go get` on top of `0003`, where the module is not required yet. By hand: prepare `third_party/xray-core`, `go mod edit -require` for core and extras, `go mod tidy`, amend `0037`, regenerate the series, move `HYSTERIA_CORE_TAG` and `HYSTERIA_CORE_COMMIT` and the three documents with the version.
- amneziawg-go v3.1.20261221: `relay_key` and `relay_path` of a peer, off unless configured.
- Flat Xray settings (`0049-xraycore-flat-settings`, Windows `Kvn.Domain.XraySettings`): the address, the port and the credential side by side in `settings`. v26.12.22 removed the nested `vnext` / `servers` lists, v26.11.9 reads both, so the form changed before the version. Checked on 2026-12-23 with both versions on the 56 helper configs of the Windows plan corpus: the flat ones are accepted by both alike, the nested ones by v26.11.9 only.
- Xray moved in a step of its own, see the next section.

## The port to Xray v26.12.22 (2026-12-23)

One new patch, `0050-xray-core-v26-12-22`, on top of the 49 of the port above. v26.12.22 is not a drop-in:

- The packages register themselves no more: `core` holds the table of transports and builds every app and proxy directly, so the list of blank imports in `protocol/xraycore/outbound.go` is gone (`transport/internet/tcp` became `raw`, `udp` was removed). The protected dialer (`internet.UseAlternativeSystemDialer`) is unchanged. The Linux host binary grows by 1 MB.
- `mux` of an outbound is ignored with a warning, `settings.multiplex` of VLESS and VMess replaces it. The app keeps its own `mux` block and both adapters translate it (Android `multiplexSettings`, Windows `XraySettings.MuxToMultiplex`): a negative number means "not multiplexed" and becomes an absent field, and the floor of 128 streams, which v26.11.9 applied itself, is applied by the adapter. Two things have no counterpart: Trojan has no multiplex (the masking note says so), and TCP inside mux with UDP outside of it (`xudpConcurrency` -1) puts UDP into the same connection.
- The nested `vnext` / `servers` lists are gone (done ahead by `0049`).
- The transport names inside the built config are `raw` and `xhttp` instead of `tcp` and `splithttp`; the JSON takes the old names.
- The local change of Xray's MASQUE transport (`xray-quic-go-http-stream.patch`, owner exception of 2026-11-15) is removed: v26.12.22 builds against the quic-go that Hysteria 2.14 requires, so the Xray source is copied without edits again.
- Proof: 120 real servers of the test subscription (60 gRPC, 60 WebSocket, all TLS) through both versions, 120 of 120 answered with each, median first answer 1.186 s against 1.192 s, 22.5 against 23.0 Mbit/s. The subscription has no REALITY, XHTTP or Vision, so the rest was checked core against core on loopback (`tools/xray_matrix.py` of the Windows repository): 27 kinds of connection, new client with the old server, new with new, old with old, 81 of 81 good. Run it for every new version of Xray.
- Upstream issue 7739 (the implicit `localhost` DNS client times out at once) needs a `dns` block without `servers` AND a name that is not in its `hosts`. Android gives Xray no `dns` block. The only one on Windows is the server check (`LatencyProbe`), whose `hosts` always hold the one name that is looked up.
