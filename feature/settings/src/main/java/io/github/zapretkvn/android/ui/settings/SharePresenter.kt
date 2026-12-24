package io.github.zapretkvn.android.ui.settings

import androidx.compose.runtime.Immutable

/** The kinds of device on the page «Раздать VPN этого телефона»; the words for them stand on the screens of those devices (the twin of ShareGuide on Windows). */
enum class ShareKind(val id: String, val title: String) {
    Phone("phone", "Телефон Android"),
    IPhone("iphone", "iPhone, iPad"),
    Computer("computer", "Компьютер"),
    Tv("tv", "Телевизор, приставка"),
    ;

    companion object {
        fun fromId(id: String): ShareKind = entries.firstOrNull { it.id == id } ?: Phone
    }
}

/** One device that uses the VPN of this phone. */
@Immutable
data class ShareDevice(val address: String, val active: Boolean, val lastSeenMillis: Long, val withoutPassword: Boolean)

/** Everything the page shows. [address] is null outside a home network; [link] is what the QR code holds. */
@Immutable
data class ShareUi(
    val enabled: Boolean,
    val connected: Boolean,
    val address: String?,
    val port: Int,
    val openPort: Int,
    val user: String,
    val password: String,
    val open: Boolean,
    /** null: nobody asked the core yet. */
    val devices: List<ShareDevice>? = null,
) {
    val link: String? get() = if (address == null || password.isEmpty()) null else "socks5://$user:$password@$address:$port#Zapret%20KVN"
}

/** The steps for a person who never typed a proxy address: one action a step (owner 2026-12-21: «инструкция, понятная новичку»). */
fun shareSteps(kind: ShareKind, ui: ShareUi): List<String> = buildList {
    if (!ui.enabled) add("Включите «Раздавать VPN» вверху этого экрана.")
    when (kind) {
        ShareKind.Phone -> {
            add("Установите на второй телефон Zapret KVN. Подписка и ключи на нём не нужны.")
            add("Подключите его к той же сети Wi‑Fi, что и этот телефон.")
            add("Откройте на нём Zapret KVN, «Настройки», «Устройства», нажмите «Сканировать QR-код» и наведите камеру на код ниже.")
            add("Выберите добавленный профиль и подключитесь.")
        }
        ShareKind.IPhone -> {
            add("Подключите iPhone или iPad к той же сети Wi‑Fi, что и этот телефон.")
            add("Откройте «Настройки», затем «Wi‑Fi», и нажмите на букву «i» в кружке рядом со своей сетью.")
            add("Пролистайте вниз до «Настройка прокси» и выберите «Вручную».")
            add("Впишите сервер и порт из списка ниже. Включите «Аутентификация», впишите логин и пароль.")
            add("Нажмите «Сохранить» и откройте любой сайт. Через VPN пойдут браузер и большинство программ, но не звонки и не некоторые игры.")
        }
        ShareKind.Computer -> {
            add("Подключите компьютер к той же сети, что и этот телефон.")
            add("Windows: «Параметры», «Сеть и Интернет», «Прокси», пункт «Использовать прокси-сервер». macOS: «Системные настройки», «Сеть», «Подробнее», «Прокси», пункты «Веб-прокси (HTTP)» и «Защищённый веб-прокси (HTTPS)».")
            add("Впишите адрес и порт из списка ниже и сохраните.")
            add("Откройте браузер. Он один раз спросит логин и пароль: впишите их из списка ниже.")
        }
        ShareKind.Tv -> {
            add("Подключите телевизор, приставку или консоль к той же сети, что и этот телефон.")
            if (!ui.open) add("Включите «Без пароля в домашней сети» ниже: такие устройства не умеют вводить пароль прокси.")
            add("На устройстве откройте настройки сети, найдите пункт «Прокси» и выберите «Вручную».")
            add("Впишите адрес и порт из списка ниже и сохраните.")
            add("Пункта «Прокси» нет? На приставку с Android поставьте Zapret KVN. Телевизору без него нужна точка доступа с VPN: её раздаёт Zapret KVN для Windows.")
        }
    }
}

/** What stops the sharing right now, with the way out; null: nothing does. */
fun shareObstacle(ui: ShareUi): String? = when {
    !ui.enabled -> null
    ui.address == null -> "Телефон сейчас не в домашней сети. Подключите его к Wi‑Fi или включите на нём точку доступа, а потом переподключите VPN."
    !ui.connected -> "VPN выключен. Подключитесь на главном экране: без него устройствам не через что выходить в интернет."
    else -> null
}

/** «сейчас», «2 мин назад», «3 ч назад». */
fun shareSeen(device: ShareDevice, nowMillis: Long): String {
    if (device.active) return "сейчас"
    val minutes = ((nowMillis - device.lastSeenMillis) / 60_000).coerceAtLeast(0)
    return when {
        minutes < 1 -> "только что"
        minutes < 60 -> "$minutes мин назад"
        else -> "${minutes / 60} ч назад"
    }
}

/** The sharing in a few words: the rows of «Устройства» and the tile on Home. */
fun shareSummary(enabled: Boolean, open: Boolean): String = when {
    !enabled -> "Раздача VPN выключена"
    open -> "Раздача VPN включена, в домашней сети без пароля"
    else -> "Раздача VPN включена, по логину и паролю"
}
