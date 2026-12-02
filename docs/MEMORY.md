# Memory of the app and the core (2026-12-02)

A tester reported that the Android app "bloated up to 500 MB in RAM" with the 24/7 mode on and a 1726-server VLESS subscription, a
39-server Hysteria2 one and a NaiveProxy one. This note is the measurement behind it (engineering rule 5: observe first; refuted
explanations are written down).

## Method

Emulator (API 36, x86_64, KVM, 3 GB), debug build 0.6.83, the vpnbot test person's real servers repeated under new names up to the
tester's size (1726 VLESS + 39 Hysteria2 + the 2 real Naive servers), service slots on, VPN up, traffic every 24 s.
`dumpsys meminfo` every 24 s, `/proc/<pid>/smaps`, and a Go heap profile of libbox (`experimental.debug.listen`, measurement only).

## Result: a fixed cost, not a leak

- TOTAL PSS 383 MB and RSS 477 MB from the first sample; over a 90-minute run PSS stayed between 383 and 390 MB. The same app with 11
  servers: 244 MB PSS. So about 140 MB is the cost of the 1750 servers and about 245 MB the floor of app plus core.
- Refuted: the Kotlin side (Java heap 25 MB, native malloc 13 MB), the server list, the runtime log (on disk), the speed history and the
  DNS name book (bounded) as the cause. A coarse GC knob (`debug.gc_percent=50`) only saves 10 MB.
- Go heap of libbox: 143 MB resident for a 51-64 MB live heap. Causes: (1) on GOOS=android Go frees pages with MADV_FREE, they stay in
  RSS (64 MB `LazyFree` in smaps) while Linux defaults to MADV_DONTNEED; (2) `xraycore.newXrayOutbound` builds a full Xray
  `core.Instance` for every VLESS, VMess and Trojan outbound at core start (59 % of the live heap), although a session dials a handful.
  `GODEBUG=madvdontneed=1` in the process environment does not reach the loaded Go runtime, the link-time default does.
- Floor, not reducible here: about 80 MB of anonymous dirty relocation data of the Go c-shared library and 86 MB of libbox.so code.

## Prepared fix (not released: it changes core inputs)

Two core patches on top of the frozen core v1.14.3-extended-2.7.3: a lazy Xray instance (built on the first dial, under a mutex, once;
a profile Xray rejects still fails at core start; 0.1-0.3 ms at the first dial) and `madvdontneed=1` in the libbox linker default
`runtime.godebugDefault`. Same-emulator pairs (1765 servers): PSS 443 MB to about 305 MB, RSS 553 to 414 MB; 37 minutes flat
(309-318 MB). A slot pinned to another VLESS server was carried by its lazily built instance. The patches need a real core freeze, which
waits for the core port (owner decision 2026-12-02: release on the frozen core, port later). Files: `/root/.agent-todo/zapret-kvn/ram-patches/`.
