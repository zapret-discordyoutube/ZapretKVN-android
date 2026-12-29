# Tailscale inside the app (owner decision 2026-12-24)

Android gives the VPN to one app at a time, so the official Tailscale app and this app cannot work together. The node therefore lives in
our core: one login by a link, and the person's own computers open from the phone while the VPN is on. The Tailscale app is not needed on
the phone. On Windows the ordinary Tailscale program works beside Zapret KVN and nothing is embedded there.

Off by default. The switch is on the page «Настройки → Tailscale», the page «Устройства» leads to it.

## Who owns what

- The protocol belongs to the native Tailscale code (`tsnet`, already a part of `libbox`). Nothing of it is written again here.
- sing-box is the gasket: the node is an endpoint without a TUN of its own, our TUN stays the only one.
- `TailscaleOverlay` puts the node, its name server and the rules into the finished runtime config, last of all. The saved profile and the
  route templates are never changed.

## Way of the traffic

| What | Where |
| --- | --- |
| `100.64.0.0/10`, `fd7a:115c:a1e0::/48` | the node |
| names of the tailnet, short names, the domains with a name server of their own in the tailnet (`preferred_by` in DNS) | the name server of the node |
| the domain from «Домашние имена» | the name server the person typed, through the node |
| a name of the home DNS that answers with a private address (`192.168.0.0/16` …) | straight into the Wi-Fi, in every routing mode |
| everything else, other private addresses included | as without Tailscale |
| everything else of an app that is here for the home only | straight, asked at the DNS of the network, as outside the VPN |

- Every `*.ts.net` name is asked at the node, from the first moment, and the answers of the node are not cached (`disable_cache`, 0.7.21). Until then only
  `preferred_by` led there, and it matches nothing before the first network map (0.1-1 s after the start): the question went to the public DNS,
  its «no such name» was kept for 300 s, and an app that asked in that second found the home closed for five minutes (the owner's phone, 2026-12-25).
- The address decides the way, a name only picks the name server. A domain of the home DNS often answers with an address of the home Wi-Fi,
  and the node has no way there: until 0.7.15 the name alone sent such a connection to the node and it ended with «address unreachable».
  A request that comes with a name and no address (a local proxy) is resolved by the node's name server first.
- Networks announced by other devices (subnet routes) are not taken (`accept_routes` is off): the same `192.168.1.0/24` exists in many homes.
- The first route rule refuses what comes FROM the tailnet. The core hands such a connection to the router with `127.0.0.1` as its address,
  so without the rule another device would reach the local ports of the phone.
- The guests of «Раздать VPN» do not get into the tailnet.
- The control server and the relays (DERP) are reached through the selected VPN server. Two devices talk straight over UDP when they can,
  through a relay when they cannot.
- While the apps are told IPv4 only, the node asks for IPv4 addresses only too (`domain_resolver` of the endpoint, 0.7.17). It always tried an IPv6 address of the control server first; behind a PC with Windows 1.0.20 or older, whose SOCKS5
  entrance said «connected» and then cut every IPv6 connection, it stayed at that one address for good: «Подключается…» without an end (the owner's phone, 2026-12-25). Windows 1.0.21 refuses in the SOCKS5 answer itself.
- Traffic to the tailnet does not count as traffic of the VPN server: a home computer that is off says nothing about the server.

## Login on a phone that is not one's own

«Войти с другого устройства» (after 0.7.21) shows the login link as a QR code. The person scans it with the phone where they are signed in to Tailscale
and confirms there, so no account is typed on this one (asked for on 2026-12-25 for somebody else's phone). The link names only this node. The access ends
when the device is removed from the list on the site of Tailscale.

## Which apps see the home

An app outside the VPN never reaches the tailnet: its names are unknown there, and Android tells the VPN app nothing about the attempt. The
owner's panel app failed that way (2026-12-25), and the owner asked for a check and a repair by the program itself. `HomeApps` holds the rules:

- «Только домашние устройства» is a third state of an app beside «через VPN» and «мимо VPN». The app enters the TUN, the home devices go to
  the node, everything else goes straight, before the refusals of QUIC and IPv6. The list is in `AppSelectionStore` and acts only while
  Tailscale is on. In the mode «Приложения напрямую» it takes a direct app into the TUN the same way.
- Known clients of a home server (Immich, Home Assistant, Jellyfin and others) join by themselves before a start with Tailscale, once. An
  app the person took out, or gave no internet, is not brought back.
- The apps of the server panel are known too (owner 2026-12-26). Their names are not public, so `HomeApps` holds the SHA-256 of the
  package name; to add one: `printf %s NAME | sha256sum`. For this the start reads the list of all apps, only while Tailscale is on.
- An app installed from a file is asked about: one notification, and a card on the page with one button. The answer «Не нужно» is kept.
  Russian apps, other VPN clients and apps without the network permission are not asked about (0.7.21: a real phone had 20 names in the card).
- Not every app is let in, because an app inside a VPN sees that a VPN is on, and banks refuse to work then.
- The list of the apps is fixed when the VPN starts, so a change restarts it, once, when the person leaves the list.

## Failures

The ordinary VPN never depends on the node: a node that cannot start is reported as `StartFailed` and the start goes on; a control server
that is down leaves the known devices open; an ended login closes only the tailnet. The person sees one notice («войдите снова») and the
page has the button. The new link comes without a restart of the VPN.

## Core patch 0052

- `PostStart` of the endpoint is not fatal, `StartFailed` in the status.
- After the login ended, a new link is asked for by itself (3 s without a link, no auth key).
- `taildrop_disabled`: files sent by other devices are refused instead of filling the storage.
- `detour` covers the relays too. The fork dials them with `NewDialerAlwaysDirect`; the hook is `netns.wrapDialer`, reached by
  `go:linkname`. `TestZapretRelaysFollowTheDetour` fails when an update of the fork moves it.
- `tailscale` is not a proxy type for the traffic counters.

Core patch 0055 (after 0.7.21): the login a person has just confirmed is not thrown away. Between the confirmation and the first network map the state is
`NeedsLogin` without a link, the same as after an ended login, and 0052 asked for a new link after 3 s: on a slow line the fresh login was lost and
the person had to log in twice. A link that was given and is gone is now waited for a minute.
`TestZapretSlowNetworkMapKeepsTheLogin` holds the uplink for 8 s after the confirmation against a real Headscale (`KVN_HEADSCALE` = the program).

Core patch 0056 (after 0.7.21) and the steady port: the first connection to a device after a start no longer takes 5-24 s. Two packets got lost there.

- The first handshake of WireGuard goes out before Tailscale knows a way to the device, and the repeat comes after 5 s. `peer_path.go` asks for the way
  first (a disco ping, at most 2 s, remembered until the network changes). The packets of the TUN are forwarded past `DialContext`, so
  `PreMatchFlow` lets the first TCP or UDP flow to a device take the usual way. A device that is off costs up to 2 s more before the usual failure.
- The other device believes our last address for 6.5 s and answers only there; the node had a new UDP port at every start. `listen_port` is now one
  for the life of the process (`TailnetOptions.listenPort`).

Measured in the emulator with the real app, each part taken out in turn: neither 5.1 s and 24 s; the port alone 0.09 s, 24 s and 8 s; the patch alone 5.2 s; both 0.05-0.15 s.

Core patch 0058 (after 0.7.22): in the first 4 s after a start «no such name» is not said for a name the node cannot know yet, the question waits for the first
network map (`dns_patience.go`). Until then an app that asked in the first second was refused and came back only after a pause of its own.

## Files and secrets

- The login is in `files/tailscale`, out of the backup. «Выйти» logs out at the control server and deletes it.
- The login link and the names of the devices are not written to the runtime log. The account name (an e-mail) is masked there since 0.7.21.

## Tests

- `TailscaleReachInstrumentedTest`: the real control server of Tailscale through real lines, after every kind of restart (no account needed, the login link is the answer).
- `TailscaleOverlayTest`, `TailnetStateTest`, `TailscalePresenterTest`, `HomeAppsTest`.
- `TailscaleLiveInstrumentedTest#anAppPastTheVpnIsLetInForTheHomeAndKeepsItsInternet`: past the VPN nothing of the home opens; for the home
  only every way opens and the exit address stays the one of the phone; in the list of the VPN the exit is the one of the server.
- `TailscaleLiveInstrumentedTest`: the real app on the real subscription servers with a Headscale control server and a second node on the
  host. It covers the login, names, addresses, a knock on the local ports, a change of the network, the ended login, damaged files and the
  switch off. The file `files/tailscale-control-url` names the control server, only a debug build reads it.
