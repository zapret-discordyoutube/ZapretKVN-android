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

## Files and secrets

- The login is in `files/tailscale`, out of the backup. «Выйти» logs out at the control server and deletes it.
- The login link and the names of the devices are not written to the runtime log.

## Tests

- `TailscaleOverlayTest`, `TailnetStateTest`, `TailscalePresenterTest`.
- `TailscaleLiveInstrumentedTest`: the real app on the real subscription servers with a Headscale control server and a second node on the
  host. It covers the login, names, addresses, a knock on the local ports, a change of the network, the ended login, damaged files and the
  switch off. The file `files/tailscale-control-url` names the control server, only a debug build reads it.
