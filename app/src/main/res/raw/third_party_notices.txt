# Third-party notices

## sing-box-extended

- Source: <https://github.com/shtorm-7/sing-box-extended>
- Pinned commit: `e8f6936480b7fa9738911e3e7fc2ec0d8a634a88`
- Android patchset manifest: `core-patches/series.sha256`
- The exact patchset SHA-256 is recorded in `core.properties` and the diagnostic build identity.
- License: GNU General Public License version 3 or later.
- Copyright: 2022 nekohasekai and contributors.

Pinned source additionally states that no derivative work may use the name of, or imply association with, the original application without prior consent. Zapret KVN uses its own name and identity.

Release artifacts must include corresponding source/build instructions required by the license.
The exact pinned license text, including the additional naming condition, is
also retained as an application raw resource and as a CI core artifact.
The patch is applied only after verifying the pinned checkout and patch hash,
is recorded separately from the upstream revision, and is reversed after compilation.

## Xray core

- Source: <https://github.com/XTLS/Xray-core>
- Module: `github.com/xtls/xray-core@v1.260327.1-0.20261222153708-cb0b20ee851d` (v26.12.22).
- Pinned commit: `cb0b20ee851d7fd68a903756b0c6ae3cd6486349`.
- License: Mozilla Public License 2.0, retained in `res/raw/xray_core_license.txt`.

The official VLESS implementation is linked into `libbox.so`. The local patchset
adds the protected socket adapter and logger interface integration; original
Xray protocol sources are not rewritten. sing-box remains the only routing,
DNS and TUN owner. The corresponding integration source and build instructions
are included in `core-patches/0004-protocol-runtime-modules.patch`.

## Hysteria core and extras

- Source: <https://github.com/HyNetworks/hysteria>
- Pinned tag: `app/v2.14.1`
- Pinned commit: `9e099131c474a699d2c310bab676d0d717c497f0`
- Modules: `github.com/apernet/hysteria/core/v2@v2.14.1` and
  `github.com/apernet/hysteria/extras/v2@v2.14.1`.
- License: MIT.
- Copyright: 2023 Toby.

The official client is linked into the common `libbox.so` and uses the sing-box
Android packet dialer. It does not create a sidecar process, local SOCKS proxy,
or second TUN.

```text
Copyright 2023 Toby

Permission is hereby granted, free of charge, to any person obtaining a copy of
this software and associated documentation files (the "Software"), to deal in
the Software without restriction, including without limitation the rights to
use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
of the Software, and to permit persons to whom the Software is furnished to do
so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```


## Tailscale

- Source: <https://github.com/tailscale/tailscale>, used through the fork <https://github.com/shtorm-7/tailscale> of
  <https://github.com/SagerNet/tailscale>.
- Module version: `v1.102.1-sing-box-1.14-mod.5-extended-1.0.5`.
- License: BSD 3-Clause, reproduced below.

The Tailscale node code is linked into the common `libbox.so` and works as an endpoint of sing-box without a TUN of its own.
Tailscale is a trademark of Tailscale Inc.; the name only says what the app connects to and implies no endorsement.

```text
BSD 3-Clause License

Copyright (c) 2020 Tailscale Inc & contributors.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its
   contributors may be used to endorse or promote products derived from
   this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

## Android WireGuard data-plane

- Vanilla engine: <https://github.com/MetaCubeX/wireguard-go>, commit represented by module version `v0.0.0-20250820062549-a6cecdd7f57f`.
- AmneziaWG engine: <https://github.com/amnezia-vpn/amneziawg-go>, version `v3.1.20260814`.
- License: MIT for both modules; their complete license text is reproduced below.

```text
Permission is hereby granted, free of charge, to any person obtaining a copy of
this software and associated documentation files (the "Software"), to deal in
the Software without restriction, including without limitation the rights to
use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
of the Software, and to permit persons to whom the Software is furnished to do
so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## SagerNet sing-geoip rule-set

- Source: <https://github.com/SagerNet/sing-geoip>
- Binary snapshot: `c948ee42f8a031c96bda72b172dc97a9906083d5`
- License of the generator: GNU General Public License version 3 or later.

The APK contains only the pinned RU IP binary rule-set. Its SHA-256 and source
URL are recorded in `app/src/main/assets/rule-sets/manifest.json`; the upstream
license is retained as `app/src/main/res/raw/sing_geoip_license.txt`.

## DB-IP IP to Country Lite

- Source: <https://db-ip.com/db/download/ip-to-country-lite>
- Snapshot: `dbip-country-lite-2026-10.csv.gz`, downloaded from
  <https://download.db-ip.com/free/dbip-country-lite-2026-10.csv.gz>.
- License: Creative Commons Attribution 4.0 International (CC BY 4.0),
  <https://creativecommons.org/licenses/by/4.0/>.
- Attribution: **IP Geolocation by DB-IP** (<https://db-ip.com>).

The application packages a compact, derived copy of this table
(`app/src/main/assets/geoip/country.bin`, built by
`scripts/build-geoip-country.py`; source month, SHA-256 and sizes in
`app/src/main/assets/geoip/manifest.json`). It is used offline, only to show a
country flag next to a server from the server's own IP address. The table is
refreshed only together with the application; nothing is downloaded at runtime.
The derived copy merges neighbouring ranges of one country and keeps IPv6
ranges at /48 precision.

The generated `libbox.aar` also contains the Go modules resolved by the pinned
`go.mod` and `go.sum`. Their exact source versions are therefore reproducible
from the commit above. Their original copyright and license files remain in the
downloaded module sources under `core-build/gopath/pkg/mod`; release source
bundles must preserve them.

## AndroidX and Jetpack Compose

The app uses AndroidX Core, Activity, Compose UI, Foundation, Material icons and
Material 3. These components are distributed under the Apache License 2.0.
License resources supplied by these runtime libraries are not stripped from the
APK.

- Source: <https://android.googlesource.com/platform/frameworks/support/>
- License: <https://www.apache.org/licenses/LICENSE-2.0>

## Kotlin and Compose compiler

- Source: <https://github.com/JetBrains/kotlin>
- License: Apache License 2.0.

## Noto Color Emoji (flags subset)

Flags in server names are drawn with a flags-only subset of Noto Color Emoji
(`core/designsystem/src/main/res/font/noto_flags.ttf`), so they look the same on firmware
whose system emoji font has no flag glyphs.

- Source: <https://github.com/googlefonts/noto-emoji>
- Upstream version: 2.051 (noto-emoji 20250818)
- Copyright: 2013 Google LLC.
- License: SIL Open Font License 1.1, retained in `res/raw/noto_emoji_license.txt`.

## ZXing Android Embedded and ZXing Core

- Sources: <https://github.com/journeyapps/zxing-android-embedded> and
  <https://github.com/zxing/zxing>
- Versions: `zxing-android-embedded` 4.3.0 and `zxing-core` 3.4.1.
- License: Apache License 2.0.

They are used only by the explicit QR import action. The Apache 2.0 license
text is retained in the APK under `META-INF` together with the notices here.

## Protocol logos on the «Добавить сервер» sheet

The cards of the add-server sheet show the logo of the protocol's project. The files are the ones the owner's own site
(<https://lk.zapret.moe/static/logos/>) serves for the same protocols, converted to Android vector drawables
(`core/designsystem/src/main/res/drawable/ic_proto_*.xml`, the Amnezia mark as PNG) without redrawing; the Hysteria
emblem is tinted with the project's own yellow.

- Hysteria emblem: <https://github.com/apernet/hysteria>, MIT License.
- Xray mark, used for VLESS, VMess and Trojan (they run on the Xray core): <https://github.com/XTLS/Xray-docs-next>,
  CC BY-SA 4.0, unmodified; attribution is this notice.
- AmneziaWG mark: <https://github.com/amnezia-vpn/amnezia-client>, GPL-3.0.
- WireGuard mark: "WireGuard" and the WireGuard logo are registered trademarks of Jason A. Donenfeld. Shown only to name
  the protocol, implying no endorsement; no license for the artwork was found. Removable at any time.
- NaiveProxy, Shadowsocks, TUIC and the subscription card use simple stroke glyphs drawn for this app in the style of the
  owner's site (`ic_glyph_*.xml`), licensed with the app (GPL-3.0-or-later). No official logo is claimed.

## Gradle Wrapper

- Source: <https://github.com/gradle/gradle>
- License: Apache License 2.0.
- The checked-in wrapper JAR downloads only the distribution and checksum pinned
  in `gradle/wrapper/gradle-wrapper.properties`.

## JUnit 4

JUnit is used only for local/CI tests and is not shipped in the APK.

- Source: <https://github.com/junit-team/junit4>
- License: Eclipse Public License 1.0.
