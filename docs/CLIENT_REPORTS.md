# Connection reports for status.zapret.moe

Owner decisions of 15–19.11.2026 (programme «honest coverage», stage S4). The service's status page
checks its servers from Russian datacenters and home scanners; none of them sees the filter of a
particular home provider. Real connection attempts of Zapret KVN from Russian home networks are that
third source: the page shows a server as reachable or not from homes only when at least 3 installs
on at least 2 networks (ASNs) reported the same within 24 hours.

## What is sent

One report per check of one server of the service's own subscriptions (the reply carries
`zapret-vpn-service`), to `POST https://reports.zapret.moe/v1/reports`, contract
`client_reports/contract.py` of vpnbot, schema 3 since 2026-11-19:

- `server_id` and `product` — the catalogue id from the `zapret-server-ids` header of the subscription
  reply: unpadded base64url of zlib-compressed (RFC 1950) JSON `{"<link fragment>": {"server_id",
  "product"}}`, at most 14 336 chars (vpnbot omits the header rather than truncate it; the app inflates
  at most 512 KB). VLESS product subscriptions name VLESS/Trojan/Shadowsocks lines as product `vless`;
  Hysteria 2 subscriptions `hysteria2`. Relay rows «… через Россию» are not in the header (a report
  would not be about the foreign server). A repeated name (tag «name · 2») uses the entry of its name.
  A server without an entry is reported as `foreign` (see below), and the id is never guessed from the name.
- `outcome` `connected` / `failed` / `cancelled`, elapsed ms, attempt time.
- Schema 3 (vpnbot «schema 3 live» 2026-11-19 21:37 UTC; owner: analytics live in vpnbot, the apps are open
  source): facts, never a verdict. `carrier` (`tcp`/`udp`, `ReportChecks.carrierOf`: UDP for Hysteria 2, TUIC,
  WireGuard/AWG, mKCP and QUIC transports, XHTTP whose ALPN is only `h3`); `core_code` (the core's own code in the
  shape `^(TARGET|LOCAL)_[A-Z0-9_]{1,48}$`, or `NETWORK_LOST`); `checks` {probe: {`r`, `ms`[, `b`][, `same`]}}:
  every probe that ran, by its wire name, with `answered` / `timeout` / `reset` (RST or EOF after the connection
  was up) / `refused` (RST to SYN) / `unknown` / `nxdomain` (DNS), its time and, for a flow probe, bytes. vpnbot
  judges and answers each batch with `verdicts[i]` {`detail`, `level`, `confidence`, `text`} in batch order
  (`ClientReportJson.parseReply`). A queue line written by an older version still goes out as schema 2.
- app name, version and platform; a random 32-hex `install_id` made on the device; together with
  `key_fp` the service can match an install to a subscription; `sent_via` `direct` or `tunnel`; the `network_token` described below.

No account name, no key itself (only its short fingerprint), no domain or Wi-Fi name.

Schema 2 (owner decisions 2026-11-19, live at the receiver since 16:07 UTC) adds, all optional and
written only when known (a bad value drops out instead of losing the report, `AttemptDetails.cleaned`):

- `server_ip` (the address the start connected to, or the one the path check probed) and `port`;
  `transport` (`tcp`, `ws`, `grpc`, `xhttp`, `quic`, `udp`, …) and `security` (`reality`, `tls`, `none`);
- `network_type` (`wifi`, `cellular`, `ethernet`, `other`) of the non-VPN network;
- `settings`: `mode` (always `tun`), `dns` (`automatic`, `android`, `secure`, `fromjson`), `masking` (`on`/`off` by the master switch), `quic_blocked`, `ipv6` (`proxyIpv4Only` off);
- `versions`: `os` (Android release), `xray`, `hysteria`, `singbox`, `amnezia` from `core.properties`, shortened by `ReportVersions.short` to the contract's 32 characters.

The receiver stores the sender's IP and its /24 (IPv4) or /48 (IPv6) for `sent_via: direct` reports
only; tunnel reports store neither. Reports of the newest released version are kept 90 days, reports of older versions 7 days from receipt (owner decision 2026-12-23), uploaded diagnostics 14 days.

Foreign servers (not from the service's subscriptions) get the path check on screen, and their failure is
reported by itself (owner 2026-11-19: «send everything we possibly can automatically, even without the
button», own servers in full, address included): `foreign` {`host`, `protocol`, `name`} replaces
`server_id`/`product` (exactly one of the two, or the receiver refuses), with the server's `server_ip` and
`port`. The name loses Unicode control/format characters and is cut to 64 code points (flags survive);
the host is lower-cased, an IPv6 zone is never sent. The receiver keeps them in its own table, never in
our servers' verdict or ranking.

`report_id` (vpnbot «report_id live», 2026-11-19): 32 lowercase hex characters from the system's secure random
source, made once when the attempt is recorded and kept in the device queue (key `r`), so every re-send of the
same attempt carries the same id and vpnbot stores the first copy only. Queue lines written before carry none and
go out without it. The 202 reply also says how many were `repeated`; a 400 for a re-send older than 7 days drops it.

`via` (vpnbot, 2026-11-19): a «… через Россию» line's header entry is `{"relay_of": "<target id>", "product",
"via": "<10 hex>"}` with no `server_id`, so a parser that does not know relay lines (0.6.39 / 0.8.94 and older)
skips it instead of counting the attempt against the target. A server's own line stays `{"server_id", "product"}`;
any other shape (`server_id` together with `via` or `relay_of`, a relay without a readable key) is skipped. The
report of a relay attempt carries `server_id` = the `relay_of` value and top-level `via` (queue key `w`), never with
`foreign`; vpnbot keeps such attempts out of the target's own verdict and shows them as a separate path. For about
an hour on 2026-11-19 vpnbot sent the interim shape `{"server_id", "product", "via"}`, which the older apps stored
as the target itself, so the stored map got a format marker (the file is now `subscriptions/server-ids-2.json`, the old one is deleted): a map without it is dropped once and the
backfill below learns it again from the header. The network value of `/v1/network` became v2 the same evening (it signs the
address the ingest saw); v1 values are no longer placed in any network, so the cache file is `network-token-2` and
an updated app asks a fresh one.

Catalogue ids (`zapret-server-ids`) come only with a reply of the service subscription. A subscription fetched
before the header existed (2026-11-19 13:07 UTC) keeps no ids, and then no report can name its servers: the
owner's own PC, with subscription auto-update off, sent none. So once per run the app checks each service
subscription without ids once, only for the header; the server list is not changed (Windows: a check-only
fetch, `_learn_missing_server_ids`; Android: `ServerIdBackfill` at the first connection of the process, no timer; the body is dropped). Log line:
`[client-report] … has no server ids: one check for the header` / `client-report: подписка сервиса без id серверов`.

A running connection keeps the tags it began with, while a refresh replaces the map by the new names. `ServerIdStore.sessionStarts` keeps the
map of the start of the connection, reports of the connection go through `lookupRunning`, and weight and notes are found by `tagNow`. Without it
a line that the service renamed (2026-12-27) went out as a foreign server until the next connection.

## Where the decision lives

- Module `client-reports` (pure Kotlin, JVM tests): the contract and its JSON, the header parser,
  `ReportChecks` (probe names and limits, carrier, core code shape), `AttemptOutcome` (the attempt as a fact),
  the reply's verdicts, the disk queue (`ReportQueue`, at most 500 records, a week at most; one line per
  `report_id`) and `NetworkTokenCache`. No rule and no verdict text: vpnbot judges.
- `app/.../clientreports/ClientReporter.kt`: network and Android glue only.
- The hook is `SessionHealthVerifier.verify`, the single DNS/HTTPS check of the selected server for
  start, fallback and switch; the bootstrap TCP preflight (part of every start, `ProxyBootstrapper.reach`)
  records the first address's result and time, sent as `tcp_preflight` when the path was not checked.

## How it is sent

No prompt and no setting (owner rule). No timers: a flush runs after each new report and on app
start, when a network with internet or the VPN comes up, and after any answer of the ingest. The way is chosen by «Two roads»
below: directly over the non-VPN network first, so the ingest sees the network itself, else through the tunnel. `GET /v1/network?install_id=…` is asked only
directly; its token (24 h, bound to the install) is kept with the Android network handle it was
obtained on and attached to reports of attempts made on that network, so a report sent later or
through the tunnel still counts for the right network. 202 removes the batch, 400/413 drop it,
429/5xx keep it until the next report.

## YouTube cache nodes: `video_nodes` (2026-12-25)

Asked by the vpnbot coordinator (owner «и всё исправим»): the hub compares its own measurements with what people see. `VideoNodeTracker`
(module `client-reports`, Windows `VideoNodes.cs`) sums the times of the TCP flows to `*.googlevideo.com` (core patch 0053,
`docs/RUNTIME_LOG.md`) per line and cache node and gives one record per line every 30 minutes, or at the end of a session of at least a
minute: `{"kind":"video_nodes","schema":1, … ,"window_s":1800,"nodes":[{"node":"sn-…","flows","requests","unanswered","bytes","active_ms",
"resets","wait_ms_p50"?,"wait_ms_max"?,"handshake_ms_p50"?}]}`, at most 16 nodes, only lines of our service, no site, address or video.
Speed = `bytes / active_ms`. `unanswered`: not a byte for 3 s after a request, a greeting without an answer counts as one. The kinds
`zero_down` and `video_nodes` share a queue (`LineFactRecord`) and never a batch: an unknown kind refuses the whole batch.

## A server of the person's own that works: `foreign_connected` (owner 2026-12-26)

Asked after a fix for AmneziaWG on a TV box: the person did not write back, and the intake could not answer either, because a server that
is not ours was reported only when it failed. Owner: «Да, делай, только без адреса и имени сервера». A kind of its own, since `foreign`
of an attempt needs a `host`: `{"kind":"foreign_connected","schema":1,"install_id","report_id","app","sent_via","observed_at","protocol"}`.
There is no field for an address, a name, a key or the network; the intake refuses any other field and keeps neither the sender's IP nor its network.

- **Proof.** «Connected» is not enough: the AmneziaWG core runs just as well when the server never answers, and with a list of networks in
  the config the check at the start goes past the VPN. The record is written when a flow of the main server brought something back
  (`CoreSession.observeServerCarries`, the snapshot of the flows that is taken anyway while the screen is on). A flow of a service on
  another server does not count. Windows does the same with its list of connections (`ServerProof`).
- **How often.** Once an hour per protocol, and at once after a failure of that protocol (`ForeignConnectedGate`). So installs are compared, never the number of records.
- AmneziaWG is `awg` and plain WireGuard is `wireguard` in every record since this version, as on Windows; older Android versions said `wireguard` for both.
- The intake takes it since 26.12.2026 17:31 MSK (f9cfe2dbd863); a record of both programs got 202 the same day (`KVN_LIVE_FOREIGN=1`).
- Live test: `ForeignConnectedLiveInstrumentedTest` (`-e kvnForeign 1`, the real server and the same one on a silent port).

## Marks of the servers and the person's complaint (owner 2026-12-25)

`GET /v1/lines` says what the service knows about its own lines: `down` «Не работает», `slow` «Замедлен», `loses` «Теряет пакеты», an
empty list «Хорошо». `LineMarksBook` keeps the last answer and its ETag (weak tags are sent back as they came). A line the answer does
not name has no mark, an unknown word is skipped, a 503 takes every mark off. Without an answer the last marks stay for a day, also after
a restart (`client-reports/service-marks.json`); older than 30 minutes they say from when they are («Отметки от 18:40» under the title of the tab, «проверено в 18:40» in the sheet of a server). When
no name of the ingest answers on any road, the public copy beside the feed of names is read (gist `lines.json`, then the entry page
`?format=lines`): `{"v":1,"at":"…Z","gz":"…"}`, inside the very body of `/v1/lines`; the ingest itself always wins over it. The phone puts no mark
from its own measurements: the word beside the ping («быстро») is ours, the triangle is the service's. Nothing about the person is sent.

A server that will be taken away (since 2026-12-26): `leaving` of the same answer names its lines, `leaves_at` is the second (UTC) until which the
line works, missing while nobody named the day, `leaving_words` is the word. The row says «Скоро уйдёт, 29.12» (the day in Moscow) beside the marks,
never instead of them, a compact row says it only when there is no trouble, and the sheet adds the advice to choose another one. A line that is
only in `leaving` has no state (`LineState.known` is false), so nobody calls it «Хорошо». A day that has passed is not named.

There is no timer: `ClientReporter.askLineMarks` is called by the events of the server list (opened, returned to, a check of the
servers, a line opened) and asks only when the copy is older than 10 to 15 minutes (a minute after no answer at all).

«⋮» of a line of the service opens `ServerLineSheet`: the state, when it was checked and «Сообщить о проблеме» (the reason is the second
tap). The record is `complaint` schema 1 (`Complaint.kt`): the line, the reason, whether the person was connected through it, the fingerprint of
its key (`key_fp`, the value of the reports), our last ping and speed if they are younger than an hour, and for «Другое» one typed line cleaned to 100 characters (a control or an invisible
character would make the intake refuse the batch). It is written to `client-reports/complaints.jsonl` first and leaves the file only when
the intake took or refused it; made without a network it goes as soon as a network or the VPN comes up (`onNetwork`), not with the next start. It never shares a batch with another
kind. With the person's own history of breaks (the button on «Обрывы связи», 0.8.3 / Windows 1.1.2) it is schema 2 (c_m0ioo1n8ee, live 2027-01-01 00:08 MSK): the same record and
`breaks` (at most 50, newest first: `at` ISO UTC, `s` 5 to 86400, `end` back, other_server, own_network, reconnected, off, unknown; another word refuses the record) and `short_30d`
(pauses of 2 to 5 s; absent = not known). An ordinary complaint stays schema 1 and carries no history. `ReportChecks.lineMarksLive` turns both on (intake live 2026-12-25 14:48, `/v1/lines` 14:54 MSK).
By hand against the live service: `KVN_LIVE_LINES=1` / `KVN_LIVE_COMPLAINT=<install id>` with `ServiceLinesLiveTest`. Windows: `Reports/LineMarks.cs`,
`Reports/Complaint.cs`, `app/core/ComplaintVM.cs`.

## Ingest names and small requests (owner 2026-11-19)

`reports.zapret.moe` alone is usually cut in Russia: the whole zone `zapret.moe` is filtered by name (SNI).
The ingest is therefore also served under random names of the zapret-links pool (service `reports`, a bridge
in CT 204 to the same ingest; the visitor goes on in `CF-Connecting-IP`, so the ingest still sees the
sender's network). `IngestHosts` (module `client-reports`) keeps a fixed seed (the two pool names of the
release day, which zapret-links never removes, and `reports.zapret.moe` last) and learns more from the shared
feed: `services.reports.hosts` of the zapret-links entry pages (script.google.com `?format=json` and the GitHub
gist, both hard to block). A name is accepted only under `domains` of the same document. The feed is asked on
a send, never by a timer: when the names are older than a day, or when none answered (at most once an hour);
`client-reports/ingest-hosts` keeps them.

### Two roads, overlapping (owner 2026-12-25: «надо чтобы всё через впн проверялось, если напрямую оно не работает», «нужно ускорять, быстрее»)

Released 0.7.20 tried the names one after another, 15 s each, then the tunnel: with the straight road silently closed (emulator, packets of
every ingest address dropped) the marks came after 126 s. Now the ways overlap (`IntakeWays`, `WayRace`; the same rules on Windows): a straight
request, the next name 0.7 s later, the VPN after 1.5 s, up to 4 names per road, 9 s in all; a refusal lets the next one begin at once.
What is raced is only `GET /v1/lines` with its ETag (usually a 304 under a kilobyte). A report, a complaint or a part of diagnostics is then
sent ONCE by the way that answered, so nothing arrives twice. A way proven in the last minute needs no race; the road that answered begins the next
race for 30 minutes on the same network. A name is remembered as silent per road for 30 minutes and goes last there. Every send of
`ClientReporter` goes through `overWays`; the feed and the public copy through `overRoads`.

Other requests of the app: a subscription goes through the VPN first, then directly (owner 2026-12-03); the updater races both roads (`UpdateRouter`).

Names are in a shuffled order that alternates domains. One request is one batch on its own
new connection (`Connection: close`, fixed-length body) of at most 8 KB (`IngestHosts.MAX_BODY_BYTES`): the
TSPU freezes a TCP connection to part of the foreign networks after ~25 packets both ways (~16 KB), counted
per connection, and a TLS handshake plus 8 KB and the answer stay near 15 packets. A long queue goes as
several small requests. The log line names the domain and the size:
`пакет 3, 1180 Б (direct, osjcpjzipyb.click) → HTTP 202`.

## Path check after a failure (owner 2026-11-19)

The owner asked three times that the check stay quiet on the wire: «always do it randomly so TSPU doesn't notice,
and not make unnecessary requests to the servers»; «make sure there are no unnecessary checks that could trigger
DPI»; «check as rarely as possible and only if it's really necessary». Offered a design with no probe outside the
tunnel at all, he chose to keep these rare minimal probes («if it happens very rarely then let's keep it … it
won't be possible to correlate any pattern from it»; no QUIC probe: «quic is often blocked in Russia»). So
(`app/.../clientreports/BlockProbe.kt`, sockets of the non-VPN network; the same ladder as Windows):

- No hand-made packet goes on the wire. TLS probes use Android's own TLS (`SSLSocketFactory.getDefault()`), the
  ClientHello of ordinary apps, never one that could become this app's fingerprint; a certificate (trusted or not)
  or an alert from the server is an answer. There is no QUIC probe.
- No probe when the core's code already proves the server answered (`TARGET_AUTH_REJECTED`, `_CONNECTION_REFUSED`,
  `_CONNECTION_CLOSED`, `_OBFS_REJECTED`, `_TLS_*`, `_PIN_MISMATCH`, `_DESTINATION_UNREACHABLE`), for `LOCAL_*`
  and `NETWORK_LOST`, and never for a server that works.
- Rarely: one check per server (its name and its IP) a day, one per install in ten minutes
  (`ClientReporter.PATH_CHECK_PER_SERVER_MILLIS`, `PATH_CHECK_PER_INSTALL_MILLIS`); vpnbot sums every install.
- Random gaps of 150–700 ms between probes (`BlockProbe.gap`, the one allowed `delay` of the file in
  `scripts/verify-project.sh`); neutral names drawn from a pool on each run.

The ladder, each step only while it can still change the answer:

1. `control_front`: TCP to our pool front. Silent → `control_neutral` (TCP and TLS to a neutral Russian name:
   ya.ru, vk.com, www.gosuslugi.ru, ozon.ru, www.wildberries.ru) and stop: the server is never touched.
2. The address the start itself used; without one `dns_doh` (our resolver, encrypted), and `dns_system` (the
   server's name in plaintext) only when DoH did not answer.
3. TCP lines: `tcp_target`; silent and the port is not 443 → `tcp_443`; answered and TLS → `tls_real`; no answer
   → `tls_neutral`. The real name is never sent to our front.
4. UDP lines: no probe of the server; the core's own handshake already was one.
   A WireGuard/AmneziaWG server that was asked twice or more and never answered the handshake has `notice_stage` = `handshake`
   (0.7.38, Windows 1.0.30); `request` means that it answered and no data came. The step and the detail stay as they were.

Inside the tunnel anything is invisible to DPI as a separate probe:

- `flow` after a success on a TCP line, at most once per server in 6 hours: up to 64 KB of the speed-test file
  (`fra.download.datapacket.com`, not Russian) through the VPN network; `b` is the bytes before a stall.
- Tunnel up, no data (the HTTPS check through the server failed, `trafficFailed`): `NoDataProbe` sends HEAD to a
  connectivity-check name (`generate_204`) by the literal address our DoH gave (`tunnel_a`, no DNS in the tunnel)
  and by name (`tunnel_b`, DNS through the tunnel) over the VPN network, and the same two over the non-VPN network
  (`direct_a`/`direct_b`). Only while the same session still serves the same server (`stillServing`, passed by
  `SessionHealthVerifier`): after a failover the tunnel would test another server. Since 0.7.41 the line is compared before
  and after every probe and a foreign answer is dropped: up to 0.7.40 it was asked once, before the first copy was sent,
  so most `tunnel_*` = `answered` after a failed start came through the NEXT line and say nothing about the failed one.
  No probe of the server's path then: the tunnel proved it.
  Results (vpnbot 2026-11-19): through the VPN the TUN served by sing-box completes the connect itself, so a RST or
  EOF there is `reset` (the core dropped the flow: its link to the server or the server's own outbound), never
  `refused`; over the non-VPN network `refused` is only a RST to the SYN. A failed name lookup is `timeout` after
  5 s without an answer (Android reports a resolver timeout as EAI_NODATA too), `unknown` when quicker.
- `health` (vpnbot 2026-11-20): the app's own health check through the TUN (`HealthCheckFact`, from
  `SessionHealthVerifier`) as a probe, sent on every such failure without a core code, with the first copy and
  outside the rarity limits (it moves no extra traffic). `r` is `timeout` when no answer came before the app gave up
  (the 20 s deadline, the startup budget, not one byte through the server), `reset` when the flow through the tunnel
  was dropped, `unknown` when the failure proves nothing about data (DNS inside the tunnel, an unexpected HTTP
  status); `ms` is how long the check ran. Switch: `ReportChecks.HEALTH_LIVE`, on since vpnbot «health live» 2026-11-20 09:26 UTC (rules version 2).

## Completion: the failure at once, the checks after (vpnbot «completion live» 2026-11-19 22:16 UTC)

A failure that will be checked goes at once as schema 3 with `complete: false` and what the core knows, so the
panel sees it without waiting and the attempt is placed in the network it was made from. After the check the same
report goes whole: the same `report_id`, `attempted_at` and server, `complete: true`, with the checks; vpnbot
replaces the waiting copy. An unsent first copy gives way to its completion in the queue. A failure with no check
goes once, without `complete`.


## The ingest's clock and refused batches (vpnbot 2026-11-20)

The ingest takes `attempted_at` from now − 7 days to now + 10 minutes of its own clock. A device clock running ahead
had whole batches refused as `client_report_invalid_attempted_at` (Windows 0.8.94–0.8.99), and the app's own freshness
check can never notice it because it uses the same clock. So the app learns the ingest's clock from the `Date` header
of every ingest reply (`ReportClock`) and, when the offset is over 60 s, sends `attempted_at` in the ingest's time; a
refusal right after the offset was learnt is sent once more. A report already accepted keeps the offset it was
accepted with, so its completion copy carries the very same `attempted_at`.

The ingest validates a batch as a whole and names no index, so a refused batch (400, 413) is split in halves until
the refused report stands alone (`BatchDelivery`, at most 16 extra requests); only that report is dropped, never its
neighbours.


## App errors not about a server (vpnbot «app_error live» 2026-11-20)

Errors that are not about any server go in the same batches as `"kind": "app_error"`, schema 1: a step (`start`,
`subscription`, `update`, `permission`, `crash`, `storage`), a code `prefix:value`, how often it happened since the last
send (`count`) and when the first was (`occurred_at`, in the ingest's time like `attempted_at`). A crash carries only its
frames (`Class.method:line` / `module.function:line`, innermost first, at most 16): never the message, a path, an
address or a URL; vpnbot groups crashes itself. A subscription failure says only whether the link is our service's
(`ours`) and which way it was fetched (`route`). The same error while unsent adds to its count; one code is sent at most
once a day per app version (`AppErrorStore`), so a broken install does not flood. Errors during an attempt on a chosen server
(LOCAL_*, NETWORK_LOST) stay in the server's report. Sources: the last uncaught crash (`AppCrashStore`) and a native crash or ANR (`ApplicationExitInfo`) of the previous run, read once at start; a start that failed before a server was chosen (`VpnRuntime`, not NET-*; since 2026-11-21 only when the profile does not say which server was tried: `FailoverPlanner.reportedServer` names the server the way sing-box routes default traffic — the plan's server, else the primary group, else `route.final` (or the first outbound), else the first top-level group, each followed down through nested groups by the runtime selection, a selector's `default`, or its first member; `endpoints` (WireGuard/AWG) count as servers; a profile without groups, its only server — and that attempt goes as a connection report. The first day had 16 installs whose single-server traffic failures came only as `start:VPN-200`; field check #2 (2026-11-22) still had 23 on 0.6.47, from selectors without `default`, nested groups and WireGuard/AWG endpoints, and no WireGuard/AWG report from Android at all), `port:bind` for a local port conflict; the VPN permission refused or revoked, or the system VPN consent dialog missing on the firmware (`perm:vpn_no_dialog`, since field check #3 found an unguarded launch); a subscription fetch that failed (`sub:http_4xx|http_5xx|timeout|dns|tls|refused|reset|unreachable`); a failed update step (`update:check_net|download|verify|install_*`). The release build keeps the names of exception classes (`-keepnames class * extends java.lang.Throwable` in `app/proguard-rules.pro`): the crash code is that name, and R8 had turned one into `crash:o82`. Frames of our own code stay R8-renamed; read them with the release's mapping file.

A native crash names its place since 0.7.19 (`NativeCrash.kt`): Android 12 and newer keeps the app's own tombstone
(`ApplicationExitInfo.getTraceInputStream`), and only the signal and the top twelve frames of the crashed thread are read: library,
function if the library names it, address, build id. Memory, registers and journal lines of the tombstone are never read into a report.
The signature takes the signal and the libraries, the addresses stand in the sample. The functions of `libbox.so` come from the symbols
of that very build: `~/releases/zapret-kvn/android-native-symbols/<tag>-native-debug-symbols.zip` (kept by the publisher), for example
`llvm-symbolizer -e arm64-v8a/libbox.so 0x1234`. By hand: `NativeCrashPlaceInstrumentedTest` after `kill -SEGV` on an emulator.

When the core ends the process itself (a Go panic or a fatal error), that place is `runtime.raise` for every cause: 4 of the 5 installs of
2026-12-26 said only that. The reason is in the text the core keeps in its working folder (`files/core/CrashReport-.log`, moved to
`crash_reports/<time>/go.log` at the next setup), and since 0.7.29 it is read once at the next start (`GoPanicReader`, `GoPanic`): the first line,
normalised like every other text, and the functions of the goroutine that fell with their source lines, never an argument or another goroutine.
A text left by the version before the update is sent too, marked «before the update». The folder is emptied afterwards: the core puts a copy of its
configuration, with keys, beside every text. By hand: `BrowserFetchInstrumentedTest` with the core of 0.7.27 ends the process, the next start reads why.

## The notice shows vpnbot's verdict

The line under the error is vpnbot's `text` for this report, as is (the app keeps no rule and no verdict text): a
preliminary one after the first copy, the final one after the completion. While the check runs it says
«Проверяем, где закрыт путь до сервера…»; until an answer arrives «Разбор сбоя появится, когда отчёт дойдёт до
сервиса.» (`ClientReporter.WAITING_TEXT`).

## Every failure is sent by itself; «Отправить отчёт» (owner 2026-11-19)

Every failed attempt is written and sent without asking (owner 2026-11-19, after a failure on his screen never
reached the panel): a failure that is not about the server goes with its raw `LOCAL_*` code or `NETWORK_LOST`
(the app's own start codes such as `CORE-…` have no contract shape and are left out), which vpnbot keeps out of
the server verdict and ranking. Servers of the user's own go as `foreign` (see «What is sent»).

The button «Отправить отчёт» next to the error stays for a user who wants to send it himself: it sends the queue
at once (the report is normally already written; it never writes a second one). The note under it says «Отчёт
отправлен» or «Отчёт в очереди, отправим при первой связи».

## The WARP entry hop (prepared 2026-11-25, off until vpnbot admits it)

Owner: «make more logs and put them in the database» for «Вход через Cloudflare WARP»; same shape as Windows
(`docs/CLIENT_REPORTS.md` of the Python app (tag v0.8.146)). `settings.warp_entry` (bool), two probes after `health`: `warp_register` (the app's own
account registration, `{r, ms}`; absent when the account file already existed) and `warp_tunnel`, and the details integer
`warp_retries`. The facts come from `WarpHopFacts.current()` (`config/WarpHopFacts.kt`, written by `SessionStarter`),
read by `ClientReporter` when the attempt ends. On Android only the registration is measured: `tunnel` and `retries`
stay empty (the core logs handshake retries at WARN, there is no counter), so no probe and no integer are invented.
`ReportChecks.warpLive` is false: vpnbot refuses a whole report with an unknown probe, so nothing of this is written or sent
until its «live» message; then the default turns true in code and a release carries it. Tests: `WarpReportFactsTest`.

## Reports v4: stage, side and line (live since 2026-12-03, vpnbot 6f6fa000fbce, schema 4)

Owner order 2026-12-03 (via the vpnbot coordinator): reports must show at what stage a line fails and whether it is
the server's side or the user's. The fields were agreed with the vpnbot reports chat; the app still sends raw facts
only and vpnbot alone decides the stage and the side ([Where the decision lives](#where-the-decision-lives)). They go in schema 4 reports; `ReportChecks.v4Live` is turned on by the app at start (Android 0.6.90, Windows 0.9.15)
once vpnbot's ingest admitted all eight fields (6f6fa000fbce, 2026-12-03 23:31Z); the library default stays off for the JVM
contract tests. Same names and rules as Windows `ReportsV4`.

- `key_fp`: the first 12 hex of SHA-256(`zapret-key-fp-v1:` + credential) of the line's key (VLESS/VMess `uuid`,
  Trojan/Shadowsocks/Hysteria2 `password`, NaiveProxy `user:pass`), for a server of the service only
  (`KeyCredential`). vpnbot computes the same from its key store and can tell whether this key is on that exit; the
  key itself never leaves the device.
- `ip_family`: `v4`/`v6` of the address the start used (the address the reporter was told by `noteAddress`).
- `prev_report_id`: an attempt on another line less than 2 minutes after a failure names that failure (`PrevLink`).
  The failover's (or the person's) next line is the control line: no extra control probe, the probe rules of
  2026-11-19 stand.
- `core_err`: the core's error class for the failed flow (`eof`, `reset`, `timeout`, `refused`, `tls`, `dns`,
  `auth`, `closed`, `other`), from the session's runtime error journal about that line, mapped from the shared runtime
  catalogue; EOF and a reset, one catalogue code, are told apart by the line's words (`CoreErrClass`).
- `tunnel_c` (no-data case only): the same HTTPS check through the tunnel on the OTHER provider's network than the one
  picked for `tunnel_a`/`tunnel_b` (Google picked → `cp.cloudflare.com`, Cloudflare picked → `www.gstatic.com`), so
  «the exit has no internet» is told from «one site is blocked».
- `tunnel_dns` (no-data case only): a fresh random name under a large real domain through the VPN network, whose DNS
  is the core's own resolver: an address is `answered`, a quick «no such host» `nxdomain` (the path works), silence
  for 5 s `timeout`.

- `phase` (schema 6 = schema 5 plus this optional field; agreed with the intake 2026-12-23): `running` = the server answered in this
  connection and then went silent (`onServerDied`), only with the outcome `failed`; `start` = every other attempt, also a line
  that came up and never answered. Until then a silent server of a running session looked exactly like a failed start.
  `ReportChecks.phaseLive` is turned on by the app at start since the intake took the field live (23.12 19:20 MSK, 5bbe12e4eeaa; Android 0.7.7, Windows 1.0.11): before that one refused record would have refused the whole batch. An
  attempt without the field (older apps) is «unknown»; `elapsed_ms = 0` does not tell the two apart.

Proof: `LineFactsTest` (formula vector shared with Windows and vpnbot, contract shape, the link window),
`ReportsV4Test` (core_err on the recorded runtime corpus `real_runtime_errors_corpus.json`, the same file Windows
proves its catalogue on; key_fp on the real test subscription and the NaiveProxy test key). Not proven until vpnbot is
live: that the ingest accepts the fields.

## Seeing it act

The runtime log (layer `app`) has a `client-report:` line per queued report and per sent batch
(`пакет N (direct) → HTTP 202`), the first copy and the completion (`… failed TARGET_…, проб 4, дополнение`), one
per path check (`проверка пути → control_front=answered/41мс tcp_target=timeout/4000мс …`, no addresses), vpnbot's
verdict (`вердикт sni_blocked (sni, proven)`), per flow measure and per button press. The files are in `noBackupFilesDir/client-reports/`
(`queue.jsonl`, `install-id`, `network-token`) and `subscriptions/server-ids.json`.

## Test runs send nothing (2026-11-19)

Device tests connect to local test servers, and every failure, even on a server that is not ours, is reported by
itself, so a test run would fill the production store with test rows (Windows 0.8.97 gate did: «A-works»,
«B-udp-lost»). The test runner `ZapretTestRunner` (androidTest) sets the JVM property
`zapret.kvn.client_reports=off` in its `onCreate`, before `Application.onCreate` and the lazy `AppContainer`;
`ClientReporter` then writes nothing to the queue, asks no token and sends nothing, while the notice and the path
check still work. The runtime log says `client-report: выключены (debug-сборка или zapret.kvn.client_reports=off)`.
Rule: `ClientReportSwitch`, test `ClientReportSwitchTest`.

Since 2026-11-21 a debug build (`BuildConfig.DEBUG`: emulator and bench builds, `.debug` suffix) never sends, whatever
the property says; release-type builds (stable and the test prereleases) still do. On 2026-11-20 Windows test
processes had twice put app errors of a developer tree into production; Windows now sends only from the frozen exe.

## Known limits

- An attempt that fails before the server check (bootstrap, core start) goes through
  `ClientReporter.onStartFailure` from `VpnRuntime.handleStartFailure`: it is always reported, with the
  path check's verdict when it names the server (for example `resolve`/`dns_nxdomain`), otherwise as `local_*`.
- A check cut by the start budget (`StartupBudgetExhausted`) is a failure with no traffic, not `cancelled`.
- Service slots (YouTube, Telegram, AI) switch servers without a check, so they produce no reports.
