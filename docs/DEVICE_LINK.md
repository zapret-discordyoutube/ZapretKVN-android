# Device link: the PC and the phone control each other

Owner decision, 2026-12-22 («расширим опции управления пк с телефона и телефона с пк … в локальной сети они должны полноценно видеть друг друга … не просто могут подключиться, но и изменить сервер … полноценный интерфейс управления … в том числе и через точку доступа»). The answers of the same day:

- The phone can be controlled while its VPN is on or the app is open. «Всегда доступен» is a switch of its own (a permanent notification), off by default.
- One pairing gives control in both directions. Each device has «Разрешить управлять этим устройством» and «Забыть».
- First release: VPN on and off, server and subscription, ping, speed and state; on the PC also the VPN share and the Wi-Fi hotspot. No settings, routes or masking.

Both apps hold to `shared/device-link-cases.json`. Windows: `src/Kvn.Link`. Android: the module `device-link`.

## Architecture check

The link carries commands of the two apps to each other. It is no VPN protocol: no core takes part, sing-box and the native cores are not touched, the traffic of the person never goes through it.

## Who is who

A device has one EC P-256 key with a self-signed certificate, made once and kept in the protected storage of the app. Its **id** is the lower-case hex SHA-256 of the public key (SubjectPublicKeyInfo DER: `PublicKey.ExportSubjectPublicKeyInfo()` in .NET, `certificate.publicKey.encoded` in Java, the same bytes). A new key means a new device: it has to be paired again.

## Channel

TCP, TLS 1.2 or newer, certificates of both sides required. Nobody checks a chain: the id of the certificate IS the peer. Port 47814 (another free port when it is taken; the discovery answer names it).

A frame is 4 bytes of length (big-endian) and a UTF-8 JSON object, at most 1 MiB. Kinds (`t`):

| `t` | Fields | Meaning |
| --- | --- | --- |
| `hello` | `v`, `name`, `kind` (windows, android), `app` | first frame of both sides |
| `pair.*` | see below | the only frames a stranger may send after `hello` |
| `req` | `id`, `m`, `p` | a command; both sides may ask over one connection |
| `res` | `id`, `ok`, `r` or `err` | its answer |
| `ev` | `m`, `p` | news (the state changed) |
| `ping` | | the PC sends it when nothing else was said; a side that hears nothing for three intervals closes |

**The phone calls, the PC listens.** A phone sleeps, filters broadcasts and changes networks; the PC is always there, and on its own hotspot it is the gateway. Over the one connection either side commands the other. The phone calls when its VPN comes up, when the app is opened, when the network changes, and when it hears that the PC has started. A PC whose access point goes on or off rebuilds its network and says «I am here» again: the phone then asks over the old connection, and when no answer comes in 5 s it closes that one and calls anew (a real PC and phone, 2026-12-24: until then the phone kept the dead connection for up to 6 minutes). No polling: a failed call waits for the next of these events.

## Finding each other

UDP port 47815, one JSON object of at most 512 bytes: `{"z":"kvn-link","v":1,"op":"who","id":…}`, answer `{"op":"here","id":…,"name":…,"kind":…,"port":…}`. Only addresses of the local network ask and are answered, at most 20 answers a second. The id is not proven here (the TLS key proves it), so the answer carries only what the person sees in the list anyway. **The name is given only to a paired device or while the page «Устройства» is open**; otherwise a device in a cafe would tell its name to everybody. The kind of the Windows network (private, public) does not decide: Windows calls its own hotspot a public one.

Two packets need no answer. `{"op":"up","id":…,"port":…}`: a PC has started or has come to a network; a phone paired with it calls. `{"op":"pair","id":…,"name":…,"port":…}`: the person has picked this phone in the list of the PC; the phone calls and begins the pairing, only while its page «Устройства» is open. A phone answers `who` with the port of its own UDP socket: that is where the PC sends `pair`, for a phone has no TCP port.

The PC opens its ports only after the page «Устройства» has been opened once or while a paired device exists, with a firewall rule of its own («ZapretKVN Next devices»: these two ports, the local subnet).

## Pairing

**By code** (the device is picked from the list):

1. The caller sends `pair.start {commit}`, the hash of its random number.
2. The other side answers `pair.nonce {nonce}`, its own random number.
3. The caller sends `pair.reveal {nonce}`. The other side checks it against the hash.
4. Both show six digits made of both ids and both numbers. The person compares and presses «Совпадают» on BOTH devices (`pair.yes`), or `pair.no`.

The order at the end matters (found on an emulator, 2026-12-22): the peer is kept first, the last `pair.yes` is sent, and only then the device counts as on line. A question that overtakes its own `pair.yes` is answered `unpaired`; a peer that is not kept yet refuses the first question of the other side.

The hash comes first so that a device in the middle cannot try keys until the digits match (a million tries would be nothing). It has one guess in a million, and the person sees another code.

**By QR** (shown on the PC): the picture holds the id, at most three addresses, the port and a one-time secret of 5 minutes (at most 213 bytes, so no name: a long Russian name makes the code too dense for a camera). The phone checks the id of the certificate against the picture and proves the secret (`pair.qr {proof}`, HMAC of both ids); nobody has to compare anything.

At most one pairing at a time, 2 minutes each, and after 5 failures in 10 minutes strangers are not answered until the time is over.

After a pairing the phone offers «Выходить через компьютер» (owner 2026-12-24: one pairing gives both, the internet is not switched on by itself). It is a switch and shows its state (the owner took the button of 0.7.12 for a dead one, 2026-12-24): on asks `share.login` and keeps the PC as an ordinary server, off goes back to the server chosen before, connected if it was connected.

The login renews itself (0.7.17). A phone that is forgotten on the PC and added again gets a new login; the server «Компьютер …» in its list kept the old one, the core of the PC refused every connection, the app advised a new subscription or went to the ordinary one and knocked with the dead login once a minute (the owner's phone, 2026-12-25: 252 refusals a minute). The link does not go through that VPN. So each time a paired PC comes on line, and at each start through it, the phone asks `share.login` and puts a changed login, port or address into that server, whether it runs or not. If the VPN runs or starts on it, it starts again; a start that has already failed is repeated only within two minutes. The phone asks only while the PC shares: a share switched off on the PC stays off. One PC is one server in the list: taking the way through the PC removes an entry of the same name left by the QR code of the older versions.

Any scanner of the phone app takes any code: `kvnlink://pair` begins a pairing, `WIFI:` offers to join the network, `socks5://` and every other link goes to the import.

## Commands

| `m` | `p` | Answer |
| --- | --- | --- |
| `state.get` | | the state (below) |
| `state.watch` | `on` | the state; while it is on, `live` news come |
| `servers.list` | | `subs` [`id`, `name`], `servers` [`id`, `name`, `country`, `proto`, `sub`, `ping`] |
| `vpn.on` | `server` (optional) | the state |
| `vpn.off` | | the state |
| `server.select` | `server` | the state |
| `ping.start` | | `count`: how many servers are checked |
| `share.set` | `on` | the state; PC only |
| `share.login` | | `user`, `password`, `port`, `name`, `ready`: a login of the VPN share for this phone, the same its QR code gives; the PC switches the share on, and restarts its VPN once when the running core has no entrance for phones yet (Windows 1.0.17; until then the phone gave up after 25 s), so the phone asks again when an answer does not come; PC only |
| `hotspot.get`, `hotspot.set` | `on` | `possible`, `on`, `vpn`, `name`, `password`; PC only |

The state: `vpn` (on, connecting, stopping, off), `control`, `share`, `servers` (their number), `since`, `server` {`id`, `name`, `country`, `proto`}, on the PC also `hotspot` {`possible`, `on`, `vpn`} without the name and the password. The id of a server is a word of the device that owns it: the phone uses «profile|tag», the PC its stored id; the other side only hands it back.

An answer is waited for 20 s, the one to `hotspot.set` 60 s: Windows needs 15-20 s to raise its hotspot (measured on the owner's PC on 2026-12-22).

News: `state`, `servers` (the list or a ping has changed: ask again), `live` {`down`, `up` in Mbit/s}, sent only while somebody watches.

Refusals: `unpaired`, `denied` («Разрешить управлять этим устройством» is off), `unknown` (an older version), `failed`, `no-server`, `consent` (Android has not been allowed to start the VPN, only the person can do it on the phone), `vpn-off`, `limit`, `hotspot`.

## The phone and its own VPN

The link stands outside the VPN of the phone (`VpnService.protect`). A socket made BEFORE the VPN is a trap: Android sends it into the tunnel as soon as the tunnel is up and the core resets it, so a phone whose VPN the PC had just turned on was lost to the PC (measured 2026-12-22). `SocketGuard.onAttach` takes the open sockets of the link out when the VPN service comes, before the tunnel; the connection lives through the start and the stop.

«Всегда доступен» is a foreground service of the type `systemExempted` (Android lets an app with the VPN consent use it), it only keeps the process. The consent is asked of AppOps: `VpnService.prepare` would end the VPN of another app.

## Proof

- `scripts/test-device-link-interop.sh` (Android tree): the Kotlin side against the real C# hub.
- `DeviceLinkInstrumentedTest` on a device or an emulator, with `DeviceLinkHostTests` as the PC: `pairsWithTheRealPcAndCommandsBothWays`, and `thePcRunsTheVpnOfThisPhone` on real servers (VPN on by the PC, a new pairing with the VPN on, the speed, another server, off).
- `DeviceLinkAppTests`: two whole programs on win10.

## Rights

A stranger may only pair. A paired device may read the state; a command that changes something needs «Разрешить управлять этим устройством» on the target. «Забыть» deletes the peer and closes its connection at once. A command never carries a key, a link or a server address, and the state never shows one. The hotspot password goes only to a paired device, only in the answer to its own question, and never to the journal.

## Hotspot (another room, no common router)

The PC raises its own Wi-Fi network and shows the ordinary Wi-Fi QR code (`WIFI:T:WPA;S:…;P:…;;`), which the camera of every phone reads. A paired phone gets a button that adds the network through the system dialog. In TUN mode everything on that network goes out through the VPN of the PC, no app on the phone needed: proven on 2026-12-24 on a real PC and a real phone, from Windows 1.0.14 on. Before 1.0.14 the PC used the Mobile Hotspot of Windows, and with it the VPN of the PC went silent; the measurements are in `docs/design/device-link.md` of the Windows repository. A phone with Zapret KVN also finds the PC there (it is the gateway) and can control it. In the proxy mode of the PC the hotspot alone carries no VPN; there «Выходить в интернет через этот компьютер» on the phone asks `share.login` and connects to the PC as an ordinary SOCKS5 server of its list, over the hotspot or the home network.

The way out follows the VPN of the PC: the TUN while it runs, the network card in the proxy mode or with the VPN off.
