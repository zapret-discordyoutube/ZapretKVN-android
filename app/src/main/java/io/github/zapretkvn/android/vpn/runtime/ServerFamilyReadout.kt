package io.github.zapretkvn.android.vpn.runtime

import io.github.zapretkvn.networkbootstrap.ServerNameRegistry
import io.nekohasekai.libbox.Libbox

/**
 * Каким адресом ядро дозвонилось до выбранного сервера: 6, 4 или 0 (не известно). Память семейств ядра (патч 0020)
 * записывает исход только там, где ядро само гоняет адреса сервера по имени (TCP, WireGuard, Hysteria2 с отчётом об
 * исходе); для остального 0 - не выдаётся за IPv4.
 *
 * Чтение - прямой вызов ядра (патч 0036), без таймеров и подписок: Главная перечитывает значение, когда меняется сервер,
 * подключение или объём трафика (`familyReadBucket`), а не по часам.
 */
object ServerFamilyReadout {
    /** 6, 4 или 0; ядро не поднято или имя выбранного сервера неизвестно - 0. */
    fun read(): Int {
        val host = ServerNameRegistry.selectedHost() ?: return 0
        return runCatching { Libbox.serverFamily(host) }.getOrDefault(0)
    }
}
