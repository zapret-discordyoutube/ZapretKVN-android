# Quick links

Owner, 2026-12-27: «zapretkvn:// и happ:// и другие клиенты добавь быстрые ссылки и научим запрет квн быстрым командам». Since Android 0.7.34 and Windows 1.0.27.

| Link | What happens |
|---|---|
| `zapretkvn://import?url=<address>&name=<name>` | The form «Добавить подписку» with the address filled in; the person confirms. `url` is an https address, percent-encoded (`encodeURIComponent`); `name` is optional. A server link or a `happ://` link may stand in `url` too |
| `zapretkvn://connect` | Connects to the chosen server |
| `zapretkvn://disconnect` | Asks «Отключить VPN?» and disconnects after a yes |
| `zapretkvn://toggle` | The one of the two that changes the state |
| `zapretkvn://update` | Refreshes every subscription |
| `zapretkvn://open?page=<page>` | Opens a page: home, subscriptions, servers, services, routing, devices, masking, diagnostics, updates, settings |
| `happ://`, `incy://`, `v2raytun://` | The add link of another client, encrypted Happ links included: the same form |
| `v2rayng://`, `v2box://`, `hiddify://`, `sing-box://`, `streisand://`, `karing://` | The https address in `url=` or in the path: the same form |
| `vless://`, `vmess://`, `trojan://`, `ss://`, `hysteria://`, `hysteria2://`, `hy2://`, `tuic://`, `naive+https://` | One server: shown before it is added |

Rules: any page can hold such a link, so nothing is added and the VPN is not stopped without the person's word. An address without encryption (`http://`), with a login in it or without a dot in the host is refused.
The site of the subscription is always shown. The link holds a personal key: it is never written to a journal. Clash links are not taken: their subscriptions are YAML, which the app does not read.

Code: `QuickLink` (pure), held with Windows to `shared/quick-links-cases.json`; the manifest names the same schemes (`QuickLinkTest` compares them); `MainActivity.openQuickLink` does what the link says.
When another app has the same scheme, Android asks the person which one to open. A text shared with «Поделиться» is read the same way: its first link.
A button in a Telegram message opens only http(s) and tg links, so a page in between is needed.

## Adding a subscription: one «Добавить»

Until 0.7.33 the person pressed «Загрузить preview» and then «Один профиль-группа». Now the form has one «Добавить»: the list is fetched, checked by the core and stored at once.
The window with the servers opens only when there is something to decide (`needsImportDecision`: servers left out, a ready configuration file) or when the person asked for it («Дополнительно» → «Сначала показать серверы»; separate profiles are made there too).
A subscription that is stored already is not added twice. After the first one the app opens Home.
