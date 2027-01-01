# Zapret KVN Android — главный план архитектуры

Актуальная карта пакетов обеих платформ: [структура исходников](SOURCE_LAYOUT.md).

> **Читать первым.** Это главный документ для человека или ИИ, продолжающего проект. Он фиксирует границы MVP, владельцев данных, порядок реализации и запрещённые усложнения. Детали сетевой политики находятся в [ROUTING_ARCHITECTURE.md](ROUTING_ARCHITECTURE.md), детали DNS и Android VPN — в [DNS_ARCHITECTURE.md](DNS_ARCHITECTURE.md), rootless hardening — в [VPN_HIDING_ARCHITECTURE.md](VPN_HIDING_ARCHITECTURE.md), границы входных форматов — в [IMPORT_FORMATS.md](IMPORT_FORMATS.md), рабочие TODO и gates — в [IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md).

| Поле | Значение |
|---|---|
| Статус | Этапы 0–7 и automated Gate 8 реализованы; внешний signing/release и физические release-gates открыты |
| Последний аудит | 25 июля 2026 года |
| Минимальная ОС | Android 8.0, API 26 |
| Устройства MVP | Только телефоны |
| Ядро (прокладка) | `sing-box-extended` tag `v1.14.6-extended-2.7.4` (актуальный пин: `core.properties`) |
| Точный commit | `ec8956ae07d2c0103b19d56b02f0c798e802a68b` |
| Родные ядра в `libbox` | Hysteria2: официальный клиент `apernet/hysteria` `app/v2.13.0` (патч 0003, вместо `sing-quic/hysteria*`); VLESS, VMess и Trojan: Xray-core `v26.11.9` (модуль `v1.260327.1-0.20261109052709-676eaf66f8f0`) (патч 0004, `protocol/xraycore`; VMess и Trojan добавлены патчем 0018 по решению владельца 2026-11-16: у sing-box нет XHTTP для них, а Xray исполняет любой свой протокол поверх любого транспорта); WireGuard/AWG: Amnezia (патчи 0001 и 0005). Все слинкованы в общий `libbox.so`, без sidecar-процессов и второго TUN; сокеты защищает пакетный dialer sing-box |
| Текущий workspace | Android app + изолированные `app-updater`/`network-bootstrap`/import libraries, один VPN service, pinned libbox и packaged `.srs` |

## Порядок доверия

Если документы кажутся противоречивыми:

1. Этот файл определяет продукт, объём MVP и порядок работ.
2. Routing ADR определяет per-app, domain/IP/rule-set и `direct/proxy/reject`.
3. DNS ADR определяет `VpnService`, DNS, Private DNS, bootstrap и сетевой lifecycle.
4. VPN Hiding ADR определяет допустимый rootless hardening effective runtime.
5. Политика форматов определяет допустимые преобразования URI/subscription в JSON.
6. Поведение ядра определяется зафиксированным исходным commit и проверяемым patchset,
   SHA-256 которого входит в build/release/diagnostic metadata.

Нельзя молча придумывать второй исполняемый формат конфигурации, скрытые правила или
исправлять профиль без отражения в effective JSON. Ограниченные глобальные
runtime-intent допустимы только после явной фиксации в ADR, с видимым состоянием в UI,
тестом и отражением результата в effective diagnostic JSON.

## Основа архитектуры: родные ядра, sing-box как прокладка

Решение владельца 2026-11-04; на ней стоит всё остальное.

- Каждый протокол работает на своём полном родном ядре, чтобы всё работало максимально правильно: VLESS (Reality, XHTTP), VMess и Trojan идут на Xray-core, Hysteria2 на официальный Hysteria, WG/AWG на Amnezia, остальные протоколы на sing-box. Родное ядро делает всё для своего протокола; не переписываем и не приближаем поведение протокола в sing-box или в коде приложения, если для него есть родное ядро.
- sing-box только прокладка-посредник: единственный владелец TUN, маршрутизации, DNS и protected sockets и связующее звено между родными ядрами и системой. Он не владеет протокольным поведением чужого ядра, а родные ядра не держат вторую политику маршрутизации.
- Ядер со временем будет много, по одному родному на протокол, которому оно нужно. Новое ядро это новый владелец протокола за той же прокладкой, а не замена sing-box и не откат между реализациями.
- На Android родные ядра встроены библиотеками за общим интерфейсом outbound. Та же граница на Windows: [RUNTIME_MODULES.md](https://git.zapret.moe/zapretkvn/zapret-kvn/src/branch/main/docs/RUNTIME_MODULES.md).

## Цель MVP

Zapret KVN — независимый нативный Android-клиент sing-box-extended:

- импортирует JSON, ссылки, подписки, QR, буфер и файл;
- позволяет подключиться без ручной работы с JSON;
- сохраняет настоящий sing-box JSON и неизвестные extended-поля;
- даёт простой GUI для наиболее частых полей и raw-редактор для остальных;
- для новых managed-профилей по умолчанию направляет RU и LAN напрямую, а остальное через VPN только у выбранных приложений, экономя VPN-сервер;
- распространяется готовым APK только через Forgejo Releases.

Основной приоритет: корректность → простота → скорость → дополнительные функции.

## Канонические решения

| Область | Решение MVP |
|---|---|
| UI | Kotlin, Jetpack Compose, Material 3 |
| Навигация | 4 нижние вкладки: Главная, Серверы, Маршруты, Настройки; свой стек экранов (`ui/nav/Navigator`), без navigation-compose |
| Архитектура проекта | `app` владеет продуктом; `app-updater` изолирует release/download/verification; `network-bootstrap` изолирует Android network/DNS; libraries не зависят от app |
| Состояние UI | `ViewModel` + `StateFlow` |
| DI | Один ручной `AppContainer`, без Hilt/Koin |
| Процесс | Один Android process; `VpnService`, UI и libbox без отдельного `android:process` |
| VPN | Один foreground `VpnService`, один Android TUN, один libbox instance |
| Конфигурация | Настоящий sing-box JSON — база транспорта профиля; общие destination-rules хранятся как ограниченный UI intent и компилируются в единственный effective sing-box JSON |
| Импорт | Вход сразу преобразуется в JSON; Clash YAML и неподтверждённые URI не входят в MVP |
| Настройки | DataStore только для глобальных/UI-настроек |
| Профили | JSON-файлы через `AtomicFile`, одна резервная копия |
| Метаданные | Маленький app-private index без копии route/DNS-конфигурации |
| Приложения | Android allowlist применяется один раз в `VpnService.Builder` |
| Маршруты | sing-box `route.rules`: `direct`, selected proxy или `reject` |
| GEO/списки | Локальные binary `.srs` rule-set внутри APK |
| DNS | FakeIP выключен; Android bootstrap; Auto: DNS профиля → DNS узла → Android |
| Rootless hardening | Один compile-time/runtime overlay без process/thread/polling; localhost endpoints закрыты по умолчанию |
| Go runtime | `Libbox.SetMemoryLimit(false)`: стандартный GC, без Android GC=10 |
| Телеметрия | Только session totals; 1 Гц лишь пока главная видима |
| Ядро | Встроено в APK и обновляется только вместе с приложением |
| Обновления | Forgejo Releases, Stable/Beta, APK + SHA-256 |
| Фоновая работа | Только включённый пользователем VPN service, включая видимую сетевую паузу без TUN; нет фоновой синхронизации |

Для targetSdk 34+ единственный VPN service объявляет foreground type `systemExempted`: официальная таблица Android прямо включает в допустимые случаи VPN-приложения, настроенные через системный VPN consent. `specialUse` не нужен и не создаёт лишнюю Play Console review-категорию. Lint пока требует `SCHEDULE_EXACT_ALARM` без учёта VPN-исключения, поэтому только на service стоит точечный `tools:ignore="ForegroundServicePermission"`; alarm-разрешение намеренно не добавляется. См. [Android foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types#system-exempted).

## Неподвижные инварианты

1. Физически существует ровно один Android TUN.
2. Невыбранный UID не попадает в TUN и не виден libbox.
3. Выбранный UID полностью попадает в TUN по IPv4 и IPv6.
4. Android решает только область приложений; sing-box решает только назначения и outbound.
5. Быстрые пресеты не создают дублирующие `package_name` route-правила.
6. В управляемом Android TUN нет GEO/LAN route exclusions.
7. `direct` проходит через локальный core, но не использует VPN-сервер.
8. Новая блокировка использует `action: reject`, а не legacy block outbound.
9. Блокировка действует только на приложения, уже включённые в область VPN.
10. FakeIP, глобальный sniff, root и второй VPN/TUN по умолчанию запрещены.
11. Любая ошибка после открытия TUN полностью закрывает PFD и core.
12. Статус «Подключено» появляется только после DNS и HTTPS health-check. У WireGuard/AmneziaWG со списком сетей в AllowedIPs сайты проверки идут мимо сервера, поэтому нужен ещё ответ на рукопожатие (`ListedServerCheck`, с 0.7.31): один байт на адрес из списка заставляет ядро спросить сервер, строки ядра говорят, ответил ли он. «Сервер не отвечает» только по доказательству: ядро спросило не меньше двух раз и за 15 секунд не получило ответа. Проверено на настоящем сервере и на том же сервере с молчащим портом (`ForeignConnectedLiveInstrumentedTest`).
    Молчащая выбранная линия не бросается по сроку (`StartRace`, с 0.7.41): первые 5 с проверяется только она, потом ядро рядом спрашивает две запасные (relay-проверка, трафик не переключается). Уход только тогда, когда запасная ответила, а выбранная всё ещё молчит; не ответил никто — виновата сеть, и линия сохраняет полный срок. Прежний предел 5 с давал 29 % всех неудачных запусков Android (95 127 запусков за неделю до 29.12.2026), а каждый десятый удачный запуск длиннее 5 с. «Прогрета ли линия» считается от начала её проверки, а не за всю сессию: иначе линия, взятая после работавшей, получала один вопрос DNS вместо 14,5 с.
    Больной выход (`SickExit`, с 0.7.42): сервер отвечает, но теряет большую часть НОВЫХ соединений. Признак: за 30 с не ответили 5 и больше новых соединений к трём разным сайтам, и это не меньше 60 % тех, о которых уже можно судить. Потом своя проверка: три сайта сразу через линию, больна та, где за 10 с молчат два. Ответ DNS ничего не доказывает (может отвечать резолвер самого узла). Уход только на линию с другим `server_id`, все линии этого сервера выбывают на час; другого сервера нет — остаёмся. Журналы одного телефона (28 ч с экраном, 22–30.11.2026): 7 тревог за неделю, 4 продолжались и в следующую минуту, 1 прошла сама, про 2 судить нельзя. На живом больном выходе правило не проверено. Выключатель: `SickExit.ENABLED`.
13. Приложение не держит `WakeLock`, не использует alarm и WorkManager и не делает периодический health-check. Единственный планировщик — платформенный `JobScheduler` с суточной проверкой обновлений (`updates/UpdateCheckJob.kt`); он не сохраняется между перезагрузками и ставится заново при каждом запуске процесса.
14. «Автоматически» сначала пробует DNS профиля, затем DNS узла через туннель и только после подтверждённой DNS-ошибки — DNS Android; каждый переход создаёт чистую bounded-сессию без фонового retry.
15. Скорость не показывается в уведомлении; status/log streams существуют только пока нужен соответствующий экран.
16. Управляемый профиль не создаёт NTP, remote rule-set, периодический URL-test или явный persistent keepalive сверх defaults выбранного протокола.
17. `VpnService.Builder.allowBypass()` не вызывается; rootless hardening не обещает скрыть системный TUN/`TRANSPORT_VPN`.
18. Updater не создаёт постоянного Forgejo route: VPN overlay существует только пока операция (проверка и последующая загрузка) идёт через VPN, совпадает одновременно по package приложения и Forgejo hostname и всегда снимается через восстановление сессии. Фоновое задание не запускает выключенный VPN.

## Реальный сетевой путь

```text
невыбранное приложение
    └─ Android system network
       TUN, libbox, DNS и VPN-сервер его не видят

выбранное приложение
    └─ Android VpnService allowlist
        └─ один TUN
            └─ libbox / sing-box
                ├─ reject  → локальный отказ
                ├─ direct  → underlying Android network
                └─ proxy   → выбранный VPN outbound
```

Это максимально раннее безопасное отсечение на обычном Android без root. Приложение можно исключить до TUN, но нельзя запретить ему сеть публичным `VpnService` API: исключение означает direct. Домен появляется только после DNS/sniff/reverse mapping, поэтому доменное решение до sing-box невозможно.

## Последовательность подключения

Один `VpnController` и один service-lock выполняют запуск строго последовательно:

1. Проверить выбранный профиль и непустую allowlist.
2. Получить системное VPN-разрешение при необходимости.
3. Зафиксировать generation token и текущую underlying сеть через event-driven Android callback с
   `NET_CAPABILITY_NOT_VPN`; собственный TUN не может стать underlying network.
4. Прочитать профиль и создать runtime-копию JSON.
5. Проверить один TUN, полные IPv4/IPv6 routes, rule-set assets и запрещённые socket bind-поля.
6. Очистить импортированные `include_package`/`exclude_package` только в runtime-копии и применить одну глобальную allowlist.
7. Добавить только разрешённые runtime overlays: health-check, runtime-only hosts bootstrap из свежего pre-VPN resolve или допустимого LKG строго для выбранного member, минимальный Android DNS для профиля без DNS и внутренний WireGuard MTU, если он отсутствует.
8. Выполнить `libbox CheckConfig()` до `establish()`.
9. Проверить captive portal/Private DNS и разрешить адрес активного proxy-сервера через underlying Android network.
10. Создать platform adapter и локальный libbox command server в том же Android process.
11. Вызвать `startOrReloadService()`: libbox синхронно вызывает `OpenTun(TunOptions)`, а adapter создаёт один `VpnService.Builder`, применяет приложения, адреса, полные routes и внутренний DNS.
12. `Builder.establish()` возвращает Android PFD; libbox дублирует его FD и запускает единственный core поверх этого же TUN. Второго адаптера или второго TUN здесь нет. При полном перезапуске новая сессия берёт тот же TUN, см. «Перезапуск без выхода мимо VPN».
13. Проверить DNS и HTTPS через Android TUN. Для HTTPS runtime-копия включает TLS sniff только для package Zapret KVN и порта 443, после чего точные probe-hostnames направляются в выбранный outbound. Это доказывает настоящий путь через proxy без глобального sniff и без отдельного WireGuard-only gate. В Auto подтверждённая именно DNS-ошибка полностью закрывает текущие core/PFD/callbacks и запускает следующий кандидат `профиль → DNS узла → Android`; максимум три попытки внутри общего deadline 45 секунд. Ошибка data-plane, JSON или HTTPS-пути не считается DNS-ошибкой и не запускает переключение.
14. Только после успеха показать «Подключено»; сбор 1 Hz session-only статистики начать лишь при видимой главной.

Ожидание физической сети выполняется до шага 4 и не входит в общий deadline 45 секунд: сначала ждём зрелую сеть 10 секунд, затем любую пригодную ещё 15. Бюджет подключения не должен тратиться на то, что Android ещё поднимает Wi-Fi.

Любая ошибка или revoke выполняет один идемпотентный stop без ожидания общего lifecycle mutex: generation немедленно инвалидируется, текущий lifecycle job отменяется, Android TUN/PFD закрывается первым, затем последовательно закрываются callbacks, command clients, libbox service и command server. Монитор сети принадлежит сервису и переживает сессию: сессия снимает только свою подписку. Терминальный `Error`/`Stopped` публикуется только после этого cleanup, чтобы немедленный повторный запуск не пересёкся со старым foreground startId на Android 8–9. Невыбранные приложения всё это время продолжают работать напрямую.

### Автоматическое восстановление

Транзиентный отказ не терминален. `NET-101` переводит сервис в состояние «Переподключение» и ждёт события `ConnectivityManager` о пригодной сети; `NET-102`, `DNS-101` и `DNS-105` повторяются через ограниченный backoff 1 → 2 → 4 секунды с потолком 15. Отказ без стабильного кода тоже считается транзиентным, если физическая сеть сменилась под уже работающей попыткой: её результат ничего не говорит о профиле. Отказ в сети, где Android сам не подтвердил интернет (нет `VALIDATED`, не captive portal), тоже ведёт к ожиданию сети, а не к финальной ошибке, и другой сервер при этом не пробуется: такая сеть роняет любой сервер одинаково (решение владельца 2026-12-19, `VpnRecoveryPolicy.networkWithoutInternet`, `RecoveryCoordinator.networkWithoutInternet`). Ожидание ограничено тем же числом попыток.

Ожидание физической сети не ограничено по времени: выключенная на ночь сеть не должна превращаться в ошибку, которую пользователь потом чинит руками. Это ожидание события `ConnectivityManager`, а не серия попыток — ни таймера, ни опроса, ни wakelock оно не создаёт, а состояние и кнопка «Остановить» всё это время видны.

Границы применяются к числу попыток подключения: три подряд идущих на одной сети и восемь на всю серию. Счётчик подряд идущих обнуляется при появлении другой физической сети, общий — только при успешном подключении или действии пользователя; он же и есть страховка от ping-pong Wi-Fi ↔ cellular. По исчерпании публикуется исходный код отказа и сервис останавливается.

Всё остальное остаётся терминальным немедленно: профиль, allowlist, политика Android, strict Private DNS, deadline подключения, отказ data-plane и captive portal (`NET-110`). Captive portal исключён сознательно — без авторизации в браузере сеть не станет пригодной, и держать foreground-сервис в ожидании действия пользователя дороже честной ошибки.

На время восстановления TUN закрыт, поэтому выбранные приложения временно идут напрямую — ровно как и при терминальной ошибке. Callback сети закрывается до публикации терминального состояния, чтобы «остановлено» означало полностью освобождённые ресурсы.

Включённая по умолчанию настройка «Только IPv4 через VPN» влияет только на сгенерированные DNS-правила доменов, которые effective route отправит в proxy. Она действует в явных Secure/DNS Android и после перехода Auto к этим managed-этапам, но не меняет первую попытку с DNS профиля, direct/LAN, IPv6-маршрут TUN, сохранённый профиль или режим «Из JSON». Это предотвращает выбор AAAA у dual-stack сайтов для WireGuard-профиля только с внутренним IPv4. IPv6-only трафик требует настоящего IPv6-адреса внутри WireGuard-профиля; отключение фильтра не может добавить его автоматически.

Baseline underlying-сети остаётся неизменяемым на всю сессию. Callback-flap
`A → B → A` отменяет pending restart; после debounce итоговый policy key
проверяется ещё раз. Контролируемый restart выполняется только если сеть или
DNS/captive policy действительно остались отличными от baseline.

Debounce зависит от зрелости новой сети: 750 мс, если Android уже отдал резолверы
и вердикт о доступе в интернет, иначе 3 секунды с потолком ожидания 12 секунд.
Перезапуск на ещё не настроенном кандидате заканчивался `NET-101`/`NET-102`, а сети,
которые Android никогда не пометит validated, не должны навсегда удерживать сессию
на мёртвом линке.

### Автоматизация по типу сети

По умолчанию автоматизация выключена и lifecycle полностью совпадает с прежним:
пользователь запускает VPN вручную, а активная сессия переживает смену underlying
сети контролируемым restart. После явного включения пользователь независимо выбирает,
должен ли KVN работать в Wi-Fi, cellular, Ethernet и неизвестных Android transport.
Дополнительный bounded-список содержит не более 32 доверенных SSID; его правило можно
временно отключить без удаления списка.

Автоматика вооружается только явным запуском VPN. Если текущая сеть запрещена правилом,
TUN/PFD, core и command clients полностью закрываются, а тот же foreground `VpnService`
остаётся в видимом состоянии `Paused` с одним event-driven `NetworkCallback`. При появлении
разрешённой сети сервис запускает последний профиль; ручная остановка закрывает callback,
notification и сам сервис. Кнопка «Подключить сейчас» временно игнорирует правило только
для текущей identity underlying-сети; следующая смена сети снова применяет сохранённую
политику. Polling, alarm, job, WorkManager и WakeLock не создаются.

Правило «весь Wi-Fi» использует только transport и не требует runtime-разрешения. Точное
правило доверенного Wi-Fi использует SSID из `WifiInfo`; Android может открыть его только
после явного разрешения точного местоположения и при включённой системной геолокации.
Если SSID недоступен или отозван, политика fail-open относительно сети: VPN остаётся
включённым. SSID хранится только локально; diagnostic JSON содержит лишь число сетей и
флаги политики. Временный updater route считается явным пользовательским действием,
может кратко обойти сетевую паузу и затем восстанавливает прежнее paused/connected состояние.

## Экраны

```text
Главная
├─ Статус, большая кнопка и «умный» заголовок по состоянию
├─ Текущий сервер: флаг, протокол, задержка словом
├─ Сеть: IP выхода (по нажатию «Показать IP»), Relay HTTPS; время сессии
├─ Трафик: скорость, лёгкий график 60 секунд, итоги сессии
└─ Режим (выбор пресета на месте) и приложения

Подписки (своя вкладка с 2026-12-19, владелец: «не смешивать с серверами»)
├─ Карточки подписок, файлов и ссылок; активная отмечена, нажатие выбирает
├─ Что сообщил провайдер: трафик, срок оплаты, объявление; «Обновить», «Поддержка»
└─ ⋮: серверы, обновить с предпросмотром, переименовать, настройки, JSON, удалить

Серверы
├─ Заголовок и мелко имя активной подписки (нажатие → «Подписки»)
├─ Поиск и чипы стран
└─ Группы человеческими словами и строки серверов

Маршруты
├─ Что идёт через VPN: выбранные приложения или все кроме
├─ Режим (preset) и блокировка приложений
├─ Правила предложениями: VPN / напрямую / блокировать
└─ Дополнительно: итог, diff, raw JSON

Настройки (каждая страница — отдельный экран со своей шапкой)
├─ Сеть и DNS, автоматизация VPN, автопереключение сервера
├─ Оформление, скрытие адресов
├─ Обновления, сообщество, о приложении
└─ Дополнительно: скрытие VPN, диагностика
```

UI разделён на `*Route` (собирает потоки через `collectAsStateWithLifecycle`) и
stateless-экран; преобразование domain → текст живёт в чистых презентерах с
юнит-тестами. Частые данные (трафик, таймер, график) читаются только листовыми
элементами, поэтому экран целиком раз в секунду не перерисовывается.

### Главная

Главная кнопка (2026-12-19, владелец: «красивее, интереснее, переливающиеся, пятиугольник, ромб… но быстрый и не кушающий
много ЦП») — фигура, а не круг: выключено — пятиугольник с переливающимся контуром; подключение — фигура перетекает
пятиугольник → ромб → шестиугольник → треугольник и вращается; подключено — восьмилепестковый «цветок» с заливкой из трёх
цветовых пятен и один блик; ошибка — ромб, который вздрагивает. Фигура — 120 радиусов по углам (`OrbGeometry`, тесты
`OrbGeometryTest`): переход — смешивание двух массивов, одна переиспользуемая `Path`, все анимированные значения читаются в
фазе рисования. Кадры идут только во время подключения и короткой смены состояния; кнопка в покое не рисует ничего, при
выключенных системных анимациях фигура меняется без циклов. Заливка не круговым градиентом: у него шов, эмулятор рисовал
его линией. «О нас» — плитка в конце Главной (из нижней панели ушла, её место заняли «Подписки»).

Компактная карточка показывает максимум полезного без тяжёлого dashboard:

- состояние;
- профиль/сервер;
- IP выхода (только по нажатию) и Relay HTTPS как независимые показатели;
- время;
- получено/отправлено;
- две тонкие линии скорости за 60 секунд.

Статистика хранится только в памяти текущей сессии. Суммарные счётчики читаются раз в секунду только пока главная находится в lifecycle `STARTED`; при уходе с экрана stream и ticker закрываются. IP выхода сам не запрашивается: строка «IP выхода» показывает «Показать IP», запрос уходит только по нажатию, результат живёт до смены сервера или переподключения; Relay HTTPS запускается только явной командой проверки задержек. Последний результат каждой пробы по каждому серверу сохраняется в `noBackupFilesDir/server-latency.json` (ключ — профиль и стабильный тег сервера плюс SHA-256-отпечаток типа и адреса, сам адрес не пишется) и показывается сразу после запуска приложения с возрастом замера; записи исчезнувших профилей и серверов удаляются при пересчёте списка серверов. Постоянное уведомление показывает только состояние, а не живую скорость.

В production runtime всегда создаётся внутренний `clash_api` traffic manager, но
без `external_controller` или сетевого listener. Постоянный command client слушает
только event-driven группы. Отдельный `CommandStatus` client с интервалом 1 секунду
существует лишь при одновременно `STARTED` Activity и выбранной вкладке «Главная»;
его закрытие прекращает ticker в самом core. `CommandConnections` не создаётся.
`CommandLog` (только для открытой диагностики, общий поток с 0.7.42 идёт через `daemon.HostLog`, docs/RUNTIME_LOG.md) кратко захватывает bounded core-лог во время connect health-check,
затем существует только при открытом экране диагностики.

Исключение — единый поток счётчиков трафика сессии (`CoreSession.trafficSamples()`,
`TrafficSample`: uplink/downlink total, число соединений ядра — трекеры traffic manager
и route ConnectionManager — и monotonic-время отсчёта; накопительные с начала сессии).
Он открыт, пока сессия подключена и экран горит (или открыта главная/диагностика), с
интервалом 5 секунд: при погашенном экране клиента нет и VPN в простое не имеет
периодической работы, при включении экрана клиент открывается снова. Поток питает один
`CommandStatus` client: если главная держит свой 1 Гц client (`statusClients`), отсчёты
берутся из него, прореженные до одного в ~5 с, и отдельный клиент закрыт; иначе
открывается отдельный 5-секундный client со своим счётчиком `speedMonitorClients`, и
`statusClients` при скрытой главной остаётся 0. Потребители: история сессий
(`session_history` в diagnostic JSON), детектор «подключено, но данные не идут» и
«умная проверка».

«Умная проверка» (настройка «Переключать при низкой скорости», по умолчанию включена)
подписана на тот же поток (`downlinkTotal` и число соединений) и своего клиента не
открывает. По отсчётам детектор
ищет 20 секунд подряд спроса при скорости ниже 128 КБ/с. Сам по себе он
ничего не переключает: запускается один эпизод с ограниченной загрузкой
тестового файла через туннель (3 МиБ / 6 с, тот же URL, что у ПК). libbox не
меряет скорость outbound без переключения селектора, поэтому кандидат из той же
группы (лучший по сохранённому пингу) проверяется пробным переключением тем же
selector hot-switch, что у failover, и закрепляется только если он не ниже
порога и минимум вдвое быстрее; иначе селектор возвращается. Антифлап: 5 минут
после ложной тревоги или неясного замера, 10 минут после любого переключения,
30 минут метки «медленный», 30 минут после ручного выбора сервера (failover это не затрагивает, переключение настройки сбрасывает), не больше 3 переключений в час, дедлайн эпизода
120 секунд. Экран погашен или настройка выключена — подписки нет. Фактическое переключение показывается сообщением
в приложении и в тексте постоянного уведомления; решения пишутся в диагностику.

Ручной выбор сервера при живом подключении идёт транзакцией (`SelectionTransaction`): селектор переключается
сразу, проверка идёт через выбранный сервер, мёртвый сервер возвращает прежний (профиль не меняется). Раньше
строка отказавшего сервера продолжала показывать старую задержку («146 мс · давно»), и выбор «сам откатывался» без
видимой причины (полевой случай 14.11.2026, сервер, до которого не доходит UDP). С Android 0.6.7 при откате по мёртвому
серверу его строка получает «Нет ответа · было N мс» (`LatencyProbeReducer.markUnreachable`, чистая функция с тестом) и
то же значение сохраняется в `ServerLatencyStore`: автоматический выбор обходит такой сервер 10 минут, как после проб.
С Android 0.6.9 (решение владельца 14.11.2026) порядок «проверить, потом переключить»: перед переключением сервер
проверяется один (Relay HTTPS ядра через этот сервер, трафик не двигается, `PreSelectionGate`, не дольше 18 с: мёртвый сервер ядро сообщает через 15 с, как «тайм-аут» или как «сбой»: у Hysteria это сбой QUIC idle timeout, оба исхода считаются отказом). Нет ответа:
ничего не переключается, строка получает «Нет ответа», прежний сервер не тронут. Незавершённая проверка ничего не решает,
выбор идёт по прежнему пути. Повторный выбор того же сервера в течение 2 минут идёт без предпроверки и сразу транзакцией
с длинным бюджетом проверки: один таймаут не должен навсегда закрывать медленно стартующий сервер.

ICMP-пинга серверов нет совсем (решение владельца 15.10.2026): прямой Echo до адреса сервера
мимо туннеля выдавал бы VPN-серверы провайдеру и ТСПУ. Замер задержки — только Relay HTTPS через ядро.
Relay выполняет `HEAD https://www.gstatic.com/generate_204` через конкретный leaf-outbound:
тестовое TCP/TLS/HTTP-соединение создаётся, но selector/urltest selection, history и
активные соединения не изменяются.
Интерфейс различает «Не проверено», running, success, timeout/error, unsupported и
stale; успешное значение устаревает через пять минут или сразу после смены сети.

#### Mass check: values never vanish, repeats are skipped, a silent line stops the round (2026-12-02)

Field report of a tester (Android 0.6.83): "after a mass check of VLESS keys the answer is a stable ~100 ms, after a few
minutes the answer disappears". The archive had no mass check at all (a check needs a connected VPN, none ever connected;
3 starts, 9 candidates, every one refused as "server silent"), so the report was settled from the code and a real run
(`MassCheckRealInstrumentedTest`, `testdata/latency/`). The ~100 ms is honest: the core does a real HTTPS GET through the
outbound (URLTest, unified delay = the second request on a warm connection), not a handshake-only number. Refuted: the
mass check hammering a pool (one server at a time, random 10-20 s gap since patch 0002); "xray started" 120 times (24
outbounds x 5 core starts, one Xray per outbound at every core start, no respawn loop). Confirmed app defects, fixed:

- A failed check replaced the number with a dash and dropped the stored last good value (`latencyDisplay`); Home turned a
  failure older than five minutes into "Не проверено" (`currentVerdict`); saved pings were cut silently to the newest 512 per
  profile. Now: the row keeps the last good number with its age ("не отвечает · ответил 12 мин назад", an old failure is spoken
  in the past tense and neutral), a failure never turns into "not checked" (only a failure older than the current connection is
  superseded, the tunnel proved itself at start), a number older than five minutes shows its age beside the word, the cap is 4096
  and entries without any number go first (`ServerLatencyReducer.bounded`). A failed server does not rank by its old number. Stopping a round (or an interruption by a start) gives back the failure a row had before the round (`Running.failedBefore`) instead of turning it into "not checked".
- `MassCheckPolicy`: a repeat press skips servers MEASURED (answered or silent) less than 10 minutes ago on the same network, so
  it continues with the untested ones; with nothing left it says so and starts no round. Silent servers never stop a round (owner
  2026-12-25: behind a white list almost every server is silent, and the few that work are found only by checking them all). Up to 0.7.20
  8 silent servers in a row ended it, a guess about a limit of requests or a lost network; what keeps the load low is the plan of
  the round itself (random order, staggered starts, one check per host at a time) and the 10-minute skip. Only the person, a network
  change or a connect ends a round early. The same rule on Windows.
- `silenceHint` (server list): at least 3 servers that answered before are silent now and they outnumber the answering ones: the
  list says that this happens behind a white list, without a network or when requests from this address are limited, instead of a
  bare empty list.
- Server-name DNS answers (2026-12-20): the core asks the app's DNS transport for a server name whenever its own 60 s cache lapses, and every
  question for a name of the group goes to a public DoH resolver through the Chromium stack. `DnsAnswerCache` (network-bootstrap) keeps a positive
  answer for 5 minutes (A and AAAA apart, the asker's transaction id put back, emptied by `ServerNameRegistry.replace`); the runtime log says
  «имена серверов: запросов к DoH N, из кэша M» every 100 lookups that reached DoH. Reason: during a 580-server check on the Pixel the Chromium
  network thread used 42 s of CPU (the whole app 156 s); that the DoH requests were the cause is a hypothesis until the log line shows the numbers.
  Numbers of 2026-12-20/21 (0.6.126, 584 servers, 371 s): the runtime log counted about 2000 requests that reached DoH and 450 answered from the cache (the counter ran 100 → 2100 across the check), and `CronetNet` spent 29.5 s of CPU, about 14 ms a request, so the thread is the DoH traffic; nothing else of the app starts Chromium in a VLESS check (`BrowserTransport` serves DoH, subscription fetches and the updater). First guess (0.6.127, wrong): only positive answers were cached, so the AAAA «no such record» answers were asked again; caching them changed nothing (measured 2026-12-21: 2000 questions, 351 cache hits, 29 s of CronetNet, the same as before; the cache never grew past 624 entries). Real cause: `TrustedDohResolver.exchangeRaw` asks the five resolvers (`DEFAULT_SERVERS`) one after another until one answers POSITIVELY (rcode 0 and at least one record). A genuine NODATA (the AAAA or HTTPS question of a server without IPv6, the common case) is not positive, so it went to all five resolvers, `merge` found no NXDOMAIN and returned null, and the core got SERVER_FAILURE (or the system fallback) and could ask again; nothing was cached. One question cost five Chromium HTTPS requests. Since 0.6.128 `RawAnswerPolicy.isFinal` ends the round at the first resolver that gives a genuine NODATA (rcode 0, no answers, SOA in the authority section) for any type but A (an empty A answer is still suspect and the next resolver is asked), the answer is cached and returned to the core as an answer. The runtime log line now ends with «сетевых запросов N», the real count of DoH requests; the proof is that number and the CronetNet CPU after a 584-server check.
- Parallel rounds (owner 2026-12-19 «сделай пинг серверов параллельным», «быстрее», 0.6.120): the core still walks a request
  one server at a time with a 10-20 s gap (patch 0002), so a round of 158 servers took 42 minutes. `LatencyProbeCoordinator`
  now sends ONE-server requests (no gap in the core) with up to 8 in flight (`ParallelProbePlan.IN_FLIGHT`; 0.6.120 ran 4, measured on the Pixel 2026-12-19: about
  1 server per second, 159 NaiveProxy servers in 2 min 20 s, 389 of 580 VLESS in 445 s, a check lasts 3.5-4.5 s), each on its own command client. What remains of «checks must not expose the servers»: random
  order, starts staggered by a random 0.15-0.45 s, never two checks to one host at a time (a subscription repeats an entry under
  many names, and an entry limits connections per source). The 10-minute skip and the silent-streak stop are unchanged; after a
  stop no new check starts and the ones in flight finish. The «Скорость» check (patch 0041, `SpeedCheck`) stays sequential.
Один session-owned coordinator допускает только один отменяемый запуск: Relay идёт
очередью по 10, вложенная группа открывается отдельно. Периодического
ping-loop нет. Внешний IP запрашивается только по нажатию «Показать IP» на карточке «Сеть»
через dual-stack [ipify endpoint](https://www.ipify.org/): ни при подключении, ни при смене
сервера, ни по таймеру. Ошибка запроса не отключает VPN и не запускает retry; адрес
кэшируется в рамках сессии и сбрасывается при переподключении и смене сервера. Значения, 60 точек
графика и URL-test history живут только до остановки текущей сессии.

Состояния: нет профиля, нет выбранных приложений, выключено, проверка, подключение, подключено, переподключение, отключение, ошибка. Переподключение показывает причину и номер попытки, кнопка остаётся «Остановить»: сервис жив и поднимет VPN сам. Ошибка ведёт в «Диагностику».

### Маршрутизация

Пользователь видит не две конкурирующие «маршрутизации», а две карточки:

```text
Область VPN
Только выбранные приложения · YouTube, Discord · 7 >
Блокировать приложения · 0 >

Правило трафика
Россия напрямую · остальное через VPN >
Общая политика · для всех профилей

Итог
выбранные: RU → напрямую, остальное → VPN
остальные приложения: напрямую, вне VPN
destination-блокировка: только для выбранных приложений
полная блокировка приложений: отдельный пустой по умолчанию список
```

Список приложений открывается отдельным полноэкранным picker с поиском. Общие
destination-rules остаются на том же экране; raw-редактор меняет только базовый JSON
активного профиля. При запуске общая политика накладывается в памяти до
`Libbox.CheckConfig()`, а сохранённый профиль не переписывается. Кнопка редактора
называется «Исходный JSON профиля» и рядом явно объясняет эту границу. Выбор другого
профиля при подключённом VPN заменяет текущую сессию новой сессией выбранного
профиля; повторный выбор уже подключённого профиля ничего не перезапускает.

Редактор правила имеет ровно три обычных действия:

- «Через VPN»;
- «Напрямую»;
- «Блокировать».

Глобальные presets:

- Всё через VPN;
- Обход LAN;
- Только выбранные сайты;
- Россия напрямую, остальное через VPN;
- Россия через VPN, остальное напрямую;
- Пользовательский.

Whole-app block не входит в основной MVP: он потребовал бы третьего состояния каждого приложения и `package_name → reject`. Advanced JSON может содержать такие правила под ответственность пользователя.

## Хранение и источник истины

```text
DataStore
├─ тема / канал обновлений / bounded DNS runtime-настройки
├─ сетевая автоматика / не более 32 локальных доверенных SSID
├─ активный профиль
├─ глобальная per-app allowlist и include/exclude mode
└─ routing_policy: preset + bounded destination-rules без credentials

files/profiles/
├─ index.json       — только id, название, source и created/updated timestamps
├─ <id>.json        — настоящий sing-box JSON
└─ <id>.json.bak    — одна предыдущая версия

files/rule-sets/
├─ manifest.json
└─ *.srs            — проверенные встроенные binary rule-set

cache/
└─ временный APK и диагностический экспорт
```

`index.json` содержит только UI/import metadata и не дублирует DNS, outbound или route
rules. `routing_policy` содержит явный GUI-intent, но не копию профиля или исполняемый
JSON; единственной конфигурацией ядра остаётся собранный effective sing-box JSON.

Профиль и index записываются атомарно. Для профиля `AtomicFile` сначала формирует отдельный `<id>.json.atomic`, затем два rename оставляют либо прежний читаемый `<id>.json`, либо новый `<id>.json` и ровно один `<id>.json.bak`. Отдельный staging нужен потому, что служебный suffix `.bak` самого platform `AtomicFile` конфликтовал бы с постоянным пользовательским backup. При запуске незавершённый staging удаляется, а отсутствующий основной файл восстанавливается из backup.

До create/update/restore вызывается native `Libbox.checkConfig()`. Файл и буфер ограничены 4 МБ; файл читается только после ответа системного `OpenDocument`, явного Android `ACTION_VIEW` либо `ACTION_SEND` с одним потоковым URI, буфер — только в обработчике явного нажатия и на main thread для совместимости с API 26. Внешний intent принимает только выданный другим приложением URI и ведёт в тот же preview, без автосохранения и автоподключения. Credentials никогда не копируются в index или DataStore.

Глобальный include allowlist хранится отдельно в DataStore `vpn_scope`. Флаг `initialized` отличает первый запуск от уже созданного списка: установленные popular suggestions, Android-браузеры, обработчики схемы `tg://` и ссылок YouTube выбираются при первой инициализации. Версия suggestions разрешает ровно одну миграцию новой группы известных package: установленные ChatGPT/Claude/Gemini и связанные AI/media/productivity-приложения один раз добавляются к существующему include-списку после обновления. В exclude-режиме они не добавляются к прямому обходу, потому что неотмеченные приложения уже входят в VPN. После миграции ручное снятие не отменяется и приложение не возвращается автоматически. Каталог пакетов читается один раз при создании `AppsViewModel` и вручную при открытии picker; фонового polling и таймера нет. Собственный package приложения отбрасывается при чтении/записи DataStore и скрыт из каталога. Полный список нужен основной per-app функции, обрабатывается только локально и никогда не попадает в сеть, аналитику или диагностику.

Перед будущим `Builder.establish()` единственный `VpnAppScopePreflight` нормализует пользовательский список и отбрасывает отсутствующие/отключённые package до вызова Builder. Они попадают только в bounded diagnostic log и не мешают запуску, если осталось хотя бы одно доступное приложение. Нулевой итоговый список блокирует запуск. Затем preflight добавляет доступные пользовательские package и внутренний package Zapret KVN через `addAllowedApplication()`. Любое исключение Builder для существующего package возвращает блокирующий результат; частично заполненный Builder после ошибки не используется. Внутренний package существует только в effective platform allowlist для health-check и никогда не сохраняется как пользовательский выбор.

JSON редактируется через `kotlinx.serialization.json` как дерево. Неизвестные поля сохраняются. После GUI-изменения могут исчезнуть комментарии и исходные отступы; raw editor показывает это заранее.

Managed presets и основные destination-rules атомарно сохраняются как общая bounded
policy и компилируются в runtime-копию активного JSON. Raw/неизвестные route-поля
остаются только в профиле. Итоговый overlay всегда доступен в redacted-диагностике.

Подписки обновляются только вручную. Нет WorkManager, таймеров или скрытого сетевого refresh.

## Профили, серверы и переключение

Один профиль — один настоящий sing-box base JSON. Proxy-серверы находятся в его
массиве `outbounds`; WireGuard/AmneziaWG 2.0 использует нативный массив sing-box
`endpoints`. Отдельной таблицы серверов, INI runtime-слоя и связанного набора
полноразмерных JSON-шаблонов нет.

Профиль, созданный из одиночной ссылки, всё равно получает managed `selector` с одним сервером. Следующую одиночную ссылку можно сохранить новым профилем либо явно добавить сервером в существующий managed-профиль. Одна подписка по умолчанию создаёт один профиль-группу: несколько server outbounds и один основной selector. В предпросмотре импорта её можно вместо этого разложить по одному профилю на сервер (не более 200): профили создаются только после того, как ядро приняло каждый JSON, имя берётся из имени сервера, а URL и настройки источника сохраняются как одна split-группа вне `profiles/index.json`.

Ручное обновление любого участника split-группы загружает подписку один раз и атомарно согласует все связанные профили. Стабильный credential-free ключ строится из протокола, endpoint и транспорта: сменившиеся UUID, password и obfs обновляют существующий JSON с сохранением его индивидуальных маршрутов; новые endpoint создают профили с `RussiaDirect`, исчезнувшие удаляются после preview. Удалённый пользователем профиль остаётся исключённым и не появляется снова при следующем refresh. Обновление настроек клиента/HWID через любой профиль применяется ко всей группе. У создаваемого приложением selector стабильный tag `zapret-proxy`; managed route и managed DNS ссылаются на него. Tag сервера строится из его имени в ссылке и сохраняет буквы любого алфавита (похожие на секреты строки вырезает `SecretRedactor`), потому что именно он виден пользователю в списке серверов.

Упрощённый фрагмент:

```json
{
  "outbounds": [
    {
      "type": "selector",
      "tag": "zapret-proxy",
      "outbounds": ["server-a", "server-b"],
      "default": "server-a",
      "interrupt_exist_connections": true
    },
    {
      "type": "vless",
      "tag": "server-a",
      "server": "vpn-a.example",
      "server_port": 443,
      "uuid": "<UUID>"
    },
    {
      "type": "vless",
      "tag": "server-b",
      "server": "vpn-b.example",
      "server_port": 443,
      "uuid": "<UUID>"
    }
  ],
  "route": {
    "final": "zapret-proxy"
  }
}
```

GUI получает список групп и текущий выбор из libbox. При работающем VPN переключение вызывает `CommandClient.SelectOutbound("zapret-proxy", serverTag)` без пересоздания TUN/core. `interrupt_exist_connections: true` закрывает только соединения из внутренней `interruptGroup` этого selector. Отдельный route в outbound `direct` в эту группу не входит, а невыбранные UID вообще отсутствуют в TUN; поэтому оба пути не затрагиваются. Это подтверждено [реализацией exact selector](https://github.com/shtorm-7/sing-box-extended/blob/ff11f007ec798136a5de258f947a4f34011a37ea/protocol/group/selector.go#L145-L202) и Android integration-тестом switch без смены TUN.

A switch also stops the dials still in flight through the old server (core patch 0043, 2026-12-17). Field case (owner's phone, 0.6.105): the naive server went silent, the start check failed at 5 s and the fallback switched the selector to a reserve server, but the reserve check failed too. The DNS client lets one exchange per question run (`dns/client.go`, `cacheLock`), and the first `cp.cloudflare.com` exchange was still dialing the silent server. The selector's `interruptGroup` closed OPEN connections only, so that dial ran to its 10 s deadline and the same question asked through the reserve server waited for it. `dialInterruptible` (`protocol/group/switch_dial.go`) runs every selector dial under a context the group's next `Interrupt` cancels, with the same rule as for open connections: internal dials (DNS, probes) always, external ones only with `interrupt_exist_connections`. The error then says «selector switched to another server while this dial was in flight». A successful dial keeps its context, because an outbound may hold it for the connection, and from then on the group tracks the connection. Proof: Go tests `TestSwitchReleases*` (`selector_switch_test.go`, real core on a direct path, real naive key with its server replaced by a silent host, both the embedded stock client and the Windows-style naive helper behind a socks outbound). Before the patch, the question asked after the switch waited 8.5 s. After it, the answer came in 0–10 ms and the old dial ended at the switch. Windows switches the same selector (`TrySwitchAsync`), so the Windows core carries the same patch.

A TCP connect to a server races fresh sockets while it stays silent (core patch 0044, 2026-12-20). Measured by the vpnbot sessions the same day (168 new connections between nodes of two Russian ISPs, ports 443 and 22, both directions): about half of new handshakes die at the joint between the operators, tied to the 4-tuple. The SYN arrives, the server's SYN-ACK leaves and never comes back, and the kernel's SYN retransmits of the same socket (+1 s, +3 s) never recover it, while a new connection right after a failed one succeeds 50% of the time; inside one ISP 12 of 12 connected. This is the field case of 2026-12-20: the first start of a naive server after a profile switch silent for 8 s, then fine 30 s later. `DefaultDialer` (`common/dialer/race.go`) now starts a fresh socket (a new source port) at +1 s and +2.5 s while nothing has connected or answered, all inside the one 5 s connect timeout; the first to connect wins, the others are cancelled or closed. A refusal or an unreachable network is an answer and ends the dial at once, as before. It covers every server dial of the app: sing-box's own outbounds, the Xray instances (they dial through the protected sing-box dialer) and the naive forwarder; the per-interface dialer (the Android platform network strategy) races the same way. The core log says «dial race: socket N connected after X ms, the first was silent» when a later socket won. Switch: `dialer.RaceDelays` (empty = one socket, as upstream). Tests: `race_test.go` and `race_linux_test.go` (real kernel sockets on loopback; a listener with a full accept queue is the silent server, since Linux drops a SYN to it). Proof on a real network (2026-12-20, CT 201's direct uplink, the real sing-box binary built from the series, `direct` outbound, 30 HTTPS requests 1 s apart to `www.gstatic.com`): an nftables rule dropped every SYN-ACK whose local port hashes even (`jhash tcp dport mod 2`), which is the field loss: per flow, so the kernel's retransmits of that socket never recover. Without the patch 13 of 30 connected (43%), every failure at the 5 s timeout. With it 26 of 30 (87%; the model 1 − 0.5³ = 87.5%): 14 at once, 8 by the socket of +1 s, 4 by the socket of +2.5 s, 4 failed at 5 s as before. On a path without loss nothing changes: a server that answers gets one socket (Go test `TestRaceAnsweringServerGetsOneSocket`). Note: Linux `connect()` picks EVEN ephemeral ports first (odd ones are kept for `bind()`), so a parity rule on the local port drops every connection; use a hash.

A failure of a background thread does not end the app (`AppCrashStore`, since 0.7.46, owner 2026-12-30: «исправим архитектурно чтобы такое вообще не могло случаться»). Android ends the process for an exception of any thread, and the VPN lives in the same process. The default handler lets only the main thread do that now: a pool, a thread or a coroutine nobody watches is over, the failure is written to the journal and told as `exception` with the source `background`, no `crash:*`. The case behind it: `SpareNames.race` interrupted the slower name, `LinkedBlockingQueue.put` threw, and 0.7.41-0.7.44 ended on 54-62 % of the devices. Tests: `BackgroundFailureTest`, `SpareNamesTest`, on a real Android with a running VPN `BackgroundFailureInstrumentedTest`. Windows: `Kvn.Services.BackgroundGuard`.

A crash is told by the next start, and that is often the first one after an update. It goes under the version that crashed (`VersionLog` in `:client-reports`, since 0.7.51): one line per installed version with the time of its installation, written only when the version changes. Until then the new version put its own number on it, and on 31.12.2026 the crash repaired in 0.7.46 was counted for 0.7.47, 0.7.49 and 0.7.50, although `LinkedBlockingQueue.offer` cannot throw it (seen in the released APKs: the same line is `put` in 0.7.44). The first start with the log does not know the version before it: only the signature goes, with «before the update» in its text. Tests: `VersionLogTest`, `ErrorWindowTest`.

A failure of the main thread does not end the app either (`MainThreadGuard`, since 0.7.48, the same words of the owner: «и приложение оба не падало никогда»). The messages of the main thread run in a loop of our own inside the system's one, so an exception is caught before Android sees it; a failed coroutine of the main thread comes through `AppCrashStore.onMain`. The state of the window is unknown then, so it is opened anew with a line that says so; the services, the core and the TUN are not touched, and «подключаться при запуске» does not act in the new window. Limits per minute: two new windows, then the window is only closed; more than 20 failures end the process, because then the main thread itself does not work. Failures of a window that is gone or being replaced do not count: Android goes on sending it its end or its show. A separate process for the VPN was not taken: the gate forbids it, and the window and the service share their state. Told as `exception` of the layer `window`, never as `crash:*`. Proof: `BackgroundFailureInstrumentedTest` on Android 8.0, 16 and 17 with a real line (a tap, the drawing, a coroutine, the return and the creation of a window, a window that fails every time): the same process and the same tunnel. Still able to end the app: a failure inside native code or the Go core, too little memory, and a failure before `Application.onCreate` is over.

A VPN that has worked is never switched off by the app itself (`VpnRecoveryPolicy`, `RecoveryCoordinator.workedBefore`, since 0.7.49). Found on 2026-12-31 by the long Tailscale test: the network came back for two seconds and went again, as in a lift or the metro. The start that had begun checked three servers for a minute without a network, ended with `VPN-200`, and since only `NET-101` meant «wait for a network», that was a final error: the VPN and the Tailscale node stayed off with the network back, which fits the owner's phone on 2026-12-29. The rules now: without a physical network every failure waits for one, without a limit; on a network a VPN that worked is tried again after 4 s, 8 s … 5 minutes, and any change of the network ends the pause; a damaged profile (`CFG-*`) and a missing permission (`VPN-101`) are final; the first start of the person that never worked still ends with an error after 3 tries. A start runs only while there is a network (`whileThereIsANetwork`, 3 s of grace for a change from Wi-Fi to mobile data), so no server is blamed or replaced for a missing network. No new timer: the pause is the one `RecoveryCoordinator` had. Tests: `VpnRecoveryPolicyTest`, `WhileNetworkTest`, `TailscaleLiveInstrumentedTest#theNodeComesBackByItself`. Windows: `ConnectionSupervisor.KeepTrying`.

WebSocket lines of our service send the first bytes of a program inside the request that opens the line (`WsEarlyData`, since 0.7.43, owner 2026-12-29: «ws нужен людям в плохих регионах… его надо ускорить»). It is Xray's own `?ed=2560` in the path, so a new connection needs one round trip less: 14 live entries through the whole Windows program, 2026-12-30: 570-948 ms before, 434-677 ms after, no request lost either way. A foreign line is not touched, its server may answer 404. The price: Xray then dials when the bytes of the program are already taken and cannot repeat a dial that failed, so the outbounds of these lines get `connect_timeout` 7.5 s and the race above goes on with sockets at 4 s and 5.5 s (core patch 0075; Xray gives the start of a WebSocket line 8 s in all). A dial of 5 s keeps its two later sockets. `WsEarlyData.ENABLED = false` turns it off. Windows does the same (`Kvn.Runtime.WsEarlyData`, `dial-race-longer.patch`).

A server that stops answering is held (core patch 0045, 2026-12-22, owner: «программа в любом случае при таких ошибках должна писать, что не работает VPN, а не сыпать бесконечно и ждать, когда сервер восстановится»). `Selector.HoldFor(duration)` (`protocol/group/selector_hold.go`) makes the selector refuse new TCP and UDP at once instead of dialling the silent server. The hold runs out by itself (a wall-clock window, no timer in the core), a choice of a server ends it, and the relay probe by tag goes past it, so the check is a real request through the server's own outbound. The app (`ServerSwitchCoordinator.holdAndWait`) holds 90 s and prolongs it after every failed check. The moments of the checks and what is told come from the pure module `:outage` (10, 20, 40, then every 60 s; told once), held to `shared/outage-cases.json` together with the Windows `Kvn.Outage`. Checks run only while the screen is on (I6-03); with the screen off the hold lapses and the programs' own requests find out. A dead Hysteria server without a candidate no longer ends the VPN. Repeated lines of one kind are folded by `RepeatFold` on the log writer's thread. Go tests with `-race`: `selector_hold_test.go`. Proven on Android 16 (emulator, a real VLESS server whose way is cut and given back, `SilentServerInstrumentedTest` with `scripts/silent-server-relay.py`): 12 dials before the hold, 1 in the next 45 s of it, back 20 s after the server, the same session. The silence was told 68 s after the cut: that is the pace of the stall detector, not of the hold.

How soon the silence is noticed (2026-12-22, `StallDetector`): three 5 s windows with something sent and nothing received. Programs retry in waves, and until 0.7.0 one empty window between two waves restarted the count, so did a window at whose end the programs had already closed their connections, and a sample that came after 4999 ms doubled the window: a server silent from the first second was told after 137 s. An empty window now only pauses the count (three in a row drop it), the open connections do not matter and the window has a slack of 250 ms. The recorded traffic of two such runs is the fixture `real_silent_server_traffic.tsv`. A server that takes the connection and stays silent inside the handshake shows no sent byte at all (the core counts a program's bytes after the outbound is up), so a window without an answer in which the open proxy connections grew by three or more counts as well, and so do the next ones while those connections hang. Found by `PcDiesInSessionInstrumentedTest` (emulator, the real share of Zapret KVN for Windows cut under a working session): 90 hanging connections in two minutes and no alarm; with the rule the ordinary subscription took over by itself 38 s after the computer died.

Programs that only wait (core patch 0063 and `SilentLine` of `:outage`, 2026-12-27). Two field cases of one NaiveProxy line half an hour apart (owner's phone, 0.7.35), both missed by the windows above. (1) 4 MB/s, then not a byte for any address: the browser had sent its requests once and waited, so nothing went up either, and a window without upload reads as «nobody waits», however long it lasts. (2) An old download went on slowly and every new connection sent its greeting and got nothing. `SilentLine` reads the snapshot of the connections that is taken anyway every 1.5-4 s: three connections (or two sites) without a first byte for 5 s while not a byte came for anybody; or four new connections to two sites or more without a first byte while no connection opened since the first of them was answered. A connection that was answered before and waits (a push channel) counts in neither. Replayed on 166 hours of real journals: 196 alarms of the first kind (1.2 an hour; in 52 the line came back within 6 s), 92 of the second (0.6 an hour, 36 of them while data flowed). An answer that comes later than 5 s cannot be told from those journals (they keep only the final counts), so an alarm has to be harmless: it starts ONE check, and before it the core gives a NaiveProxy server a new connection (`Outbound.FreshConnection`), because the stock client puts every request into one HTTP/2 session and only the forwarder can force another. The new connection is opened first; a server that does not accept it changes nothing. Case 1: connections without a byte for 5 s are closed and the client gets the new one. Case 2: a second client is started for the new requests and the first one finishes its downloads (it goes after 30 s without data, 10 minutes at most, one at a time); the unanswered connections are reset so that their programs ask again. If the check still fails, the ordinary failover follows, and in case 2 the open connections live on (0054). Real client, key and server (`fresh_test.go`, `-race`): the next request is answered 2 s after the call, a download with a call after every half megabyte is not cut, a download beside a second client ends whole. Other protocols have no such call: only their check and failover come sooner. The pause between two alarms is one minute for all signs (it was five: a false alarm hid a real silence). Windows asks the line by itself every 10 s and never had case 1; it replaces the stuck connection by restarting the relay.

An alarm is not a verdict (`LineVerdict` of `:outage`, 2026-12-28). In 0.7.36 and 0.7.37 the early alarm brought the verdict forward as well: 5 s of silence and one failed check of 8-12 s were enough to leave the line and to report it, where the older signs took 15 s and the check. The reports showed it (devices with a broken running connection: 35 % on 0.7.36 against 25-27 % on 0.7.34 and 0.7.35), and so did the journals: of 206 alarms in 166 hours the data came back by itself within 12 s in 110 and 12-30 s later in 43. The check also never looked whether data came through the line meanwhile. Now a failed check is judged with the samples of the traffic: 8 KB and more in whole windows since the check began prove the line, whatever the check says (for every sign and for the complaints of the core too; the next sign is looked at 10 s later, not after a minute, because a slow download can live for 20 s on what was on its way); after an early alarm the line is checked again after the next sample of the traffic (no timer of its own), at least twice, until it has been silent for 25 s. The last check is always a fresh one: on the emulator a line that came back after 18 s was left on the word of a check that had begun before. The alarm «nothing new is answered beside an old download» is no exception to patience but to the proof: old bytes say nothing about new requests, so there only a connection opened after the alarm that got an answer proves the line; after 25 s without one and two or more failed checks it is left, and its open connections end where they began (0054). What stays early is the remedy: the new connection of a NaiveProxy line. Without fresh samples (screen off) the check decides alone, as before. The check itself goes to cp.cloudflare.com and then connectivitycheck.gstatic.com, never to an address of the service. Held to pieces of real journals (`line_verdict_cases.json`) and to two real servers on the emulator (`LineVerdictLiveInstrumentedTest`: 0.7.37 left a working server after a pause of 21 s and after 17 s without a new answer). Windows has judged a line with traffic as alive since long before; its alarm of 1.0.29 acts for NaiveProxy only and changes no verdict.

A naive server that accepts a connection and never answers no longer opens the gate (core patch 0046, 2026-12-22). The naive forwarder lets one dial go first and holds the rest until it is known whether the server answers; until 0.7.0 that was decided by the TCP connect, so a server that accepts and then hangs up, or says nothing, received every waiting connection at once. The gate now opens on the first BYTE from the server (8 s `answerWait`), and failed single dials are spaced by a growing pause (0, 250 ms, … 4 s). Measured with the stock naive client in 20 s against a server that hangs up: 803 connections with the connect rule, 301 one at a time without the pause, 9 now.

Problems the app wrote to its journal are sent as signatures (contract v2, `app_error` schema 2; on since the intake went live on 2026-12-22, property `zapret.kvn.app_error_v2=0` turns it off; a request is gzip and stays under 8 KB compressed, because the filter freezes a connection after about 16 KB). `ErrorSignatures` in `:client-reports` turns a WARN/ERROR line into a shape without addresses, names and numbers, `ErrorCollector` counts the shapes in memory and `ClientReporter` sends the groups of a 15-minute window. There is no timer: a window that is over is closed by the next problem or the next report, an open one by the end of the VPN session; when the app leaves the screen the window is only saved to disk. `problemOf` drops the lines about single connections and the start reminders of Xray (96 % of 140 127 WARN/ERROR lines of a real phone journal). The automatic diagnostics (a crash, a dead core, repeated failures) carry the compacted journal of that run (`JournalCompactor`, at most 1.25 MB, once in 6 h per trigger, 8 a day). The report names the routing in kinds and counts (`RoutingFacts`).

A line that does not connect from this device carries a red mark (owner 2026-12-22). The rule is `LineMarks` in `:outage`, the same code and the same cases as `Kvn.Outage.LineMarks` on Windows: a failed connection weighs 2, a check without an answer 1, the mark stands at 2. A failure counts only when something else proved within two minutes that the internet works (another server, or the report's control request past the VPN: `ClientReporter.onInternetProven`), otherwise it waits. The first success takes the mark off, another network (or a restart of the device) forgets all of them, and a mark lives at most 24 h. `ServerLatencyStore` owns the marks and writes them beside the pings; `PersistedServerLatency.markedAtEpochMillis` feeds the list («не подключается») and `hint()`, so failover, Smart and the start fallback skip a marked line, while the person can still pick it. A service slot's failure is a check, not a connection. Reports are not affected. Proven by `SilentServerInstrumentedTest` on Android 16: marked while the real server is cut, cleared when it is back, in the same session.

«Раздать VPN этого телефона» (owner 2026-12-21; since 2026-12-24 opened from the page «Устройства», the one place for everything between devices): the person picks the kind of device, reads the steps for it, copies the fields or shows the QR code, and sees who came. The words and the obstacles are the pure `SharePresenter` in `:feature:settings` (the twin of `ShareGuide` on Windows). There are two inbounds on the home address, both sing-box `mixed`: `lan-share-in` always asks for the login, `lan-open-in` on the next port asks for none and exists only while «Без пароля в домашней сети» is on. They are two ports because a SOCKS5 client that comes with a login cannot agree with a port that asks for none. The open port has a guard rule that stands first in the route (`openShareGuardRule`, a logical "and": `invert` on a plain rule would turn over its inbound condition too) and refuses every source that is not private. `HomeNetworkAddress` picks the address by the kind of the interface: an operator gives a phone a private 10.x address too, so mobile data is never taken, and the open port needs an interface known to be Wi-Fi, a cable, USB, Bluetooth or the phone's own hotspot. Who is connected comes from core patch 0047 (`CommandServer.InboundDevices(tag)`: addresses, live connections, last seen, bytes; no destinations): a direct question when the page opens or «Проверить» is pressed, no subscription and no timer. Proven by `LanShareLiveInstrumentedTest` on Android 16 with a real VLESS server: 407 without the login, 204 with it, 204 on the open port, the client named by the core.

«Устройства» (owner 2026-12-22, `DEVICE_LINK.md`): the phone and a PC with Zapret KVN control each other in the home network. The channel is the module `:device-link` (JDK only, the same cases as `Kvn.Link` of Windows), the commands are `link/DeviceLinkController`, the screen is `DevicesScreen` in `:feature:settings`. The phone has no open TCP port and no timer: it calls the PC when the VPN comes up, the app is opened, the network changes or a packet of the PC is heard. Its sockets stand outside our VPN, and the ones that are open when the VPN starts are taken out before the tunnel (`SocketGuard.onAttach`). Since 2026-12-24 the settings and Home have one line for it, one pairing gives both the control and the internet through the PC (offered after the pairing, never switched on by itself), and every scanner of the app takes every code: `ImportController.deviceCode` hands an invitation and a Wi-Fi code to `DeviceLinkController.takeCode`, which opens the page; everything else goes to the import. «Всегда доступен» (`DeviceLinkService`) is off by default. No core takes part.

Mass-check CPU (2026-12-20, owner's phone, 584 VLESS servers, 0.6.125, thread CPU deltas over 408 s: 222 s in total; main thread 50.7 s, CronetNet 29.7 s, DefaultDispatcher 17.4 s, runtime-log-writer 10.0 s). Three changes, measured on the same phone log: (1) `SecretRedactor.redactInline`, which runs on the log writer thread for every line, skips the passes whose required literal is absent (`://`, `-----BEGIN`, a key-name fragment, `bearer`, a 36-character line with `-`): the output is identical on all 717 750 real lines of the phone log (`SecretRedactorGateTest`, `KVN_REAL_LOG_DIR`), the cost on 200 000 lines fell from 2 785 ms to 166 ms; (2) `LogNoiseFilter.Default` keeps the first of each Xray «feature … is deprecated» warning and counts the repeats as filtered (every one-server probe starts its own Xray: 830 of 10 766 lines in eight minutes); (3) the results of a run are published to the screen every `ParallelProbePlan.publishWindowMillis(total)` = 4 ms per server, 200 ms to 2 s (584 servers: every 2 s instead of about every result), because each publish copies the 584-row group and rebuilds and recomposes the list. Measured again on the same phone with 0.6.126 (584 VLESS servers, 371 s, 390 of 584 fast): 161 s of CPU in total (0.43 core against 0.54 before), main thread 50.7 s → 14.9 s, runtime-log-writer 10.0 s → 1.5 s, DefaultDispatcher 17.4 s → 12.7 s; CronetNet is unchanged at 29.5 s and the Xray probe threads (about 100 s together) are the remaining bulk, so the next lever is the probe itself, not the app.

Без запущенного ядра список серверов берётся из сохранённого JSON: `ProfileServerCatalog`
собирает selector-группы и описания outbounds, поэтому карточка профиля и главный экран
показывают «Серверов: N · выбран: tag» и открывают тот же выбор сервера, что и при
подключённом VPN. Выключенный VPN меняет только `selector.default` в профиле через
`ProfileStore.update()` (с `CheckConfig()` внутри) и ничего не запускает; подключённый VPN
идёт прежним путём через libbox. Отдельного хранилища выбора нет ни в одном из режимов.

Выбор сохраняется атомарным изменением `selector.default` в самом JSON после
`CheckConfig()`; отдельного DataStore для выбранного сервера нет. Ядро при этом ведёт
собственный `cache.db`, и его запись приходится нейтрализовать явно: `needCacheFile`
включается уже от одного `PlatformLogWriter`, то есть на Android всегда, а
[`Selector.outboundSelect`](https://github.com/shtorm-7/sing-box-extended/blob/ff11f007ec798136a5de258f947a4f34011a37ea/protocol/group/selector.go#L268-L291)
читает `cache.db` раньше `default` и полностью его игнорирует при попадании. Кэш общий
для всего приложения и ключуется тегом группы, а `zapret-proxy` одинаков у всех
управляемых профилей, поэтому застрявшая запись переживала и выбор сервера при
остановленном ядре, и смену профиля: пользователь видел один сервер, а трафик шёл через
другой. Поэтому сразу после старта ядра, до проверки DNS/HTTPS,
`SelectorCacheReconciliation` навязывает каждой группе сервер из JSON —
`default`, а при его отсутствии первый член группы, то есть ровно то, что ядро выбрало бы
без кэша. Вызов идемпотентен: совпадающий выбор ядро не переписывает и соединения не рвёт.
Если runtime-переключение не удалось, выполняется один контролируемый
restart уже с проверенным JSON. Переключение целого профиля всегда делает restart,
потому что у профиля могут отличаться transport, DNS, расширенные raw-routes и
TUN-настройки; общая GUI-policy при этом сохраняется.

Raw JSON не нормализуется скрыто. В режиме «Из JSON» GUI показывает существующие
selector-группы как есть. Общая routing-policy и rootless overlay из
[VPN Hiding ADR](VPN_HIDING_ARCHITECTURE.md) являются явно показанными
runtime-исключениями: policy компилирует destination-rules, а hardening удаляет
локальные control endpoints и блокирует non-TUN inbound. Сохранённый JSON не меняется,
effective-результат отражается в диагностике.

Полные JSON-шаблоны не являются долгоживущими данными. `ManagedProfileFactory` только
один раз собирает начальный JSON из маленького base builder, protocol outbound builder
и selector builder; после сохранения он становится источником истины для transport,
outbounds и расширенных raw-полей, а общая destination-policy остаётся отдельным
bounded intent. При ручном обновлении подписки выбранный server tag сохраняется, если
он всё ещё существует; иначе выбирается первый доступный сервер и показывается
уведомление.

Профили с credentials находятся только в app-private storage; Android Auto Backup для них выключен. Экспорт диагностики всегда redacted.

## Приложения

Режим по умолчанию — include:

- пользователь выбирает приложения, которые должны войти в VPN;
- Zapret KVN добавляет собственный package внутренне для health-check и служебных операций через VPN;
- пустой итоговый список запрещает запуск;
- исчезнувший/отключённый package пропускается с записью в bounded diagnostic log; запуск блокируется, только если доступных выбранных приложений не осталось;
- Builder-ошибка существующего package отменяет запуск целиком;
- остальные приложения идут напрямую.

Advanced exclude-mode поддерживается, потому что он был выбран в требованиях, но не является default. Пустой exclude-list всегда блокирует запуск: иначе весь телефон неожиданно войдёт в VPN.

В APK хранится небольшой список подсказок: Instagram, YouTube и YouTube Music (официальные, ReVanced, ReVanced Extended, Vanced и Morphe), Telegram Stable/Beta/Direct, Telegram X, ZaStoGram, распространённые Telegram-форки, WhatsApp, Discord, Signal, ChatGPT, Claude, Gemini, Perplexity, Copilot, DeepSeek, Grok, Suno, Spotify, Notion и известные браузеры, включая Chromium/Ultimatum; TikTok исключён. Дополнительно при первой инициализации Android сообщает все установленные обработчики `CATEGORY_APP_BROWSER`, браузерных HTTPS-ссылок, схемы `tg://` и ссылок `youtube.com`/`youtu.be`/`vnd.youtube`, поэтому неизвестный заранее браузер, Telegram- или YouTube-клиент тоже выбирается. Произвольные неизвестные приложения автоматически не добавляются. Системные скрыты до нажатия «Показать системные».

После импорта профиль сохраняется без автоматического подключения. Диалог «Выбрать приложения» показывается только при инициализированной allowlist с нулём выбранных package. Снятие выбора с одного приложения при наличии остальных окно не вызывает. Исчезнувший или отключённый package пропускается с bounded diagnostic warning; запуск блокируется только тогда, когда доступных выбранных приложений не осталось. Если хотя бы одно приложение выбрано, импорт завершается обычным snackbar без лишнего окна. После очистки defaults скрыто не восстанавливаются.

## Routing и rule-set

- Legacy `geoip`/`geosite` не генерируются: в sing-box 1.13 они удалены.
- Используются domain/IP `route.rule_set`.
- Встроенные presets зависят только от локальных `.srs`, входящих в APK.
- Нет managed remote rule-set, отдельного updater или `experimental.cache_file`.
- `.srs` обновляются только вместе с APK и проверяются SHA-256.
- Rule-set содержит совпадения, но не выбирает outbound: действие и порядок
  компилируются в effective JSON из общей политики.
- Пользовательские inline/local/remote rule-set разрешены только как явный JSON-сценарий.

Domain block создаёт DNS `reject` и route `reject`. IP block создаёт только route `reject`. Глобальный sniff ради блокировки не включается. Встроенный DoH приложения может скрыть domain-only блокировку; полноценный firewall/ad blocker не обещается.

Полная блокировка приложения — отдельная политика DataStore, а не правило профиля.
В include-режиме её пакеты добавляются к Android TUN boundary, в exclude-режиме не
могут одновременно быть direct-исключениями. Runtime-копия ставит для них первые
DNS/route `package_name → reject`; сохранённый JSON не изменяется.

## DNS

Режимы GUI:

- **Автоматически** — выбранный DNS профиля; при подтверждённой DNS-ошибке чистая попытка с DNS узла через proxy, затем последний резерв — DNS Android с предупреждением;
- **DNS Android** — системная DNS/Private DNS политика;
- **DNS узла через VPN** — стандартный DNS выбранных приложений уходит на 53 через proxy, где его забирает resolver узла;
- **Из JSON** — существующая DNS-секция не переписывается; если секции/серверов нет, runtime-копия получает один local DNS Android, `hijack-dns` и `default_domain_resolver`, а сохранённый JSON остаётся прежним.

FakeIP выключен. Системные настройки Android приложение не меняет и Private DNS не обходит.

При strict Private DNS Auto не падает, а сужает цепочку кандидатов до «DNS Android» с предупреждением в логе — системный DoT уважается, пользователь ничего не настраивает. Secure при strict не запускается (`DNS-110`): он явно обещает собственный резолвер, а системный DoT обошёл бы port-53 hijack и reverse mapping. Явные режимы не получают скрытого fallback. Полная политика, bootstrap cache и fail-close описаны в DNS ADR.

### IPv6 to the VPN server first (owner decision 2026-11-22)

A server's IPv4 address is often blocked by address while its IPv6 address still works (owner's measurement 2026-11-21: IPv4 of the node silent, IPv6 answering ping). With the setting «IPv6 к серверу первым» (Дополнительно, on by default) and a native global IPv6 address plus an IPv6 default route on the underlying network (`LinkProperties`, no network probe), `RuntimeConfigBuilder` gives every outbound that dials its own server a `domain_resolver` with `strategy: prefer_ipv6` (`config/ServerIpv6First.kt`). The native cores then do the rest behind the sing-box gasket:

- TCP (Xray VLESS/VMess/Trojan through the protected dialer, sing-box Shadowsocks and others): sing-box `DialParallel` starts IPv6, IPv4 follows after 300 ms or at once when IPv6 fails. Core patch `0020-ipv6-first-family-memory` adds `common/familymemory`: per server name, the family that last worked starts first, so a dead IPv6 path does not cost the delay on every connection; the memory is cleared on a network change (`NetworkManager.ResetNetwork`) and after 30 minutes.
- Hysteria2: the official client reconnects by itself; the wrapper reports each connect (connected = success, a new connect without one = failure), so the next connect opens on the other family.
- Other UDP (TUIC, Shadowsocks UDP relay, Xray UDP transports): one socket with no way back, so IPv4 stays first until IPv6 has worked for that name.
- WireGuard/AWG without a way to the server (core patch `0064-wireguard-handshake-without-a-network.patch`, 2026-12-27; with no network at all the endpoint is paused and nothing is sent): when the dial fails the bind has no socket, and the next handshake «closed» that absent socket: a nil call, the core and the whole process ended. Our own fault of patch 0057, in the field from 0.7.22 to 0.7.36 (15 installs of 572 in 27 h, always `dropConn < sendCore`). Closing nothing is allowed now; the handshake leaves as soon as a network is there.
- WireGuard/AWG, the first handshake (core patch `0057-wireguard-fresh-port-until-answered.patch`, `transport/wireguard/fresh_port.go`, 2026-12-25): until the server has answered once, the bind may send the kept handshake again from a new local port: at once after an ICMP «port unreachable» (up to 8 ports), once after 2.5 s of silence, and every new handshake of the engine leaves from a new port. A flow (our port and the server's address) can be dead as a whole. Measured with the real Cloudflare WARP on ports 500 and 2408, 20 starts each: 4 of 20 took 5.2-5.7 s before (the engine's own retry, by luck from another port), 0 of 20 after, all 0.05-0.17 s. Refuted on the way: keeping the refused socket (as AmneziaWG does) is worse, a refused port is never answered. After the first answer nothing changes; a fixed `listen_port` and the IPv6/IPv4 race are left alone. Runtime log line: «wireguard handshake again from a new port». Windows needs none of it: the Amnezia helper and the WARP hop use unconnected sockets.
- A WireGuard config that carries junk packets or I1-I5 of its own keeps them under the common «Маскировка» (`MaskingApplier.keepsOwn`, Windows `Apply.KeepsOwn`); a set chosen for exactly this server wins.
- WireGuard/AWG endpoint with one peer by name (`ServerIpv6First.applyEndpoints` gives its resolver `prefer_ipv6`): core patch 0021 (`transport/wireguard/family_race.go`) sends the first handshake to the server's IPv6 and IPv4 address at once from one dual-stack protected socket. The server answers one copy (the second has the same TAI64N timestamp and is a replay for it), and the bind keeps the family that answered for the session; the engine keeps its configured address because roaming is off, so the bind redirects sends. Unanswered retries alternate families, starting with the one `common/familymemory` remembers, so a family that loses only the replies cannot win every time. Several peers, an IP literal, `listen_port` or one family only: unchanged (one address, as before). No added delay: unlike a handshake timeout, the losing family costs only the duplicate first packets.

The session log line «настройки сессии» shows `serverIpv6First` with the setting and the network's IPv6. The app can only use IPv6 when the link names a host with an AAAA record (or an IPv6 literal) and the server listens on IPv6.

Family shown on Home (2026-11-29): the server card says «к серверу по IPv6» or «к серверу по IPv4». Core patch `0036-family-memory-readout` adds `Libbox.serverFamily(name)` (6, 4 or 0) on top of the same `common/familymemory`, read-only, no timer or storage in the core. `ServerFamilyReadout` asks for the selected server's name (`ServerNameRegistry.selectedHost`) when Home sees a new server, a new connection or another 16 MB of download (`familyReadBucket`), never by a timer (I6-03); names are matched without case and root dot in the memory. 0 is shown as nothing: the memory is filled only for outbounds with the `prefer_ipv6` resolver (setting on and IPv6 on the network), so a phone without IPv6 shows no line and behaves exactly as before; the memory only knows names the core races itself (TCP, WireGuard, Hysteria2 with reports); a UDP socket opened once and the WARP hop leave it empty, and it is never drawn as IPv4. Windows draws the same line from the OS TCP table.

### Start skips a server that just failed its probe (owner decision 2026-11-28, speed-up (c))

A start whose selected server is dead used to pay the whole startup check before the fallback began: the HTTPS probe plus three UDP/TCP DNS rounds of 2.5 s, 16-18 s in the field (7 of 18 servers of the test person's real profile were dead on 2026-11-28). The persisted probe results already know it: `ServerLatencyStore` keeps a failed probe for `FAILOVER_FAILURE_TTL_MILLIS` (10 min), and `PathSupervisor.rank` already hides such servers from the candidates. `SessionStarter.verifyKnownDeadFirst` runs first in `verifyWithFallback`: when the selected server's hint is `failed` it goes straight to the same `fallbackTo(candidates)` (at most `MAX_CANDIDATES_PER_START`, same budget, same selector switch, same core), without the full check of the dead server. If no candidate passes, the normal check of the selected server runs (the probe may be stale), so the change can only save time. It is not used after a WARP hop acted in the attempt (`hopActedInAttempt`).

- Switch: `StartupFallbackPolicy.SKIP_KNOWN_DEAD_AT_START` (false restores the old order). Log stage `known_dead_skip`, then the usual `server_fallback`.
- Proof on real data (emulator, the real test person's servers, real startup check, a fresh [dead, alive] profile per arm, `KnownDeadStartInstrumentedTest`): no probe record 20.95 s to connected (HTTPS 15.1 s, three DNS rounds, then fallback), the dead server recorded as failed 2.46 s. One pair and one run per arm: the size of the gain is not a distribution.
- Windows has no such start-time check (its dead-server handling is auto-switch after failed pings), so there is nothing to port.

## WARP as the entry hop to our server (owner decision 2026-11-25)

Device -> WARP -> our server -> internet. The provider sees only Cloudflare, never the server address. This is Hiddify's "Proxy unblocker" scheme, improved. Setting "Вход через Cloudflare WARP" (Advanced), off by default.

- Everything stays inside sing-box (the gasket): WARP is the core's `warp` endpoint. It wraps a WireGuard endpoint, which since patch 0005 runs on the official Amnezia engine. Patch 0022 gives it the tunnel `mtu` (1280..1420) and `profile.cache_path`: a private 0600 file holding the Cloudflare account, so a restart reuses it instead of registering a new device. It is independent of `experimental.cache_file`, which would also restore selector choices and fight the app's own selection.
- Build: `WarpEntryHop` (a pure pass after masking and IPv6-first) sets `detour` to this endpoint on every server that dials its own address (an outbound with `server` or `uri`, a WireGuard/AWG endpoint). A server that already has another `detour` is not touched. The server name is resolved by `zapret-android-dns` outside WARP: otherwise the name goes to the core's DNS whose last rule runs through the very servers waiting for the address. With no server to enter through, the endpoint is not added and no account is registered.
- Owner rule: WARP is an ENTRY only, never an exit and never a server to pick. Its tag may appear only as a server's `detour`; `WarpEntryHop.violations` checks the finished config and refuses to start on any other use (selector member, route rule, `route.final`). Direct traffic ("Russia direct") never enters WARP.
- MTU 1330: Hysteria2 sends datagrams with 1252 bytes of payload, which is a 1300 byte packet over IPv6 and does not fit in 1280. This is packet arithmetic; the effect inside the WARP tunnel is not measured yet.
- Registration: the endpoint registers its Cloudflare account with a plain Go HTTP client, which on Android has no DNS and no protected socket (found on the emulator 2026-11-25: the account file never appeared). The hop therefore gets `profile.detour` to its own direct outbound `kvn-warp-api` (`domain_resolver` = `zapret-android-dns` in managed DNS modes), which registers through a protected socket outside the tunnel and the hop. `WarpEntryHopInstrumentedTest` starts the real libbox with the hop on and waits for the account file.
- Stalled starts: with the same account roughly one start in four never got a handshake answer (host, emulator and Windows VM alike), whatever the address or port, and a stalled socket stayed stalled. Core patch 0023 (`protocol/warp/recovery.go`) probes the started tunnel once with a 4 s TCP connection to a Cloudflare address and, if it does not open, rebuilds the endpoint (a fresh source port) with the next candidate: the account's v4 on its first port, on its second port, on the first again, then a fixed address of the same block (`162.159.192.1`). All candidates are literal IPs, so no attempt needs DNS (a host-name candidate failed on Android: no resolver in a raw profile, `connection refused` on the read). At most 4 attempts, then the endpoint is kept as it is; nothing runs afterwards. An explicit `address` in the options is never rotated. Measured on the host: 6 of 10 starts answered without it, 19 of 20 with it (recovered starts took 3 to 4 s).
- App-side registration (owner decision 2026-11-25): a provider may reset the core's one request to the Cloudflare API (field report on Windows: `wsarecv: An existing connection was forcibly closed by the remote host`), and without an account the hop never starts. `WarpAccountRegistration` registers the account before the config is built (`SessionStarter`, only with the hop on) and writes the file the core reads (`profile.cache_path`), so the core never calls the API. Routes: the plain request, the same with the TLS ClientHello cut into two TCP segments inside the server name (`SSLEngine`, the first flight split), and both for every other address of the API host. X25519 is implemented per RFC 7748 (no XDH below API 33), checked against the RFC vectors. Verified against the real API from the JVM (both routes, `KVN_REAL_NETWORK=1`); the file format and the loader are the same core patch as on Windows. The connect report reads `WarpHopFacts.current()` (enabled, the registration probe `{result, ms}` in the report contract's vocabulary; absent when the account file already existed; retries and tunnel come from the core's own lines about the hop in the first 30 core seconds, `WarpHopFacts.noteCoreLines`: unanswered handshakes counted, `tunnel` answered with the core's clock time or timeout after four unanswered ones, empty until the core said either). Not built yet: the last resort of the Windows app (register through the running VPN once); if every route fails the line `вход через WARP: аккаунт не зарегистрирован (...)` is logged and the core tries its own registration as before.
- No naked WireGuard (owner request 2026-11-26): the hop endpoint carries client-side Amnezia noise, `WarpEntryHop.NOISE`: three junk datagrams and an I1 packet shaped like a DNS query to a Russian domain (same chain as the WireGuard masking, `DnsSignature.chain("yandex.ru")`, cross-checked by a test). Only the initiator sends them, so Cloudflare's plain WireGuard server ignores them (real WARP answered the handshake with it, checked on win10). The handshake packet itself is still WireGuard, so where WireGuard is cut the hop falls back to MASQUE (core patch 0026, owner 2026-11-26 after the mobile-data diagnostic, below).
- MASQUE as the way in where WireGuard is cut (core patch `0026-warp-masque-fallback.patch`, Windows `warp-entry-masque.patch`, the same code): the 0.6.57 mobile-data diagnostic showed a WireGuard tunnel that answered the first handshake and the probe connection and then went silent (every later handshake unanswered, VPN-200 after 58 s): the carrier lets the first packets through and drops the flow. The `warp` endpoint now carries two more candidates after the account's own WireGuard address and its second port: Cloudflare's MASQUE tunnel over QUIC (UDP 443) and over HTTP/2 (TCP 443). The core registers a second account for it (`<cache_path>.masque`, 0600) once. The candidate that answers is remembered (`.edge`, 12 hours). A running tunnel is replaced when connections through it stop completing: a dial that waits longer than 6 s counts as failed (the caller usually gives up with `canceled`, which says nothing), two failures in a row on a tunnel that carried nothing for 30 s start the rotation, the transport that just failed goes last, and a network change forgets what the old network taught. Event-driven, no polling timer; `no_masque` keeps WireGuard only. Verified on the host against the real Cloudflare with the packets dropped silently by `tc` and by `nft` (`ct packets` > 8): WireGuard blocked, MASQUE over QUIC at 8 s; WireGuard and QUIC blocked, MASQUE over HTTP/2 at 13 s; WireGuard dying after the handshake, rotation to MASQUE; `warp=on` on Cloudflare's trace page every time. NOT proven: that the owner's carrier lets MASQUE through; the next diagnostic shows it. Field diagnostic of 0.6.62 (mobile data, the owner's carrier): the same silence after the first handshake, and two defects of mine. (1) The start probe set `lastSuccess`, so the 30 s quiet period protected the dead tunnel and the rotation started at 37 s: core patch 0027 leaves `lastSuccess` zero until a real connection succeeded. (2) The core's own MASQUE registration (one request, its own route) was cancelled by the 7 s probe on that network: the app now registers the MASQUE account itself over the routes of the WireGuard registration, the cut ClientHello included (`WarpMasqueAccount`, `<account>.masque`, the format of `protocol/masque/account_file.go`, started beside the connect when the WireGuard account is ready), and an account still missing gets a 20 s probe (0027). The key layout (121-byte SEC1 private key, SPKI public key) is checked by the real OpenSSL in `WarpMasqueAccountTest`, the real API registration by the same test with `KVN_REAL_WARP=1`, and the file the app wrote was accepted by the real core on the host with WireGuard and QUIC dropped (`warp=on` over HTTP/2, no registration by the core). Field diagnostic of 0.6.63 (mobile data): the app's own registration of the MASQUE account failed too, on all 16 routes (every direct address of the API host, plain and with the cut ClientHello, 25 s): that carrier blocks the API by its TLS name, and a decoy name does not help there (the API answers 403 to a name that is not its own, checked against the real API). So the account has to be registered once on a network that lets the API through (any Wi-Fi: the app does it at the next connect with the hop on, beside the connect) or through a server. The tunnel itself is another matter: the MASQUE edge authenticates by the client's key and answers ANY TLS server name (www.cloudflare.com, yandex.ru and example.com over QUIC and HTTP/2, checked against the real edge), so core patch 0028 puts the decoy names before Cloudflare's own `consumer-masque.cloudflareclient.com` and HTTP/2 (TCP 443) before QUIC (UDP is what mobile networks throttle first): the candidates are h2 `www.cloudflare.com`, quic `www.cloudflare.com`, h2 and quic with the real name, h2 `yandex.ru`; the one that answered is remembered with its name in `.edge`. Field diagnostics of 0.6.64 (mobile data, twice, 2026-11-27): the WireGuard handshake answered at :500 and :2408 and the tunnel carried nothing 11 s later, the MASQUE account was missing (all 16 routes failed in 25 s), so no candidate could answer and the connect was refused. Owner: "try to break through at least once and then reuse that account". Now a launch uses the hop only when BOTH accounts exist: the MASQUE account is waited for 12 s at most (`MASQUE_ACCOUNT_BUDGET_MS`), and when a registration is blocked the launch runs WITHOUT the hop (the warning says the server address is visible this once); when it is Connected `SessionStarter.registerAccountsThroughVpn` registers both accounts THROUGH the VPN (the app's own package is always in the VPN scope, so its request leaves through the selected server: `viaVpn = true`, one plain route named `vpn`, no back-off) and restarts the connect (`warp_account_registered`) with the hop. The files stay: registered once, reused for good; a failed attempt is logged and said once and the next connect tries again. Proven on the emulator with real servers and the real API: the host drops TCP 443 to every API address (`android-viavpn-e2e.sh` pattern, `WarpEntryRealServersInstrumentedTest.theAccountsAreRegisteredThroughTheVpnWhenTheApiIsBlocked`), the connect came up without the hop, both account files appeared, the connect restarted and the real page crossed the WARP endpoint (169 s). NOT proven: that a real provider's block behaves like the drop, and that the owner's carrier then lets WireGuard or MASQUE through. More edges (core patch `0030-warp-more-edges.patch`, owner 2026-11-27 "try more WARP address ranges and ports" after the 0.6.65 mobile-data diagnostic, where the WARP tunnel carried nothing over 162.159.192.x and 162.159.198.2): checked against the REAL Cloudflare edge from the host, MASQUE over HTTP/2 answers on 162.159.198.2-50 alike and QUIC on .1 and .2 only, so the candidates now include 162.159.198.3 and .50 over HTTP/2, the IPv6 MASQUE edge 2606:4700:103::2 (both transports), WireGuard on 162.159.195.1, more ports on 188.114.96-97.1 and two IPv6 WireGuard edges; after a WireGuard failure another address BLOCK is tried before a repeat of the failed one (the 0.6.65 diagnostic never reached the alternate WireGuard edges: five MASQUE candidates used the whole 35 s). The edge memory (`.edge`) keeps `edge=<address>` of a MASQUE candidate. The hop-start budget of the fallback is 50 s now (`HOP_START_TIMEOUT_MILLIS`). Proven on the host with WireGuard, QUIC, the whole 162.159.198.0/24 UDP range and 162.159.198.2 TCP dropped (the tunnel came up through 162.159.198.3 in 22 s, `warp=on`), on win10 (26 s) and on the emulator (every WARP block dropped: the connect still falls back without the hop, 162 s). NOT proven: that the owner's carrier lets any of the new addresses through. Field diagnostics of 0.6.68 (the phone of another person, 2026-11-27): the registration of the WARP account is blocked on that network and the entry servers do not complete a TCP connect in 1.5 s, so nothing connects; and the shortened start budget of a start with the entry (35 s) made it worse: 19 s went to the failed registration and the plain connect that followed had 16 s left, "Подключение не завершилось за 35 секунд". `StartupBudget.restart` gives a start whose entry was not used its whole 45 s back. Account and edges from the service (owner 2026-11-27, `docs/WARP_ACCOUNT_DELIVERY.md` of the Python app (tag v0.8.146)): the subscription answers of the service carry the header `zapret-warp-account` (the two account files, `WarpAccountDelivery`: filled only when missing, never replaces a working account) and `zapret-warp-edges` (one global list of other WARP edges, `WarpEdges`, kept as `warp-entry-profile.json.edges` and passed to the `warp` endpoint as `extra_edges`, core patch 0031: tried right after the account's own first two addresses, at most 16, literal IPs only). Proven on real data: an account made by the service's provisioning script against the real API, written by the app code, was accepted by the real core (WireGuard and MASQUE over HTTP/2, `warp=on`); the patched core with `extra_edges` came up through an edge from the list in 6 s (the account's own MASQUE address cut) instead of 22 s. NOT proven: that the service already sends the headers (vpnbot builds them), and that any carrier of the owner lets these edges through.
- The MASQUE fallback was dead from the port to the 1.14 core until core patch `0048-warp-masque-lifecycle.patch` (2026-12-22, Windows `warp-entry-masque-lifecycle.patch`, the same code). `adapter.Endpoint` got the marker method `IsEndpoint()` in 1.14; MASQUE is an outbound in the core and has none, so the type assertion in `buildMasque` refused every candidate («the MASQUE outbound has no lifecycle»), and a candidate that did not build ENDED the start walk: where the first two WireGuard addresses are silent the hop stayed dead («endpoint not initialized» for every connection) with most of the list untried. Only journals from the field showed it (57 installs on 0.7.1): the tests replaced the tunnel with a fake. Now the hop asks for an outbound with start stages and marks it itself, two compile-time checks make the next such change of the core a build error, `TestEveryMasqueCandidateBuilds` builds the real list, a candidate that does not build is skipped, and an abandoned tunnel is always closed (a select over a cancelled context and a finished start left half of them open). Proven with the real WARP in a network that refuses UDP: the released series carries nothing for 100 s, the new one answers over HTTP/2 after 11-15 s, `warp=on`, 5 MB at 2.9 MB/s.
- The offer: a failed connection with the entry off shows «Сервер не открывается? Попробуйте вход через WARP» and a button on the error card; it opens «Дополнительно» (`WarpOfferSpotlight`), scrolls to the WARP row, pulses its border and says what to tap; turning the entry on or leaving the page ends the highlight (no timer: verify-project allows no new production pauses). Real UI test on the emulator: `WarpOfferUiInstrumentedTest`.
- Candidates and edge memory (patch 0025, owner request 2026-11-26: "changing IP addresses is simple"): the start recovery now walks eight candidates, 3 s each: the account's own address (twice, then once more on a fresh socket) and then other WARP edges and ports: 188.114.97.1:2408, 162.159.192.1:500, 188.114.99.1:4500, 188.114.96.1:1701, 188.114.98.1:854 (real Cloudflare WARP answered the handshake on all of these from a Windows VM, 2026-11-26; 162.159.193.1 and 204.1 are not WARP edges). The edge that answered is kept next to the account file (`<cache_path>.edge`, mode 0600, literal IP and port only) and tried first at the next start; the account's own address answering clears it. An explicit `address` is the user's choice and is never rotated or replaced. Verified against the real WARP on the host: an account whose own address is a black hole got its tunnel at attempt 4 (`warp=on`), and the next start used the remembered edge and answered in 2 s. Go tests with `-race` in `protocol/warp`.
- Timing logs (owner request 2026-11-26, "taking too long, improve the logs"): a phone diagnostic showed a start of 9-10 s of which the stage «Runtime overlay» took 5.6 s only with the hop on and a profile of 1448 servers (0.01-0.2 s with the hop off), and could not say where. Every start now logs one line `runtime overlay: сборка N мс (политика, проверки и подготовка серверов, слоты, маскировка, IPv6 к серверу, вход через WARP, DNS и маршруты, проверка входа), ключи маскировки M мс, конфиг K КБ` (`RuntimeConfigResult.Ready.phases`), the account line and the server-count line carry their milliseconds, and `WarpHopLog` turns the core's own lines about the hop into app-layer lines on the core's clock (handshake not answered on port P, tunnel answered on port P at attempt K, first handshake received, within 30 s of the core start; ports only). On the JVM the same build of 1430 real servers takes about 40 ms with or without the hop, so the 5.6 s is not the pass itself: the next diagnostic names the phase.
- Registration cannot stall the connect (owner 2026-11-26, "fix both Android and PC completely", after a Windows PC whose network blocked the API failed to connect at all: every route ran into its own timeout and the sum passed the 60 s the connect allows for that step): `WarpAccountRegistration.ensureAccount` has a total budget (20 s, each route gets at most half of what is left), after a failed direct registration the next starts skip the direct routes for ten minutes (`skipped`), and `SessionStarter` then runs that launch WITHOUT the hop (`hopOn = false`) and publishes a warning that the server address is visible this time, instead of failing the start. Test: a black hole (192.0.2.1) with a 4 s budget returns within 6 s and the second call is skipped. Not built: registering through the running VPN as the Windows app does (the app's own package would have to be routed into its own VPN).
- Tests on real data (2026-11-26, owner rule 2026-11-25): `WarpEntryHopTest` and `WarpEntryHopRuntimeTest` run on the live subscriptions of the vpnbot test person and its real AmneziaWG key (`RealSubscription.kt`, file `/root/.config/kvn-test-subscription` or `KVN_TEST_SUBSCRIPTION`; they skip without it). `WarpEntryRealServersInstrumentedTest` (emulator, file pushed to `/data/local/tmp/kvn-test-subscription`) first finds a real server that answers WITHOUT the hop, then requires the same server to answer with it and the core's log to show the connection leaving through the WARP endpoint; a kind of server that does not answer from the device at all is reported as unproven, not as a pass. Result 2026-11-26 on the emulator: the real AmneziaWG server answers through the hop (it carries a WireGuard-in-WireGuard tunnel); none of the five VLESS and five Hysteria2 servers tried answers from the emulator even without the hop, so those two kinds are unproven on the emulator (they are proven on win10 with the real Windows app).
- Edge scan (core patch `0035-warp-edge-scan.patch`, Windows `warp-entry-scan.patch`, the same code; owner request 2026-11-28 after awg-manager's `warpscout`): a network that cuts the account's own address and the fixed list (one Russian network let UDP to 162.159.192.1:2408 through with no reply) left the hop walking eight 3 s candidates and then nothing. When the FIRST candidate fails its probe, `protocol/warp/scan.go` runs once: it sends real WireGuard handshake initiations (`scan_handshake.go`, Noise IKpsk2 with the account's own key; a reply counts only when it decrypts) to about 1000 (address, port) pairs of the known WARP /24 blocks and 54 ports, 400 datagrams per second over 6 unconnected protected sockets, and takes up to three answering edges as the next candidates, fastest first (they are also remembered in the edge file after a real connection). A healthy network never reaches the scan and sends nothing; `no_scan` turns it off, and it is skipped for an explicit `address` or a `detour`. Real Cloudflare from CT 201 (2026-11-28): 3 edges in 168 ms; with the account's block and every port 2408 dropped the hop carried traffic after 5 s (control without the scan: 16 s), and with 162.159.192.0/22 and 188.114.96.0/22 dropped as well after 3 s (control: nothing in 99 s). NOT proven on the owner's carrier.
- Network changes: the registered endpoint is the `warp` wrapper, so core patch 0024 forwards the network manager's `InterfaceUpdated` to the inner WireGuard endpoint; without it the tunnel kept its socket on the old network after Wi-Fi to mobile data and back.
- Log: the line "вход через WARP: серверов через вход=N" on every connect with the setting on.
- Requires a libbox built with patch 0022; without it the core rejects the `mtu` and `cache_path` fields.

## NaiveProxy keys on the stock naive client (owner decision 2026-11-27)

The VPN bot sells NaiveProxy keys (`naive+https://<client_id>:<secret>@<host>:<port>[?insecure-concurrency=<n>]#<name>`, grammar in `core/model/.../profiles/NaiveKey.kt`; the bot's own lines are the narrow case, `vpnbot_contracts/naive_link.py`). Owner words: use the stock naive client, not sing-box's own cronet outbound, to make the most of the original core. naive is Chromium's network stack, not a Go library, so it cannot be linked into `libbox.so` like Xray and Hysteria: it is the first helper PROCESS of the Android app.

- Core: `libnaive.so` of the official `klzgrad/naiveproxy` plugin APKs (`v154.0.8037.49-5`; the task brief named a non-existent owner `klzgrmzybmc`). It is a PIE executable, not a JNI library. `scripts/ensure-naive.sh` (a Gradle `preBuild` task, like the libbox check) downloads the plugin APK per ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`), checks the APK SHA-256, the v2 signer certificate (`CN=klzgrad`, SHA-256 pinned) and the extracted binary SHA-256, all pinned in `core.properties` (`NAIVE_*`). A mismatch stops the build.
- Packaging: Android 10+ lets an app exec only from its native library directory, and that directory holds real files only when libraries are extracted at install, so the manifest has `extractNativeLibs=true` (`packaging.jniLibs.useLegacyPackaging`) and `keepDebugSymbols` leaves `libnaive.so` untouched. Cost: every native library of the app (also `libgojni.so`) is extracted at install.
- Outbound: core patch 0029 (`protocol/naivecore`) registers `type: "naive"` (the option struct is sing-box's own `NaiveOutboundOptions`, plus `executable_path`) over the stub of the cronet build. The outbound starts `libnaive.so` on the first dial with `--listen=socks://<random>@127.0.0.1:<port> --proxy=https://<client_id>:<secret>@<host>:<port>` (and `--insecure-concurrency=n` when the key says so), waits for the port, and dials through sing-box's own SOCKS client. UDP is not available through naive's SOCKS (see «UDP of a NaiveProxy line» below). Options the stock client cannot honour (`tls`, `quic`, `extra_headers`) are refused at construction, never dropped. Output lines of the process go to the core log with the secrets replaced.
- UDP of a NaiveProxy line (core patches `0065-a-packet-without-a-way-is-refused-at-once.patch` and `0066-naive-udp-over-tcp.patch`, owner 2026-12-28 «С юдп плохо работает и стримы лагают»). His browser sent up to 680 packets a minute to UDP 443. The refusal of the core did reach it, but late: the core first accepted the flow and read the site name from it. Measured with real Chrome on the emulator behind a real line (0.7.39 code against this one, pages of YouTube, Google, Cloudflare, Twitch, Discord): the first refusal after 240 ms (longest 2.5 s) against 12 ms (longest 0.3 s). With «Блокировать QUIC» on, the default, the rule turned into silence after 50 refusals in 30 s: 27 of 130 sockets in a row got no answer, now none. So: the router asks the chosen outbound at the first packet (`PreMatch`) and answers with ICMP «port unreachable» every time, for a server that carries no UDP and for a port that the outbound refuses (`RefusesPackets`). It is the outbound that decides, not a rule, because the server may be changed while the configuration runs. Real UDP goes inside a CONNECT stream as UDP over TCP version 2 of sing, one stream per socket of the program, only when the service says that the exit takes it apart: `"udp":"uot2-own"` of the line in `zapret-server-ids` (the word was `uot2` in 0.7.40, which shares the connection of the downloads: a call waits 2.4-5.9 s there and 61 ms in its own, so the service never says it) (`LineNote.packets`, `LineScopes.takesPackets`, `NaiveRuntimeOutbound`). Without the word it stays off: the exits of 2026-12-28 answer 200 to the name of that protocol and close at once. The packets have a stock client, and so a connection to the server, of their own (core patch `0067-naive-packets-have-their-own-connection.patch`, started by the first packet): the client puts everything into one HTTP/2 connection, and beside a download of 10 Mbit/s with 1 % of loss a call there waited 144 ms (95th percentile 373) instead of 65 (144), measured on our server on 2026-12-28. Ports 443 and 53 never go that way: QUIC inside TCP repeats lost data twice, and the DNS asks over TCP anyway. Under it is TCP, so on a lossy path a call still stutters; a person who needs UDP most is better off with Hysteria 2. Proof: `NaiveUdpLiveInstrumentedTest`, the Go tests `TestAPacketWithoutAWayIsRefusedEveryTime`, `TestTheRouterRefusesWhatTheLineRefuses`, and `TestRealLineCarriesRealSTUN`, which needs a line of the new kind.
- Child output in the log (core patches 0032 and 0033, owner 2026-11-27 "output naive messages to Android logs"): the stock client's own lines (a refused proxy login, a certificate error, a failed resolve) were debug-level and invisible in the app. `logChildOutput` reads the client's level from each line (`[MMDD/HHMMSS.micros:LEVEL:file:line] message`): WARNING, ERROR and FATAL lines and the info line that says why a connection ended (`Connection 7 closed: ERR_...`) always go to the WARN log (up to 300 per process, then debug), the first 12 ordinary lines (start, first connections) to the info log, the rest to debug; the credentials are masked (a secret shorter than 4 characters is left alone). Patch 0032 logged "the first 200 lines" at info and was wrong: the client writes about two lines per connection, so a healthy session in use spent that budget in minutes and a failure that came later was invisible; found by capturing REAL output of the stock client (v154.0.8037.49-5, `--log=`) against a refused and an unresolvable proxy, which is now the fixture of the Go test (`output_test.go`, `-race`, including a failure after 4000 healthy lines). Checked on REAL traffic (2026-11-27, emulator, real key through the real service, the app's runtime log): a healthy connection ends `Connection N closed: OK` (the assumption held) and the startup lines sit at info. One false alarm showed up: the outbound's own readiness probe (`waitListening` opens a connection and closes it) makes the client end `Connection 0` with `ERR_SOCKS_CONNECTION_FAILED` on every start, which patch 0033 logged as a warning; core patch 0034 sends exactly that line (and only that line) to debug, the same error on any later connection and a proxy failure on connection 0 stay warnings. NOT proven: a real FAILING key session in the app log (only a refused/unresolvable proxy captured from the client directly).
- Runtime copy only: `RuntimeConfigBuilder` writes `executable_path` (`applicationInfo.nativeLibraryDir/libnaive.so`) into the runtime copy of a naive outbound; the stored profile never has it. A profile with a naive server on a build without the client is refused with a clear message.
- Sockets: a child process cannot call `VpnService.protect`, and during the health check the app's own UID IS routed through the TUN, so naive never dials the server itself (found on the emulator: the 20 s health check timed out). The outbound runs a loopback forwarder: naive is started with `--host-resolver-rules="MAP <server> 127.0.0.1:<port>"` (the name stays in the URL, TLS is end to end between naive and the server) and the forwarder dials the real server with sing-box's own dialer, so protected sockets, the profile's detour (the WARP entry hop) and sing-box's DNS all apply. naive only ever connects to loopback.
- Start rescue (core patch 0040, v0.6.94; field 2026-12-06: Android naive starts failed the start check in 30 % of attempts, Windows 5 %, the tunnel answering right after): the stock client answers a CONNECT only after its whole session to the server is up, which on a slow mobile path takes longer than the owner's 5 s fast failover. The forwarder marks the outbound when the first byte comes back from the real server (its TLS answer; a TCP connect alone is accepted by transparent proxies for dead hosts too), libbox exposes it as `CommandServer.naiveServerAnswered()`, and `StartRescue` + `VpnHealthPipeline` (`serverAccepted`) give such a line the whole cold budget: no 5 s cap, no «server silent», the HTTPS rescue after a DNS failure. A line whose server never answers keeps the 5 s cap. Evidence in the attempt: stage `server_accepted` with `seen_at`. Proof: Go tests `TestRealKeyCarriesRealHTTPS` / `TestASilentServerNeverCountsAsAnswered` (real stock client, real key, blackhole host) and the emulator comparison on a slowed path.
- One dial at a time to a silent server (core patch 0042, 2026-12-16; field: the start check «health» got no answer in ~30 % of naive starts, cellular worse than wifi, the next start of the same install often failing too). Measured on the emulator with the vpnbot test person's real entries: every failed naive start was the forwarder's TCP dial to the ENTRY address timing out (no SYN-ACK; DNS answered in ~10 ms), clustered by entry host in windows of minutes, and a direct probe from CT 201 found an entry that drops new connections from one source once a per-source budget is spent (about one connection a minute got through). The forwarder made it worse: it accepts the stock client's loopback connection at once, so Chromium believes TCP is up, and when the first dial fails it reconnects for every waiting request: 26 dials in 20 s, up to 12 at once (Go test on a direct path, real stock client, real key, silent host), each with SYN retransmits, which keeps such an entry closed. `dialGate` (`protocol/naivecore/dialgate.go`): while no dial has connected in the last 30 s, one dial is in flight; connections arriving meanwhile wait for it and close at once when it fails (one WARN line per failed dial says how many waited); a connected dial opens the gate, a failed one closes it. Same test with the gate: 4 dials in 20 s, never two at once; a live server still dials in parallel. Windows needs nothing: naive.exe dials the server itself, and the same client on the direct path made 1 dial in 20 s. The per-source limit itself is on the servers (vpnbot, reported 2026-12-16). Refuted on the way: a slow first lookup on the exit's DNS (DNS answered in every failure), a stalled first multiplexed connection (all dials failed, not one), the app cutting the check short (the dials failed at TCP). Proof: Go tests `TestGateDialsASilentHostOneAtATime`, `TestGateLetsAServerThatAnswersDialInParallel`, `TestStockClientKnocksOnASilentServerOnceAtATime` (they skip behind a transparent proxy, which accepts a connect to any host).
- Speed check (core patch 0041, v0.6.101; user request 2026-12-13 «sort by speed», owner chose «through the core, no switch»): `StartedService.ProbeOutboundSpeed` downloads the same test file as the smart check and the Windows app (`VpnThroughputProbe.DOWNLOAD_URL`, at most 3 MB or 6 s of transfer) through ONE outbound inside the core over a fresh connection, exposed as `CommandServer.probeOutboundSpeed`; the selector never moves, so the user's traffic stays on its server. `SpeedCheckPlan` (pure) takes up to 8 servers that answered the ping, fastest first, then the never-pinged; `SpeedCheckCoordinator` runs them one at a time on the probe lane as a throughput probe with a 4-8 s gap; results are stored next to the ping (`PersistedServerLatency.speed`) and shown in the row («4,1 МБ/с», «скорость: н/д»), sort «Сначала по скорости». Fewer than 64 KB is «no number», never «slow». Proof: Go tests `TestProbeSpeed*` (-race), `SpeedCheckTest` on the real mass-check capture, emulator run on the real test subscription: 8 real servers, 7 numbers 0.6-4.3 MB/s and one н/д, the selected server unchanged.
- Import: the importer takes `naive+https://` as a supported scheme in paste, file, QR and subscription text (no deep link; owner decision), builds `OutboundSpec.Naive`, warns above four connections (upstream advice) and honours the key's `insecure-concurrency` (1..99) as issued.
- Every key of the stock client, not only the bot's (owner 2026-12-22 «нужна полноценная поддержка»; Windows has the same rules in `Kvn.Import/NaiveKey.cs`): any user and password, percent-encoded in the link, an IP address as the host, no port (443), no name. JSON too: naive's own `config.json` (`proxy`, `insecure-concurrency`; `listen` and `log` are the app's) and a lone sing-box outbound of `type: naive`. The NaiveProxy card also takes `https://user:password@host`, which anywhere else is a subscription address. Refused with the reason, because the server would not work without it: QUIC, a proxy chain, `extra-headers`, `host-resolver-rules`, a TLS name other than the host, `insecure` or an own certificate; any other parameter is ignored. The profile keeps the credentials decoded; `NaiveRuntimeOutbound` percent-encodes them in the runtime copy, because the core puts them into the client's URL as they are and the client decodes them (measured with a real key, every byte encoded: 204), and drops a plain `tls` a hand-written sing-box profile carries (the core refuses the field). An IP host works only when the server's certificate is issued for that address: the client answers `ERR_PROXY_CERTIFICATE_INVALID` otherwise.
- Tests on real data: `NaiveKeyTest` (the bot's contract vectors), `NaiveImportTest`, the Go test `TestRealKeyCarriesRealHTTPS` of the patch (real key, real stock client) and the emulator run with the real key (`NaiveLiveInstrumentedTest`).

## Tailscale inside the app (owner decision 2026-12-24)

The person's own computers open from the phone while the VPN is on: the Tailscale node lives in the core as an endpoint without a TUN of its own, because Android gives the VPN to one app only. Off by default, the ordinary VPN never depends on it. Rules, DNS, failures and tests: `docs/TAILSCALE.md`.

With the screen off the node asks less (core patch 0078, `CommandServer.setQuiet`, called with the screen in `CoreSession.onScreenInteractive`). While a program sends anything to a device at least every 45 s, Tailscale asks that device every 3 s whether the way still works, and each answer wakes a sleeping phone: on the owner's Pixel Wi-Fi woke it 17 413 times in 17 hours with the screen off (31.12.2026, `dumpsys connmetrics list` names who). In the quiet time the way is asked only together with a packet of a program, as Tailscale itself does after 45 idle seconds; a new network map does not put it back. The questions of the other device stay: two real nodes and a word every 20 s gave 40 questions a minute with the screen on and 22 with it off, the connection lived on and answered in 2 ms. Test: `TestZapretQuietNodeAsksLess` (needs `KVN_HEADSCALE`).

What an idle VPN sends by itself decides how a phone sleeps: every packet that comes in wakes it. Measured on 31.12.2026 with no program in the tunnel (`QuietLineInstrumentedTest`, the packets of our uid once a second): Hysteria 2 asked its server every 10 s without an end, because that is the default of the core; core patch 0079 sets 20 s, and QUIC takes at most half of the silence both sides allow (30 s at the usual server, so 15). NaiveProxy and VLESS keep one TCP connection, and its server asks every 30 s (packets recorded with their direction on a connection of ours without a keepalive): that is changed on the servers, not here. The browser-like fetch of the app (`common/browserfetch`: subscriptions, the service) keeps its connection for about four minutes after an answer, and its Go dialer asked the server every 15 s, the default of Go; core patch 0080 turns that off for this socket.

## A computer with Zapret KVN as the server (owner decision 2026-12-17)

Zapret KVN for Windows can share its VPN with the phones of the home (`next/docs/design/phone-share.md`): its QR code carries `socks5://login:password@address:port#Компьютер NAME`, one login per phone. The importer reads `socks5://` and the v2rayN form `socks://base64(login:password)@…` into `OutboundSpec.Socks` (sing-box `socks`, version 5; sing-box owns SOCKS5, UDP goes through the association). The computer is an ordinary server in the list, so the phone's own routing still applies on the phone; a new code of the same computer replaces the old server (identity = type, address, port). The phone needs no subscription; the cap on phones (the tariff's `zapret-devices`, the computer counted as one) and the count sent to vpnbot are the computer's job. Leaving home (owner 2026-12-17, `vpn/runtime/HomeLanPolicy.kt`, pure, glue `HomeLanTracker`): at a network change that restarts the session, a HOME profile (all servers SOCKS5 to a private IPv4) whose address lies outside every IPv4 network of the interface (`UnderlyingNetworkState.ipv4Prefixes`) is left for the last ordinary profile the person started, and the home profile is remembered; back on a network that contains the address, the app returns to it (the restart carries `switchProfile`, the active profile follows, trigger `home_network`). No remembered ordinary profile = stay. A computer on another routed subnet of the home would count as away (limit). A computer that does not answer (owner 2026-12-18: its own VPN was off after its network broke): a start failure of the home profile hands over to the last ordinary profile the same way (`HomeLanTracker.fallbackFromSilentHome`), and while the phone is inside the computer's network the sampling loop (screen on only) asks the computer at most once a minute whether it CARRIES traffic (`HomeComputerProbe`: a socket of the Wi-Fi network itself via `Network.socketFactory`, the phone's own SOCKS5 login, `generate_204` through the computer); only a 204 returns the app (`returnIfHomeAnswers`). A return that falls off again within 5 minutes doubles the wait (1, 2, 4 … 30 min, `HomeLanPolicy.nextReturnInterval`); a network change starts over. Why not a plain TCP connect (it was one in 0.6.112): the app's own sockets run inside its VPN, and the TUN stack accepts every TCP connect by itself, so a switched-off computer «answered»; the owner's phone (18.12) went back to it every minute and lost ~19 s each time. Proof: `HomeComputerProbeInstrumentedTest` (real subscription VPN up, the real win10 computer silent: the old connect is fooled, the probe says no; win10 sharing: the probe says yes, a wrong login no). Proof: `PcSilentFallbackInstrumentedTest` (the real win10 computer with its share off, the real subscription). Proof: `HomeLanPolicyTest` and `PcLeaveHomeInstrumentedTest` (real share on win10, real subscription; Wi-Fi off on the emulator: the app moved to the subscription and connected). Proof: `SocksImportTest` (the link shape the Windows app writes) and `PcShareLiveInstrumentedTest` (the emulator connects through a real win10 share of a real key and sees the computer's VPN exit).

## Profile JSON editor field (2026-12-17)

The editor's text field is a plain Android `EditText` (`ui/JsonEditText.kt`), not a Compose text field. Owner report «JSON не даёт редактировать: открываю — зависает и крашит», measured on the emulator with a profile built from the real test subscription (`LargeProfileEditorInstrumentedTest`): the Compose field re-laid out the whole text on every key (0.4-0.7 s already at 280 servers, 308 K characters) and crashed at 840 servers, because Compose autofill sent the whole value to the system `AutofillManager` over Binder (`TransactionTooLargeException`, 935 KB). The `EditText` is kept out of autofill, spelling suggestions and the extract editor; a text above 120 K characters is always wrapped (without wrap the field measures every line on each key: 1.1-1.7 s at 1.8 M characters, 0.07 s with wrap); and it drops any `LengthFilter`, because Android itself puts a 5000-character limit on the field when its input type changes, which cut the profile at «Показать адреса». Proof: `LargeProfileEditorInstrumentedTest` (840 real servers, 0.07 s per key) and `EditorShotsInstrumentedTest` (the real screen, reveal, edit, save, the whole 307 K profile stored).

## Text beside something else (2026-12-22)

Owner report: on Home the server name stood as a column one letter wide, and the tile «Приложения» was split as «Приложен|ия». The first case had been patched in one row on 2026-12-13 and came back in another, so the rule now lives in the design system, not in the screens.

- A `Row` measures the child without a weight first; the text gets what is left. A phrase of variable length («не отвечал 1 д назад · было 144 мс») on the right therefore takes the width of the name. **A phrase of variable length stands in the text column. On the right of a plain `Row` there are only things of a constant size (icon, switch, check box, a short number).**
- A button or a badge beside a text goes through `TextWithSide` (`core/designsystem/SideLayout.kt`): they share the line while the text keeps enough room, otherwise the side moves under the text. Tiles use `EqualTiles`, a grid of captions `CaptionCells`: as many columns as fit without splitting a word. The numbers are in `SideRule` (JVM tests).
- The typography of the app (`Theme.kt`) switches hyphenation on and names the language: a word that does not fit even in a line of its own is split by syllables with a hyphen or after the hyphen it has. Android tries that only after it has failed to move the whole word to the next line, so ordinary text looks as before. Rules for Russian are part of the system (seen on API 36); on a system without them the old behaviour stays.
- A size that must hold a text is taken from the text (line height, caption size), not written in dp or in a large sp value: since Android 14 the font scale is not linear and a large sp value hardly grows.
- The guard is `BrokenWordsInstrumentedTest` (`-e kvnWords NAME`, opt-in, needs the test subscription on the device): it walks every tab, settings page and the add sheet with the real servers, also connected, reads the layout of every text and fails on a line that ends inside a word or is cut by the edge of its place. On 0.7.2 it repeats the report exactly (name in 44 lines of one letter). Run it at 360 dp with the font at 1.0, 1.3 and 2.0, and at 320 dp, after any change of a row.

## Проверка простоты и скорости

| Возможная «оптимизация» | Результат аудита |
|---|---|
| Android allowlist | Используем: это единственное бесплатное отсечение до TUN по приложению |
| GEO через Android routes | Отклонено: 10 842 exclusions на API 33+ и около 35 041 complement routes на API 26–32 |
| `route_exclude_address_set` | Exact libbox не разворачивает set в Android platform TUN |
| Отдельные TUN для direct/proxy/block | Нельзя и архитектурно лишнее |
| Global sniff | Отклонён: читает первые пакеты и замедляет весь трафик |
| FakeIP | Отклонён по умолчанию: кэш и per-app edge cases |
| Root/TProxy/iptables | Вне неинвазивного Android MVP |
| Proxy-only mode | Быстрее только для приложений с ручным SOCKS/HTTP; ломает «скачал и работай» |
| Dynamic core/rule updates | Отклонены: больше кода, мусора и точек отказа |
| Remote managed rule-set | Отклонены: сеть может заблокировать запуск VPN |
| Fork ради owner lookup | Пока отклонён: exact core вызывает lookup безусловно, но сначала нужен device benchmark |
| DoH через proxy для трафика туннеля | Отклонён: узел перенаправляет на свой resolver только DNS на 53, а зашифрованный запрос проходит мимо и возвращает настоящий origin — управляемые имена переставали работать. Managed-этап использует UDP/TCP 53 через proxy; DoH остаётся только вне туннеля, в bootstrap |
| Отдельный VPN-процесс | Отклонён до профилирования: добавляет IPC/process overhead и усложняет lifecycle |

Pinned Android AAR собирается с `with_gvisor`. Для managed TUN поле `stack` не переопределяем: exact core выбирает upstream default `mixed`. Exact pinned core при пустом `tun.mtu` выбирает на Android `9000`, а userspace WireGuard — собственный меньший MTU. Поэтому стандартный runtime задаёт внешний TUN явно: `1500` для остальных профилей и `min(1500, effective userspace WireGuard endpoint MTU)` для конфигураций с userspace WireGuard. Endpoint без MTU получает Android fallback `1280`; это совпадает с default официального AmneziaWG Android. Режим «По профилю» сохраняет явно заданный TUN MTU, но при отсутствии поля также использует MTU userspace WireGuard endpoint и не возвращается к несовместимому 9000. Stored JSON не меняется. Исправление основано на системном logcat stable 0.2.3, где фактический Android TUN был `9000` при endpoint `1280`; окончательный физический A/B `1280 ↔ 9000` остаётся обязательным.

Runtime-копия каждого профиля, включая raw JSON и endpoint-only WireGuard/AWG, всегда получает `log.level=warn`; явно более строгие `error`, `fatal` и `panic` сохраняются. `trace`, `debug`, `info`, `notice` и отсутствие уровня ограничиваются до `warn`, а `log.output` удаляется. Это обязательно, потому что exact core при отсутствующем `log.level` выбирает `trace`, что создаёт ненужную работу на data-plane. Сохранённый JSON не переписывается.

Итог аудита: безопасного более раннего фильтра для домена/IP на stock Android не найдено. Текущая схема использует самый ранний доступный UID-фильтр, binary IP/domain lookup и не гонит `direct/reject` на VPN-сервер. Дальнейшее ускорение возможно только ценой root, proxy-only, огромных system routes или собственного patch ядра.

## Политика CPU и батареи

Экономичный default является частью MVP, а не будущей оптимизацией:

- приложение, `VpnService`, локальный libbox command server и UI работают в одном Android process; управляемый профиль не создаёт второй service/process или внешний Clash controller;
- `Libbox.setup()` выполняется лениво при первом запуске VPN, а не в `Application.onCreate`; обычное открытие UI не поднимает core, command socket или сетевые callbacks;
- внутренний Clash traffic manager создаётся самим libbox из-за `PlatformLogWriter` и даёт session totals без сетевого listener; в managed JSON `experimental.clash_api.external_controller` и external UI отсутствуют;
- `Libbox.SetMemoryLimit(false)` вызывается явно. В pinned core значение `true` на Android меняет Go `GCPercent` со `100` на `10`, не устанавливая Android memory limit;
- runtime-копия managed JSON использует `log.level = "warn"`; raw JSON сохраняет явно выбранный уровень. Libbox хранит не более 256 строк в памяти, а `log.output` удаляется только из runtime-копии, поэтому запись runtime-лога на диск отсутствует;
- `CommandStatus` с интервалом 1 секунда включается только для видимой главной; второй `CommandStatus` с интервалом 5 секунд — только для «умной проверки» при включённой настройке и горящем экране; `CommandConnections` не включается никогда; bounded `CommandLog` открывается на время connect health-check и затем только при видимой диагностике;
- 60 значений графика — обычный кольцевой массив в памяти. Уведомление, фон и закрытый UI не обновляют график;
- health-check выполняется при подключении и значимой смене сети, IP выхода и Relay — только явной командой пользователя. Периодических проверок «на всякий случай» нет;
- автоматическое восстановление после транзиентного отказа ждёт сеть по событию `ConnectivityManager`, а не опросом; единственный таймер — ограниченный backoff повтора. Простой без сети не стоит ничего и потому не ограничен, а число попыток подключения ограничено жёстко; wakelock и alarm не используются;
- DNS cache остаётся включённым с capacity 4096. Явный Secure или managed-этап Auto использует `fallback/sequential` над двумя транспортами к одному resolver'у узла: UDP, затем TCP для сетей, где UDP через прокси не проходит; успешный DNS профиля managed-трафика не создаёт;
- подписки и импорт работают только после действия пользователя; updater проверяет обновления при запуске и раз в сутки (JobScheduler, без wakelock/alarm), а Stable скачивает само;
- rootless hardening выполняется один раз при сборке runtime JSON и не создаёт scanner, timer, listener или отдельный process;
- приложение не запрашивает `WAKE_LOCK` и исключение из battery optimization;
- managed presets используют selector и явную read-only проверку Relay, а не policy `urltest`; не создают NTP, remote rule-set и явные persistent keepalive.

Импортированный JSON остаётся источником истины и может сам содержать `urltest`, NTP, remote rule-set, внешний Clash controller, verbose log или keepalive. Перед запуском GUI показывает единое предупреждение «Профиль содержит фоновую или внешнюю активность». Включённая по умолчанию и видимая в настройках localhost-защита удаляет control listener только из effective runtime; остальные поля не меняются.

### Обязательный release-gate энергии

Измеряется release/profileable APK, без debugger, минимум пять повторов каждого сценария при одинаковых яркости, температуре, сети и объёме данных:

1. VPN выключен, экран погашен, трафика нет — baseline устройства.
2. VPN подключён, экран погашен, managed-профиль без трафика — idle overhead.
3. Невыбранное приложение передаёт фиксированный объём — Zapret KVN не должен получать его пакеты или расти по CPU пропорционально трафику.
4. Выбранное приложение с `direct` — цена TUN/core без VPN-сервера.
5. Выбранное приложение с proxy — полный пользовательский путь.
6. Видимая главная против закрытой — цена status stream и Compose-графика.
7. Серия уникальных DNS-имён — принятый `parallel` против контрольного `sequential` по надёжности, числу запросов, CPU и энергии.
8. Wi-Fi ↔ mobile, reconnect и сломанный DNS — отсутствие бесконечного retry и утечки jobs/threads/fd.

Сохраняются Perfetto/System Trace, process CPU time, RSS/PSS, GC count/pause, wakeups, wakelocks, network bytes/packets и энергия. На поддерживаемом устройстве используется [Android Power Profiler/ODPM](https://developer.android.com/studio/profile/power-profiler) и Macrobenchmark [`PowerMetric`](https://developer.android.com/reference/androidx/benchmark/macro/PowerMetric); на API 26 — system trace и batterystats. APK не выпускается, если managed idle создаёт периодические сетевые запросы/таймеры, обнаружен app-owned wakelock/job/alarm, невыбранный трафик создаёт per-packet работу Zapret KVN или выбранный вариант не проходит стабильность DNS/IPv6/QUIC.

Жёсткий порог mW заранее не выдумываем: первый воспроизводимый прогон фиксирует baseline. Из двух совместимых вариантов принимается более экономичный; разница менее 5% считается шумом и не оправдывает усложнение архитектуры.

## Структура модулей

```text
app/                 product orchestration, UI, profile/config, libbox и VpnService
app-updater/         Forgejo release API, download, checksum/APK/signing policy и retry callback
network-bootstrap/   Android underlying Network, согласованный snapshot, bootstrap DNS и коды NET/DNS
runtime-log/         подробный журнал на диске: слои, компактная строка, потолок 100 МБ, детектор подвисания
wireguard-import/    независимый parser WireGuard/AWG без зависимости от app
```

Новые Gradle-модули создаются только для самостоятельной границы с направленной зависимостью на `app`, а не для каждого слоя/класса. `app-updater` не знает о Compose, профилях, `libbox` и VPN lifecycle: app передаёт ему только installer factory и одноразовый VPN lease callback. `network-bootstrap` не знает о Compose, профилях, `libbox` и VPN lifecycle; `app` не реализует повторно bootstrap resolver или выбор физической сети. Конкретные продуктовые классы передаются через один `AppContainer`. `VpnService` остаётся единственным владельцем активного PFD/core lifecycle.

## Что сознательно не входит в MVP

- Room/SQLite;
- Hilt, Koin или другой DI framework;
- WebView;
- аналитика и telemetry;
- WorkManager и периодическая синхронизация;
- отдельный Android process для VPN;
- `WAKE_LOCK`, alarm/job и запрос исключения из battery optimization;
- live speed в уведомлении и фоновый status/connection polling;
- динамическая загрузка или смена core;
- второй TUN/VPN service;
- root, iptables, eBPF и Device Owner режим;
- Always-on/Lockdown;
- FakeIP по умолчанию;
- глобальный traffic sniff;
- полноценный firewall/ad blocker;
- whole-app block в основном picker;
- планшетный/desktop layout;
- собственный параллельный движок правил;
- автоматическое исправление неизвестных JSON-полей.

## Разрешения

- `INTERNET`, `ACCESS_NETWORK_STATE`;
- VPN consent при первом подключении;
- foreground VPN service и соответствующий Android 14+ service type/permission; тем же типом `systemExempted` работает служба «Всегда доступен»;
- `POST_NOTIFICATIONS` на Android 13+;
- камера только при открытии QR scanner;
- `QUERY_ALL_PACKAGES` для полного per-app picker на Android 11+; основной
  `getInstalledApplications()` сверяется с явными `MAIN`/`LAUNCHER` queries, а
  `getInstalledPackages()` вызывается только при ошибке, почти пустом результате
  или доказанном launcher-расхождении. Типизированный discovery-report различает
  полный, восстановленный, частичный и неудачный каталог без сохранения package list.
  Ошибка источника не заменяется придуманным сообщением: picker показывает имя
  операции, исходный `Throwable.toString()` и фактические counts остальных источников;
- `REQUEST_INSTALL_PACKAGES` и `UPDATE_PACKAGES_WITHOUT_USER_ACTION` (без неё Android 12+ не принимает `USER_ACTION_NOT_REQUIRED`) только для сессии `PackageInstaller` с APK, проверенным updater; `RECEIVE_BOOT_COMPLETED` не запрашивается;
- системный file picker без broad storage permission;
- буфер только после явного нажатия.

`WAKE_LOCK` и `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` не запрашиваются. Usage Access, Accessibility, root и изменение системного Private DNS не используются.

## Оформление, диагностика и обновления

Material 3 следует системной светлой/тёмной теме. Dynamic Color применяется на Android 12+; Android 8–11 получают встроенную согласованную палитру.

Диагностика остаётся обычным пакетом внутри `app`, а не отдельным Gradle-модулем или сервисом. Каждая попытка подключения/контролируемого restart создаёт в памяти bounded timeline максимум из 20 этапов с монотонной длительностью: профиль и scope, сеть Android, bootstrap DNS/TCP, runtime overlay, `CheckConfig`, platform adapter, command server, запуск core/TUN, selector/log clients, ожидание VPN network, отдельные UDP/TCP/Android DNS probes, HTTPS probe и финализация. Экран и diagnostic JSON v5 показывают итог, candidate attempt ID, причину отмены, leased VPN Network identity/loss, текущий этап, elapsed/remaining budget, socket path, фактический outer TUN MTU, status/detail каждого этапа и самый долгий этап. Отдельный stop timeline фиксирует отмену запуска, закрытие Android TUN, callback/job, command clients, libbox service, command server и network monitor; незавершённый этап экспортируется со статусом `running` и текущей длительностью. Замеры происходят только при переходах между этапами: ticker, polling, worker и дополнительный сетевой запрос для них не создаются.

Диагностика и главная показывают стабильный support-код (`NET-*`, `DNS-*`, `SRV-*`, `CFG-*`, `CORE-*`, `VPN-*`, `AUTH-*`) рядом с понятным сообщением. `VPN-200` означает, что DNS-проверка уже пройдена, но полезный HTTPS-трафик через выбранный VPN outbound не прошёл. `AUTH-100` назначается только по явному отказу авторизации в ошибке или startup-логе ядра; `timeout`, `EOF` и молчаливое закрытие VLESS не считаются доказательством отключённого UUID и остаются `VPN-200`. Для WireGuard startup core-лог различает два паттерна поверх `VPN-200`/`DNS-200`: `VPN-210` — «received handshake response» есть, но данные через туннель не возвращаются (блокировка протокола DPI или сломанный форвардинг/NAT на сервере — с клиента неразличимо), `VPN-211` — рукопожатие отправляется, но ответ не приходит; сырые строки-доказательства из core-лога (redacted) попадают в техническую деталь ошибки. `VPN-210` требует явных доказательств мёртвого data-plane (retry «stopped hearing back» или «dns: exchange failed … deadline exceeded»), а успешный «dns: exchanged» через туннель отменяет вердикт: полевой случай июля 2026 показал, что strict Private DNS (DoT :853 refused) валит DNS-пробу при полностью живом туннеле. Сам паттерн VPN-210 подтверждён полевыми отчётами: тот же WG-профиль работал из другой сети и с AmneziaWG-обфускацией, то есть DPI режет именно чистый WireGuard после рукопожатия. Для bootstrap код задаёт типизированная ошибка `network-bootstrap`; для остальных старых путей app назначает стабильный код категории. Вся suspend-цепочка запуска имеет один 45-секундный monotonic deadline, а DNS+HTTPS health-gate — вложенный предел 20 секунд: по истечении VPN fail-close останавливается с `VPN-120`, без retry-loop. Diagnostic JSON хранит redacted техническую деталь (`rcode`, `errno`, timeout), но endpoint и credentials туда не попадают. В памяти остаются шесть последних попыток подключения, до 20 этапов и до 48 startup core-записей на попытку. При нехватке места в core-логе первыми вытесняются DEBUG/TRACE, затем обычный INFO, строки с признаками обрыва (уровень не выше WARN, `reconnect`, `closed`, `dial`, `handshake`, `quic`, `no recent network activity`, `i/o timeout`, `exchange failed`) — последними; соседние обычные DNS-строки схлопываются в одну со счётчиком. Одинаковые соседние сообщения схлопываются, а handshake/endpoint/TUN/timeout/warn/error имеют приоритет над обычным packet/DNS-шумом; counters показывают полученные, схлопнутые и отброшенные строки. Вход одного callback ограничен 48 записями, общий журнал — 80, внутренний backlog libbox — 256. `CommandLog` кратко работает во время connect health-check; после подключения он остаётся только пока экран диагностики видим и Activity находится в `STARTED`. Runtime/core traffic log не попадает в Logcat. Диагностический буфер в памяти ограничен (строки выше), а полный поток пишется отдельно в подробный журнал на диске (`runtime-log`, `docs/RUNTIME_LOG.md`): без отбора по числу строк, потолок 100 МБ, шум `TRACE connection … closed` не пишется, домены и IP сохраняются, секреты маскируются. Помимо журнала на диск атомарно записывается один последний uncaught Kotlin/Java crash: timestamp, тип, redacted message и максимум 16 сокращённых stack frames в `noBackupFilesDir`; следующий crash заменяет предыдущий. На API 30+ дополнительно читается одна системная запись о прошлом завершении процесса (включая native crash/ANR), но большой system trace намеренно не копируется.

История сессий (`SessionHistory`, report v9) живёт в памяти процесса независимо от экрана диагностики и не пишется на диск: последние 5 сессий с generation, ссылкой на профиль, тегом и протоколом сервера (адреса маскируются), временем подключения и конца, причиной конца (`user_stop`, `restart:<trigger>`, `server_switch`, `network_change`, `error:<code>`, `stop:<trigger>`, `paused`; гибель процесса неизвестна), байтами uplink/downlink, пиковой скоростью downlink, временем последнего роста downlink и кольцом из 24 ключевых событий (ручной/автоматический выбор сервера, перезапуски с причиной, решения автоматики, тревоги детектора, важные строки core-лога — собираются всегда, повторы схлопываются). Каждая причина перезапуска имеет собственный триггер (`RestartTriggers`), общий `restart` остаётся только для неизвестного текста. В `session_traffic` экспортируются счётчики текущей сессии и секунды с последнего роста downlink.

Diagnostic JSON создаётся только явной кнопкой, не содержит raw profile, package list, endpoint, внешний IP или credentials и включает app/core revision+patch SHA-256, Android/API/device ABI, non-VPN network/Private DNS, runtime resource counters, connection timeline, одну прошлую process-exit запись, последний app crash, log counters и структурную сводку effective `zapret-*` overlay. Временный файл перезаписывает предыдущий, передаётся системным Sharesheet через non-exported `FileProvider` с read grant и удаляется при следующем запуске.

Updater проверяет только Forgejo Releases Stable/Beta: при запуске приложения, из суточного `JobScheduler`-задания и по кнопке «Проверить сейчас». По `Build.SUPPORTED_ABIS` он выбирает один APK из `release-metadata-v2.json` (`arm64-v8a`, `armeabi-v7a` или `x86_64`), требует отдельный SHA-256, ограничивает HTTPS/redirect/размер и доверяет только точному хосту и пути репозитория; запросы идут с нейтральным User-Agent браузера. Маршрут выбирается без сообщений пользователю: при включённом VPN прямой запрос мимо VPN и запрос через временный VPN-маршрут идут наперегонки (второй стартует с задержкой), при выключенном — сначала прямой, VPN только после маршрутной ошибки; победивший маршрут запоминается (`updater_prefs`) и используется для загрузки. Stable скачивается сам (на сети с лимитом — только если по сети придёт не больше 25 МБ), Beta — по нажатию. Загрузка берёт из установленного APK неизменённые записи (имя, CRC-32, размеры, метод совпали), а остальное — центральный каталог, заголовки, изменённые записи и APK Signing Block — докачивает HTTP Range (до 3 параллельных диапазонов); план, разбор ZIP и склейка диапазонов — чистый Kotlin (`ZipDirectory`, `DeltaPlan`, `ApkDownloader`). Сомнение в структуре (ZIP64, другой ABI, дескрипторы данных, сервер без Range) или несовпадение SHA-256 даёт полную загрузку с докачкой `.part`. Затем проверяются package, повышение versionCode, minSdk и signing history содержимого APK, и перед установкой SHA-256 сверяется ещё раз по байтам, уходящим в сессию `PackageInstaller` (`USER_ACTION_NOT_REQUIRED` на Android 12+). Тихая попытка (одна на версию, только из фона) возможна, когда приложение не на экране, VPN выключен и установщиком по записи является само приложение; если она не довела до установки, а также во всех остальных случаях система просит подтверждение, и оно открывается только по нажатию на плашку, кнопку в настройках или тихое уведомление. Установка по нажатию всегда идёт с `USER_ACTION_REQUIRED`. Кэшированный APK удаляется после передачи установщику, отмены, ошибки и при следующем запуске; исключение — проверенный APK более новой версии, ожидающий установки (SHA-256 и подпись сверяются заново). Core никогда не скачивается отдельно: libbox меняется только вместе с подписанным APK. Legacy `release-metadata.json` сохраняется для одного переходного arm64-обновления старых клиентов.

Локальный release publisher строит CLI/AAR/APK из одного полного commit и одного tracked patchset, проверяет embedded revision и patch SHA-256,
подписывает постоянным owner-only ключом и публикует три одно-ABI APK, checksums,
metadata и release notes в Forgejo. APK с чужим ABI, отсутствующим `libbox` или debug symbols отклоняется. Assets существующего tag не заменяются. Порядок создания и
восстановления офлайн-ключа зафиксирован в [SIGNING.md](SIGNING.md).

Ссылки находятся только в «Настройки → Сообщество»:

- [Zapret KVN](https://t.me/bypassblock)
- [Zapret VPN](https://t.me/vpndpi)
- [VPN Discord YouTube](https://t.me/vpndiscordyooutube)
- [Zapret VPN bot](https://t.me/zapretvpns_bot?start=kvnand_docs)

### Группировка списка серверов

Вкладка «Серверы» делит сервера на папки по уровням, которые выбирает пользователь (решение владельца 2026-11-27): «Страна», «Сервер», «Протокол», до трёх вложенных. Режим — одна строка в `ui_settings` (`server_grouping`): `auto` (прежнее поведение: страны только в длинной группе), `none` (плоский список) либо уровни через «+», например `country+server+protocol`; негодная строка читается как `auto`. «Сервер» — собственное имя провайдера, а не догадка по IP: `ProviderName` (`core/ui-model`) — точный порт `xray_fluent/profiles/server_naming.py` приложения на Python (тег v0.8.146), и тест сверяет его с результатом Windows-версии на 1953 настоящих именах владельца (`provider_names.tsv`), в JVM и на устройстве. Регулярные выражения не используют `UNICODE_CHARACTER_CLASS`: движок Android (ICU) бросает на нём исключение, а JVM-тесты его принимают. Папки строит чистая функция `buildFolders`, список разворачивает `buildServerList`; ключ папки хранит весь путь, поэтому один сервер в двух странах — две папки со своим раскрытием. Поиск и фильтр показывают результаты плоско. Меню «⋮» → «Группировка» открывает выбор режима и «Свой порядок…».

## План реализации

Каждый этап должен оставлять собираемое приложение и не начинать следующий до своего gate.

### Этап 0 — воспроизводимая основа

- создать один Compose `app` с minSdk 26;
- настроить Material 3, fallback palette и четыре нижние вкладки;
- добавить CI-сборку pinned libbox/CLI и проверку revision;
- запускать `sing-box check` для всех эталонных JSON;
- зафиксировать `Libbox.SetMemoryLimit(false)`, release `Debug=false` и bounded log на 256 строк.

Gate: debug APK собирается локально и в CI; revision ядра совпадает.

### Этап 1 — хранение и минимальный импорт

- `ProfileStore`, metadata index и `AtomicFile` backup;
- импорт raw JSON из файла/буфера;
- список профилей и raw editor;
- `CheckConfig()` без запуска VPN.

Gate: JSON round-trip сохраняет неизвестные extended-поля; backup восстанавливается.

### Этап 2 — вертикальный VPN slice

- global per-app picker/include mode;
- foreground `VpnService` и один lifecycle owner;
- один Android process, без второго VPN/daemon service;
- platform adapter, protect callback, один TUN;
- подключение одного валидного JSON-профиля;
- постоянное уведомление и полный stop/revoke cleanup.

Gate: выбранное приложение проходит через TUN, контрольное невыбранное не появляется в TUN.

### Этап 3 — DNS и отказоустойчивость

- underlying network monitor;
- Android bootstrap resolver и LKG;
- четыре DNS-режима;
- port-53 hijack, fallback/sequential над UDP/TCP DNS узла;
- captive portal, strict Private DNS preflight;
- health-check state machine.

Gate: Android device matrix из DNS ADR; мёртвый DNS никогда не оставляет активный TUN.

### Этап 4 — маршрутизация

- экран с карточками «Область VPN» и «Правило трафика»;
- presets и читаемый effective summary;
- packaged `.srs` + manifest/hash;
- действия proxy/direct/reject;
- DNS + route block;
- advanced include/exclude mode и JSON rules.

Gate: Routing ADR matrix, RU/non-RU IPv4/IPv6, selected/unselected apps и block fixture.

### Этап 5 — полный импорт и подписки

The addresses of subscriptions change when they are blocked, the person presses nothing (owner 2026-12-29). `fallback-domains: a, b, …` in an answer of the
subscription (contract with c_fi3q7ol4c1) lists every name the service answers under, at most eight, the living ones first; it replaces the stored list, without the
header the list stays. The stored link is asked first, the next name after 3 s of silence or a failure, the first answer wins (`SpareNames.race`); the name that
answered instead is asked first next time, for the life of the process. The answer always belongs to the stored link. `new-url` / `new-domain` move the link only when
the new address has answered THIS device. A 403 «the subscription has ended» is an answer and ends the asking, its names count too. The doors `/devices/v1/…` go
under the same names; the same link under another name is no changed link. A failure is reported as `app_error` step `subscription` (schema 4): `host` (our own
service only), `spare` helped | failed | none, `spare_host`, `direct` (how the way past the VPN ended); it is told also when a spare name helped, and not when
there is no network under the VPN. `route` = `tunnel` only means that a VPN was on. Tests: `SpareNamesTest`.

- QR scanner, URL и connection URI parsers;
- subscription groups и ручное обновление;
- понятный preview результата без автоподключения;
- популярные package suggestions без TikTok;
- предупреждение о `urltest`/NTP/remote rule-set/external Clash/verbose log/keepalive в импортированном JSON.

Реализация хранит refresh URL отдельно в `noBackupFilesDir/subscriptions/index.json`:
`profiles/index.json` остаётся UI-only и не получает token/credentials. Parser создаёт
настоящий sing-box JSON сразу; transient import candidate не становится вторым
источником routing. QR использует отдельную неэкспортируемую Activity и запрашивает
CAMERA только после явного действия. Ни updater, ни subscription refresh не имеют
фонового scheduler.

The subscription link follows the bot (owner 2026-12-21: «чтобы само KVN тоже обновляло все подписки, без участия человека», «речь ТОЛЬКО о наших подписках!»; on since the doors of the service are public, 2026-12-26, `LinkDevices.LIVE`; the live run is `LinkDevicesLiveInstrumentedTest`: `bind`, a change of the links, `follow`). A person who changed the link in the bot left the app with an address that answers 404. Now the app is bound to the person once, by the link that works at that moment, and asks for the working links before a refresh.

- Whose: only a link of our service, that is its address has the service's shape (`OurLink`) AND its last reply carried `zapret-vpn-service`. The doors are on the host of the link itself, a foreign subscription is never told to anyone.
- Doors: `POST /devices/v1/bind` with the link and the platform, the answer is a key of this device; `GET /devices/v1/links` with the key, the answer is the person's working links. Neither an install id nor a KVN code nor the phone's model is sent. Through the VPN first, then directly, no redirects.
- Rules (`LinkDevices`, pure, held with Windows to `shared/link-devices-cases.json`): the link the app has wins while it is in the answer (compared without the name after `#`); otherwise the same product and slot; when no slot is known, the only link of the product; otherwise the stored link stays, because a product or slot missing from the answer is not a removal.
- Where: `LinkFollowingFetcher` wraps the subscription fetcher, so every way to refresh has it. The new link takes over the profiles, the service mark and the interval of the old one, the old link is no backup.
- 401 `revoked` (taken off in the bot): the stored link goes on while it works, the same link does not bind the phone again, and when it dies the person reads what to do. 401 `unknown` (the service forgot the key): a link that still works binds the phone again. 409 (thirty devices): no binding, asked again after 6 hours. 403 `access_lost`: «Подписка закончилась», the servers stay. Anything else changes nothing.
- The key lies in `subscriptions/link-devices.json` under the hash of the link, encrypted by a key of the Android key store. A phone whose key store does not work is never bound: otherwise each start would add a device to the person's list.

Точный core содержит Clash subscription parser, но текущий libbox AAR его не
экспортирует. Kotlin YAML parser намеренно не добавляется: подробная семантика,
кандидат Hysteria v1 и критерии возврата описаны в
[политике форматов импорта](IMPORT_FORMATS.md).

Gate: malformed input не меняет существующие профили; секреты не попадают в UI/log.

### Этап 6 — продуктовый минимум

- главная карточка, IP, ping, session timer и график;
- lifecycle-gated `CommandStatus` 1 Гц; без `CommandConnections` и live-speed notification;
- диагностика/redacted share;
- тема, сообщество и About.

Gate: полный пользовательский путь «установил → импортировал → выбрал приложения → подключился → отправил диагностику».

### Этап 7 — updater и Forgejo Release

- Stable/Beta check при запуске, раз в сутки и вручную; фоновая синхронизация подписок не используется;
- checksum/package/version/signing-history validation до installer;
- подписанные exact-core `arm64-v8a`, `armeabi-v7a`, `x86_64` APK, metadata, SHA-256 и notes;
- same-key upgrade с сохранением app-private данных.

Updater находится в отдельном `app-updater` library-модуле. Маршрутную ошибку (сеть, блокировка, 5xx)
он гасит молча: при включённом VPN прямой запрос и запрос через временный VPN-маршрут идут наперегонки,
при выключенном VPN временный маршрут включается только после прямой неудачи и только из интерфейса
(фоновое задание VPN не запускает). `app` временно перезапускает/поднимает текущий VPN с runtime-only
правилом для package Zapret KVN и хоста Forgejo. После операции предыдущее состояние VPN восстанавливается даже
при отмене; stored JSON и трафик других приложений не меняются. Отдельного VPN service и постоянного правила
нет; единственный планировщик — суточное `JobScheduler`-задание проверки.

Gate: битый/прерванный/чужой/downgrade APK не запускает installer и не оставляет cache.

### Этап 8 — выпускная матрица

- выполнить весь список «Потом проверить» ниже на реальных устройствах;
- сохранить результаты, версии ОС, модели устройств и сырые замеры как release artifact;
- перенести в канонические решения только выводы, прошедшие критерий соответствующего пункта.

Gate: APK не выпускается при failed fixture, instrumented test, ABI/revision mismatch или провале обязательного release-gate энергии.

## Текущая проверка

Локально реализованы Этапы 0–7:

- 7/7 JSON приняты CLI, собранным из точного commit;
- 7/7 приняты compatibility release CLI;
- [Android WireGuard ClientBind fixture](../testdata/routing/wireguard-android-client-bind.json),
  SHA-256 `822dcc9c6a138418b8adc51be44260ac3ff0dceb10187506e1506a5c710974c7`,
  фиксирует Android WireGuard endpoint, health-route и раздельные TUN/endpoint MTU;
- `go test ./dns/... ./route/rule ./experimental/libbox` проходит; наш воспроизводимый audit test дополнительно проверяет exact pinned fallback success/error/hang/RCODE внутри исходного Go package;
- Gradle-проект с направленными library-модулями собирает одно-ABI debug и R8 release-матрицу; каждый APK содержит ровно один ABI, один process и один `VpnService`;
- 165/165 JVM unit-тестов проходят, включая DNS/routing/import/updater/signing,
  Always-on policy и полную блокировку приложений;
- полный текущий набор 67/67 Android instrumented-тестов проходит на AVD API 36; API 26
  прошёл предыдущую матрицу 66/66 и security delta 3/3, API 29 — 66/66; API 29/36
  дополнительно прошли 100 connect/stop и 50 Wi-Fi/cellular transitions;
- API 36 AVD прошёл 16 performance-сценариев по пять повторов: невыбранные 8 MiB дали median TUN=0, System Trace/batterystats/raw metrics сохранены, а `mixed`, MTU 9000 и GCPercent 100 оставлены без изменений по порогу 5%; физическая энергия не считается доказанной;
- same-key upgrade probe на API 26/36 сохраняет настоящий профиль, active id, DataStore и allowlist между versionCode 701001→701002; Android отклоняет downgrade и APK с другим ключом без потери данных;
- подписанный R8 release bundle с временным тестовым ключом локально прошёл `apksigner`, package/version/core metadata и SHA-256 consistency; постоянный production key и внешний Forgejo Release остаются действиями владельца;
- отдельный debug-only adb probe на API 26/36 подтверждает hard process contract: после смерти процесса Android снимает service/TUN/core и новый UI показывает `Stopped`, а следующий connect создаёт ровно один экземпляр; receiver отсутствует в release manifest;
- exact CLI проверяет packaged RU domain/IP `.srs` на RU/non-RU domain, IPv4 и IPv6; manifest закрепляет источник, commit/license и SHA-256, а installer атомарно восстанавливает повреждённый asset до запуска VPN;
- exact core benchmark: загрузка `.srs` 1 114 мкс/758 624 allocation bytes, lookup 329 нс/op, 1 104 B/op и 2 allocs/op; полный Android debug-прогон дал cold connect 41/63 мс и 2,5/7,5 мс CPU на flow на API 36/26 без продолжающегося роста PSS;
- в каждом lifecycle-цикле внутренние счётчики PFD/TUN, adapter, callback и libbox instance возвращаются в ноль; process FD/thread trend не показывает продолжающегося роста;
- Markdown, локальные ссылки, fixture hashes, lint и полный локальный аналог CI проверены;
- P12–P14, физическая/энергетическая часть P15 и обязательный release-gate энергии на устройстве ещё не выполнены.

Эти результаты закрывают локальные автоматизированные Gate 2/4/6/7, но не закрывают физический Gate 3 и выпускную OEM/energy matrix: ещё нужны настоящий captive portal, IPv6-only/NAT64, blocked-DNS/LKG/DNS узла и повтор per-app/routing на физических сетях/устройствах. Они также не заменяют внешний Forgejo Actions run, постоянный signing key и фактически опубликованный Release. Приложение нельзя считать готовым к выпуску до этапа 8.

## Потом проверить — открытые вопросы

Это единственный список недоказанного. Пункты ниже **не являются принятыми решениями** и не разрешают ИИ заранее добавлять переключатели, новые слои, зависимости или fork ядра. До получения измерений сохраняются канонические defaults выше. После теста результат переносится в соответствующую ADR, а пункт отмечается закрытым с датой, устройствами и ссылкой на лог.

| ID | Что пока не доказано | Как проверить | Что делать до результата |
|---|---|---|---|
| P1 | Реальная per-app изоляция на всех целевых API/OEM | API 26, 28, 29 и актуальный Android: выбранное приложение видно в TUN, невыбранное не видно; отдельно shared UID, удаление package во время запуска, Always-on/Lockdown | Использовать include allowlist; при пустом/ошибочном списке не запускаться |
| P2 | Какой userspace stack быстрее именно на наших устройствах | Одинаковые TCP/UDP/QUIC сценарии для `mixed` и `system`: throughput, CPU, RAM, connect time, потери и стабильность на Wi‑Fi/mobile | Оставить поле `stack` пустым, то есть upstream `mixed`; не показывать выбор в обычном GUI |
| P3 | Отсутствие OEM/операторских проблем у default `1500`, а для userspace WireGuard — `min(1500, endpoint MTU)` | Проверить IPv4, IPv6, NAT64, QUIC, крупные загрузки, PMTU/fragmentation и смену Wi‑Fi/mobile; отдельно A/B WireGuard 1280 ↔ core 9000 | Оставить вычисляемый runtime MTU с явным откатом «По профилю»; менять только по воспроизводимой регрессии |
| P4 | Цена безусловного Android owner/process lookup в pinned core | Профилирование connect latency, CPU и throughput с текущим core; отдельная экспериментальная сборка без lookup допустима только для сравнения | Не форкать ядро. Patch рассматривается лишь при повторяемом существенном выигрыше и полном повторе матрицы |
| P5 | Реальное поведение DNS на Android/OEM | Private DNS off/automatic/strict working/broken, captive portal, заблокированный system DNS, DNS узла через proxy, port-53 hijack, DNS/HTTPS health-check | Следовать fail-close DNS ADR; системные настройки не менять и strict Private DNS скрыто не обходить |
| P6 | Сетевой lifecycle без гонок | Wi‑Fi ↔ mobile, потеря underlying network, быстрые callback bursts, reconnect 8–10 секунд, LKG fresh/stale, revoke, kill process и повторный старт | Один generation token, один service-lock и идемпотентный stop |
| P7 | Production RU/domain/block rule-set | Выбрать источники и лицензии, закрепить commit/hash, собрать настоящие `.srs`, проверить RU/non-RU IPv4/IPv6, память, cold start и повреждённый asset | Эталонные fixtures считать только schema/graph тестами, не production-базой |
| P8 | Практическая граница domain block | Стандартный DNS, кэшированный ответ, direct IP и приложения со встроенным DoH; TCP/UDP/ICMP reject | Не обещать firewall. Для гарантии IP-блокировки требовать IP/CIDR set; глобальный sniff не включать |
| P9 | Android/libbox lifecycle и ABI release build | Собрать AAR/APK из exact commit для выбранных ABI; проверить PFD ownership, `protect(fd)`, cancel/revoke, process death, отсутствие утечек fd/threads и совпадение embedded revision | Не выпускать APK только на основании CLI/unit-тестов |
| P10 | Достаточность диагностики и redaction | Экспорт конфигов всех поддержанных типов; проверить удаление UUID/password/token/URL credentials и возможность воспроизвести ошибку по очищенному файлу | Не логировать исходные секреты; подробный экспорт только по действию пользователя |
| P12 | Idle CPU и энергия ещё не измерены | Сценарии 1–8 из release-gate на слабом API 26 и современном устройстве; пять повторов, одинаковые условия | Никаких polling/wakelock/jobs; один process; managed background полностью event-driven |
| P13 | Цена status/traffic tracking и bounded logs | Сравнить главную видимую/закрытую, status 1 Гц/выключен, diagnostics stream закрыт/открыт; измерить CPU, allocations и GC | Только totals на главной; никогда не подписываться на connections; log stream только в диагностике |
| P14 | GC=100 против GC=10 и риск памяти | Сравнить CPU, GC count/pause и PSS/RSS под длительной TCP/UDP/QUIC нагрузкой | `SetMemoryLimit(false)`; менять только при доказанном OOM и выигрыше без роста энергии |
| P15 | Цена надёжного DNS fallback на физических устройствах | Cache burst и уникальные имена; сравнить принятый `parallel` с `sequential` по энергии и запросам, не возвращая заведомо сломанный hang-path | Managed default `parallel`; кэш 4096; без периодических проверок и plaintext fallback |
| P16 | Стабильность нового Android WireGuard/AWG data-plane | Test 23 доказал старую неисправность после handshake; проверить новый split engine во всех DNS-режимах, затем длительную сессию, mobile/network switch и IPv4/IPv6-capable profiles | Один Android TUN и pinned patch; до физического теста исправление не объявлять подтверждённым |

Критерий для P2–P4 и P12–P15: одного удачного speed test недостаточно. Нужны минимум пять повторов на слабом API 26 устройстве и одном современном устройстве без регрессии DNS, IPv6, QUIC и стабильности. Разница менее 5% не оправдывает усложнение архитектуры.

## Источники мастер-плана

- [Android: per-app VPN contract](https://developer.android.com/develop/connectivity/vpn)
- [Android: Power Profiler/ODPM](https://developer.android.com/studio/profile/power-profiler)
- [AndroidX Macrobenchmark: PowerMetric](https://developer.android.com/reference/androidx/benchmark/macro/PowerMetric)
- [Android PackageManager: APK/signing contract](https://developer.android.com/reference/android/content/pm/PackageManager)
- [Android SigningInfo: rotation and multiple signers](https://developer.android.com/reference/android/content/pm/SigningInfo)
- [Android installer intent contract](https://developer.android.com/reference/android/content/Intent#ACTION_INSTALL_PACKAGE)
- [Forgejo API](https://forgejo.org/docs/latest/user/api-usage/)
- [Pinned core: Android memory/GC policy](https://github.com/shtorm-7/sing-box-extended/blob/ff11f007ec798136a5de258f947a4f34011a37ea/experimental/libbox/memory.go)
- [Pinned core: status/log command server](https://github.com/shtorm-7/sing-box-extended/blob/ff11f007ec798136a5de258f947a4f34011a37ea/daemon/started_service.go)
- [Pinned core: internal Clash API creation from PlatformLogWriter](https://github.com/shtorm-7/sing-box-extended/blob/ff11f007ec798136a5de258f947a4f34011a37ea/box.go)
- [Pinned core: traffic manager](https://github.com/shtorm-7/sing-box-extended/blob/ff11f007ec798136a5de258f947a4f34011a37ea/experimental/clashapi/trafficontrol/manager.go)

## Проверка соединения (path test)

Заказ владельца 2026-11-29 (случай молчащих фронтов timama/timentry: TCP открывается, рукопожатие никто не читает, и нельзя было отличить сеть телефона от сервера). Кнопка «Проверить соединение» есть на странице «Диагностика» и под ошибкой запуска. Она собирает ОДИН полный журнал (текст и JSONL), который отдают целиком.

- **Правило владельца: проверка идёт теми же клиентами, что и подключение.** Шаг «настоящий клиент» запускает stock `libnaive.so` (сетевой стек Chromium) с теми же флагами `--listen=socks://… --proxy=https://… --log=`, но с ПОДДЕЛЬНЫМИ случайными учётными данными (`NaiveClientProbe`). Рабочий сервер отвечает на поддельный вход HTTP-ошибкой (`ERR_TUNNEL_CONNECTION_FAILED`): это успех, туннель с настоящим видом клиента поднялся. Своих ClientHello, отпечатков и «вариантов камуфляжа» у проверки нет: иначе клиент работал бы одним образом, а диагностика другим.
- **Контроль.** Платформенный TLS (Conscrypt) и контрольный хост (`cp.cloudflare.com`) отделяют «сеть режет всё» от «режется только вид клиента».
- **12 попыток.** Раунд идёт тремя шагами рядом (TCP, платформенный TLS, настоящий клиент). Явно здоровый хост останавливается после 4 чистых раундов, нечистый проходит все 12: так «3 из 12» (перегруженный фронт) отличается от «0 из 12» (постоянное правило). Вердикты: `ok`, `silent_after_tcp`, `reset_after_tcp`, `intermittent`, `fingerprint_dependent`, `control_also_fails`, `tcp_blocked`, `dns_failed`, `not_run`.
- **Журнал** `diagnostics/pathtest/PathTestLog`: хосты скрыты стабильным `ep-…`, настоящие имена только по отметке «Показать имена серверов» на этот запуск; ни учётных данных, ни ключей, ни ссылок подписок. Последний журнал лежит в `noBackupFilesDir/path-test` и едет внутри следующего архива диагностики (`path-test/last.txt`, `last.jsonl`).
- **Известное отличие от работающего клиента:** в соединении TCP-ногу naive ведёт через loopback-форвардер ядра (`--host-resolver-rules`), проверка запускает naive напрямую. TLS, а значит и отпечаток, в обоих случаях у naive; различие пишется в заметки журнала.
- **Покрытие:** шаг настоящего клиента есть только у naive. Для остальных протоколов проверка даёт DNS и TCP и честно пишет `not_run`.
- Проверено на настоящих данных (эмулятор, stock `libnaive.so`): 3 рабочих хоста `tunnel_up` 4/4, timama и timentry `ERR_TIMED_OUT` и молчащий платформенный TLS, вердикт `silent_after_tcp` 0/4.

## Torrents never go through the servers (core patch 0061)

Owner 2026-12-25 23:34: torrents stay past the VPN, one that got into it anyway is refused at once by its handshake, without a message, with one line in the journal. `TorrentRefusal` is the last step of the runtime config, it reads which rules send traffic to a server, whoever made them.

1. The programs made for torrents (16 names, each found in Google Play or F-Droid) go directly, before the first road a torrent could take to a server. This is what works.
2. Before every rule that sends traffic to a server, and before the end of the list when the rest goes there, stands its copy with «and it is a BitTorrent handshake over TCP» that refuses. A torrent the rules send directly is not touched. A rule about names only, or about ports below 1024, gets no copy.
3. To see the handshake the core reads the first bytes (`sniff`, only `bittorrent`, at most 50 ms) of TCP to ports from 1024 up that are about to go to a server. This is not a global sniff: sites and mail are not read. Measured on the real core: a program that speaks first loses nothing (0.4 and 0.9 ms), a server that speaks first on a high port answers 53 ms later.
4. UDP is not judged: the core's test of uTP is one version digit and a length, a game or a call can look like it.

Honest limit, measured 2026-12-26 with two real aria2 clients through the core: an open handshake was refused 20 times of 20, and the client itself downloaded its file, because torrent clients encrypt the handshake by default and then nobody can recognise it. The handshake is the net under the list of programs, not the wall.
The journal line is the core's: `torrent refused: N connections`, the first at once, then the sum at most once a minute.

## A browser request ends once (core patch 0062, since 0.7.29)

The app's own requests (subscription, its services) go through Chromium's network stack inside the core, `common/browserfetch`. Two faults of the
`RoundTripper` of cronet-go ended the whole app, found from six field records of 2026-12-26 and repeated on Linux and on an emulator:

- A refused redirect (https to http) counted a WaitGroup down twice: `panic: sync: negative WaitGroup counter`, every time. The tombstone says
  only SIGABRT in `runtime.raise`.
- Every command of the engine ran in a goroutine of its own, so «canceled» could overtake «response started»: the late one used a destroyed request,
  `pthread_mutex_trylock called on a destroyed mutex` or SIGSEGV. A canceled read also left the engine writing into memory Go had given away.

`exchange.go` replaces it: one queue runs the commands in the order the engine gave them, the last callback alone destroys the request, the buffer
belongs to the engine and the bytes are copied out. Measured on Linux with the real engine: the old code died in 16 of 16 runs within a second or two,
the new one took 150 000 requests canceled at any moment, 0 data races. Windows does not have this code.

## The server gate (core patches 0059 and 0060, since 0.7.25)

Owner 2026-12-25: the app must not flood a server. Two cases of one evening: a PC without a network dialled its server 1610 times in 13 s, and
one person held 2019 connections to one entry. With a protocol that is not multiplexed every connection of a program is a TLS handshake.

Every native core reaches its server through an outbound of sing-box, so there is one gate for all, `common/servergate` in the core. The app
marks the outbounds that reach a server over TCP (`ServerGate`, field `server_gate`); Hysteria, TUIC and WireGuard keep one UDP session, Naive
has its own gate (0042, 0046).

- 300 new connections at once and then 30 a second, 100 that have not heard from the server yet, 600 open. The rest wait, nothing is refused.
  Real peaks (journals of the owner: the phone, and six hours of the PC): 108 in a second, 236 in 5 s, 701 in 30 s, 151 open.
- All 600 places taken and a new connection waits: the connection that has been quiet longest is closed (at least 15 s without a byte), one for every
  waiting one (patch 0060). A page of the person does not wait for a program that keeps connections it does not use.
- Five failures in a row without a word from the server: one connection asks, the pause grows 1, 2, 4 .. 15 s, spread by half; those that
  waited hear its outcome. A failure counts only when the server spoke to nobody since that connection started.
- Another network, or a new start: one connection asks within a second, at a random moment, so that everybody who comes back does not dial at once.
- The runtime log gets one line a minute at most, and only when somebody waited: `server gate <address>: …`.
- Dead connections need no cleaner of our own, measured 2026-12-26 with the real Xray 26.12.22 and a real WebSocket line behind a relay that can freeze: the program closed its connection, 0 left at the server after 3 s;
  the server vanished and the program left, 0 within 2 minutes;
  the server vanished while the program waited for an answer, Xray closes them after 5 to 10 minutes (seen between 540 and 590 s: its idle timer looks once in 300 s), and the gate closes the longest quiet one earlier when all places are taken.
  A shorter idle limit is refused on purpose: push channels stay quiet for minutes, closing them would make more connections, not fewer.

## The first word of an entry (core patch 0077, since 0.7.50)

The server side, 2026-12-31: of 4751 clean starts in three days no report said when the entry had first answered, so «the attempt never reached the
entry» and «it reached it and vanished» looked the same. The field `entry_answer_ms` was in the contract (schema 7) and nobody filled it.

- What it is: the first byte (a packet for UDP) from the server of the line, counted from the beginning of the check of this attempt, on any
  connection, one kept from before included. Written for a failure too. **Absent = nothing came.** Before 0.7.50 an absent field meant nothing.
- Where it is taken: `common/entryanswer` in the core, called by the reads of the native cores: Xray (VLESS, VMess, Trojan, UDP transports too),
  the forwarder of Naive, the packet socket of Hysteria and of WireGuard/AmneziaWG; for the protocols of sing-box itself by the server gate, at the
  address. After the first byte it costs one load per read; nothing runs by itself.
- The app: `CoreSession.watchEntry` at the beginning of `SessionHealthVerifier.verify`, `entryAnswerMillis` when the attempt ends; one line in the
  runtime log. Measured with a real VLESS line: the entry after 890 ms and the site after 1461 ms, the next request 203 and 212 ms.
- It does not say whether the SYN or the answer was lost.

### The steps of an attempt (core patch 0088, schema 9)

Asked for on 2027-01-01: on one entry the first attempt of a phone after a pause failed 13 to 16 points more often, on Wi-Fi and mobile alike; TCP
opened and no report said what followed. `EntrySteps` in `attempt`: sockets started, TCP open, bytes of the hello, first answer, end of the hello, whose
hello it is, or «an old connection». One connection, the first that opened; the clock of `entry_answer_ms`. The end of the hello is seen from outside: the
client speaks again after the first answer. The apps never dial an entry by themselves before «Подключить». Measured the same day: the hello of NaiveProxy
is the same on Windows and Android (1974 to 2070 bytes, two TCP segments, X25519MLKEM768), a VLESS line sends 1937 to 1940 bytes.
Live at the intake since 2027-01-01 11:22 MSK (`ReportChecks.entryStepsLive`).

### No empty connection to the entry before the real one (0.8.5)

Until 0.8.4 every start of a TCP line first opened a connection to the entry and closed it without a byte, to see whether the remembered address still
answers. Windows never did that. On the entry Rumax the first attempt after a pause failed in 40 % of the starts of Android and in 3 % of Windows (the server
side, 2027-01-01): an empty connection looks like a scan. Its only use was the choice of the address, and a start went on even when it failed. Now
`AddressPlan` chooses: a remembered address up to an hour old is used at once, one up to a day old gives way to a fresh answer that comes within 700 ms, and
DNS that is silent leaves the remembered one (up to a week). After a start that did not succeed with a remembered address the next one asks, however young the address is. False addresses are excluded by the certificate of the server, as before. `BlockProbe` after a
FAILED start still asks the entry, with its old limits. Test: `NetworkDnsInstrumentedTest` counts the connections the entry sees before the core: none.

## The way back to the person's own server cuts nothing (0.7.52)

Until 0.7.51 the return after a failure (`FailbackPlan`: 3 min ±25 %, then 5, 10, …) switched the selector and with it closed every open connection. In
the reports of 2026-12-30/31 the stay on the replacement had a sharp peak at 150-240 s (91 returns, 66 of 1163 installs) and a second one at 300 s, the
5-minute back-off after a second failure; people wrote «3 мин. работает, потом отвал на 5-15 секунд». Now the app asks the core for
`keepConnections` first (core patch 0054): new connections go to the pick, a call or a download lives on where it began. A core that does not promise
it is asked again in a minute, nothing is cut. The promise ends with the move: a server that fails right after it is left with everything closed.
Proof: `FailbackInstrumentedTest`, a download of 24 MB over the replacement through the whole return. The Windows twin: `ReturnToPickAsync`.

## What the app's own moves leave open (0.7.53)

- The speed check (`SlowServerSwitch`) and slow YouTube try another server for some seconds. The open connections live on through the trial and the way
  back; after a move the downloads of the slow server are closed and asked again, a UDP talk that is no QUIC and no DNS stays (`TalkFlows`).
- A check site that refuses is an answer (`VpnLivenessProbe`): 9 of our 19 exits get 403 «Just a moment…» from cp.cloudflare.com (2026-12-31). Counted as
  silence it was one of the three sites of the sick-exit check for ever, and one slow answer more took a working server out for an hour.

## What may close a live connection (0.7.54)

Owner 2026-12-31: «Связь рвать ни в коем случае нельзя никогда». Only the person, a dead other side, the ended right of the person or a machine that goes down.

- A line that does not answer is left with its living flows open: `CoreSession.leaveDeadServer` closes what got nothing for 15 s, so that programs ask again.
- A UDP talk may be silent for five minutes (`UdpPatience`, the last step before the core). sing-box closed STUN after 10 s and DTLS after 30 s: the beginning
  of every call. On Windows a call quiet for 15 s got no answer any more without it.
- A line is checked by four sites of four owners (`CheckSites`, fixed at the start of a session with their routes; another list may come in
  `zapret-check-sites`). An exit is sick when all but one say nothing, twice.

## The next generation of the same rule (0.8.0)

- Xray closed every connection where nothing went either way for 300 s; now the limit is a day (core patch 0083, `protocol/xraycore/config.go`, the policy of
  level 0; the 600 s in `app/policy/manager.go` are only for level 1). A dead side is found by TCP keep-alive and by the program itself. The server has a limit of its own:
  measured 2026-12-31, a silent connection is closed there after 3 to 6 minutes (ticks of 180 s, whatever the app says), so people gain only when that is raised too.
- An entry that restarts (`state` {"word":"reboot","at":unix s} of a line in `zapret-server-ids`): `PlannedRestart` says when to go (10 to 5 minutes before, every
  app at its own moment), `ServerSwitchCoordinator.leaveRestartingTick` moves the new connections to a spare line that answered. Also from a line chosen by hand;
  the choice is kept, the way back opens 30 minutes after the restart. Only while the screen is on (no timer of our own); with the screen off the alarms of the core do it.
- A changed setting asks before it cuts (`SettingRestart`, every `VpnController.restartIfConnected` goes through it): more than 160 KB in the last minute = the question,
  «Когда станет тихо» = the start comes with the first quiet minute, several settings are one start. What the app wants for itself waits without a question.
- A restart with another TUN (a changed list of programs, routes, DNS) closes the old TUN right after the new one is created and before the core listens
  (`RestartHold.replaced`): both have the same address, and Android destroys every socket on an address that ends. From 0.7.39 to 0.7.54 that was the listening
  socket of the new core, and every TCP connection was refused until the next restart. Proof: `LineVerdictLiveInstrumentedTest#aRestartForASettingLeavesAWorkingConnection`.
- A line that loses connections (`state` {"word":"drops"}): one hint on the main page for every time the word appears (`DropsHint`). The app counts nothing itself.

## The person's own history of breaks and the quality of a line (0.8.1)

Owner 2026-12-31: «чтобы и запрет квн … всё это хранило и показывало у себя». `BreakHistory` keeps thirty days on the phone: breaks of 5 s and more one by one, those of 2 to 5 s
as a number of the day. The core tells each long break with its moment (core patch 0084, `each` in the report of `linepause`, taken once a minute as before); a server the app
left is joined to the same break. «Пропал ваш интернет» only with a proof (nothing past the VPN answered either), otherwise «Причина неизвестна». Quality is the service's word
alone (`quality` in GET /v1/lines, `LineQuality`): people with a break of 100, never breaks an hour; older than an hour = «нет свежих данных».

The history leaves the phone only by the button «Отправить в поддержку» under the list (0.8.3): `breaksToSend` makes one complaint «Теряет соединение» for each line of ours, ten at
most, without a line where only the network of the person was missing; the form is in `docs/CLIENT_REPORTS.md`. The short pauses are kept by line since 0.8.3; a day of an older version
does not say whose they were, then `short_30d` is absent («not known»).

## IPv4 only for apps without a restart (`AppsIpv4Mode`, 0.8.3)

Owner 2026-12-31: a live connection is never cut by us. A session that began on a server with IPv6 and moved to one without it (by hand, by a planned move away from a server that restarts,
by the wish of the service, by a dead line) was started again right after the move, because its DNS went on giving IPv6 addresses. Now both forms stand in the runtime config from the
beginning: «no AAAA» as the first DNS rule and the refusal of public IPv6, both with `clash_mode: kvn-ipv4`. `ensureIpv4Policy` gives the core one command (`setClashMode`), which closes no
connection and clears the DNS cache; on the way back the mode is `Rule` again. A profile with a DNS of its own («From JSON») keeps it
word for word and gets only the route half, exactly what the restart changed there. The core keeps its mode on the disk, so every session says its mode once at the start. Not prepared, so the
move stays a restart: a profile with `clash_mode` rules or a `default_mode` of its own, our DNS with rules that hold the core's old mode (`DnsRuleStrategy.newMode`). Proof on real servers:
`aMoveToAServerWithoutIpv6RestartsNothing`. Windows: `Ipv6Refusal.Prepare`, `ConnectionService.TellFamilyAsync`.

## A change of the network keeps the session (0.8.4)

Until 0.8.4 every change between Wi-Fi and the mobile network was a new start of the core. The core follows the change by itself (`AndroidPlatformAdapter.startDefaultInterfaceMonitor`), so
`NetworkRestartPolicy.mayKeep` asks only whether the config holds something of the old network: a strict Private DNS, a login page, another answer to «has the network IPv6» (what apps are told,
the family the server is dialled over), a WARP entry, another profile for the home network. If not, one real request goes through the line (4 s at most) and the session is adopted by the new
network; without an answer the session is started again as before. Emulator, six changes, VLESS: no new start instead of six, the line answers after 0.7 to 1.0 s, the longest wait for a page
2.1 s instead of 2.9 s (median; the measurement itself cannot see less than about 2 s). Open connections still end: the core closes all of them when the interface changes
(`NetworkManager.ResetNetwork`). Those over Hysteria 2 and AmneziaWG could survive it with a core patch on both platforms. Test: `aChangeOfTheNetwork`.

## Short breaks of a line (`line_pauses`, core patch 0081)

Owner 2026-12-31: «системы должны даже короткие обрывы находить»; until then a silence was seen from 23 s on. The core counts them in the byte counters
of the connections (`common/linepause`): no timer, a break is told by the first byte after it.

- A break is a conversation (ten portions each way in two seconds, as a call) that gets nothing for 2 s or more while it goes on sending; or two streams
  and three requests that wait together while nothing comes for any stream of the line.
- Not a break: a long upload, one slow site, a sleeping phone (the sender was silent too), a change of the network (`linePauses(newNetwork = true)`).
- The witness is a connection of a program past the VPN; the home network is none. On Android most breaks have no witness (`beside_unknown`).
- `CoreSession.readPauses` takes the sums once a minute with the sample of the flows that is taken anyway (screen on), writes one line in the runtime log
  when there was a break, and `LinePausesTracker` tells one record an hour. With the screen off the core goes on counting, the sums wait.
- The record goes out only while `ReportChecks.linePausesLive` is on. The Windows twin: `Reports/LinePauses.cs`.

## Lines only the person may choose

The line «🇷🇺 Сайты РФ · <вход>» (owner 2026-12-27) has a Russian exit without any bypass: banks and state sites open there, YouTube and ChatGPT do not. For a person in Russia it is the fastest one by the ping, so the app never takes it by itself.
In the line's entry of `zapret-server-ids` the service sends `egress_scope` = "ru_only" and `note` {code, short, full}; the app has no words of its own. `LineScopes` answers for a tag, `LineNoteStore` keeps the last reply (`subscriptions/line-notes.json`).
Not taken: a replacement after a failure, a faster server, a server for a service (a pin of the person holds), the first server of a new profile and the one after the chosen server left the list. Once the person chose it, neither the speed check nor the YouTube check leaves it.
The short words stand grey under the name, the full ones on the page of the line («⋮»). The Windows twin is `LineNote`.

## Перезапуск без выхода мимо VPN (`RestartHold`, 0.7.39)

Полный перезапуск (смена сети Android, другой профиль, правка маршрутов, смена сервера вне пула) закрывал TUN прежней сессии раньше, чем была готова новая. Эти секунды программы из VPN выходили напрямую: до 43 запросов с собственного адреса за перезапуск и до 108, когда первая попытка не удалась (`RestartHoldLiveInstrumentedTest`, API 29 и 36: настоящий сервер AmneziaWG, другая программа спрашивает свой внешний адрес каждые 100 мс, не дожидаясь прежних ответов: несколько ждущих программ все повисают на время разрыва и ничего не видят). Обычная смена сервера идёт внутри ядра и TUN не трогает. На Windows то же самое закрывает `TrafficHold` (владелец, 27.12.2026).

- TUN прежней сессии не закрывается, а остаётся открытым, пока ядро перезапускается (`RestartHold.keep`): из него никто не читает, программы ждут, их пакеты лежат в его очереди. Новая сессия берёт ТОТ ЖЕ дескриптор (`RestartHold.take`), если ей нужен точно такой же TUN (`TunShape`: имя, MTU, адреса, DNS, маршруты, режим и список программ по порядку). Android при этом ни о чём не просят, поэтому промежутка нет, и программы не видят смены сети.
- Почему не второй TUN поверх: даже «бесшовная» замена Android убирает старый интерфейс за 10-50 мс до маршрута нового (измерено на Android 8, 10 и 16), а при другом списке программ сначала снимает правила старой сети (1,2 с). Оба варианта пробовались 28.12.2026 и пропускали запросы.
- Если новой сессии нужен другой TUN (другой MTU, маршруты или список программ), она ставит свой, а прежний закрывается после её готовности: остаётся промежуток самой Android.
- Удержание заканчивают: готовая сессия, отказ запуска без немедленной новой попытки, остановка, пауза автоматики, `destroy()`. Своего срока у него нет: запуск ограничен собственным бюджетом, а без сети уходить некуда. Android убирает TUN вместе с процессом.
- НЕ закрыто: первый запуск, ожидание между попытками восстановления (VPN выключен, экран это показывает).
- Настройка «Не пускать трафик мимо VPN при перезапуске», включена по умолчанию (`hold_traffic` в диагностике).

### A gap of the network, a flood of packets, a server without room (0.8.2, 2026-12-31)

- Hysteria 2 waits 120 s for a silent server instead of 30 (core patch 0086): a gap of 40 s (a lift) ended every open connection. QUIC takes the smaller number of the two sides, so a server that says 30 keeps its 30. A server that
  started again with the same reset key says so at the first packet; a changed network renews the connection as before. Measured on the official client and server 2.14.1.
- A UDP flow that the server ends at once began again with the next packet, and a program that sends fifty packets a second opened fifty connections a second (core patch 0087: `common/flowpause`; `protocol/xraycore/packets.go` ends a flow together with its link, Xray itself is not changed). After
  two such ends in a row the packets are dropped for 1, 2, then 4 s between two tries; an answer clears it. A flow nobody has answered is kept for 30 s, not five minutes.
  Test: a real VLESS and a real Shadowsocks server that refuse UDP, 350 packets in 7 s, four to seven connections instead of 350.
- Whose trouble a break was: programs outside the VPN never reach the core, so on Android it could not tell a dead line from a dead network. `PhoneTraffic` takes the counters of the network card less those of this app beside the sample
  that is taken anyway (Android 12 and newer): others got 4 KB = the line was at fault; they asked for 1 KB and not a byte came to the phone = the network was. In between nothing is said. No request, no timer, no name of a program.
- `attempt.tun_open` (schema 8): the TUN of the session before was open when the attempt began. It tells a restart from a start out of nothing, whoever asked for it.
- «Сервер сейчас переполнен…» (`FullHint`): the service says that a server has no room and names up to three that have (`state` = {"word":"full","at","to"}). Only about a server the person chose; the named ones are asked one after another
  and the first that answers is offered. Once for a case and once a day at most, counted from the moment it is shown. Nothing moves before «Перейти»; then the open connections live on where they began.
