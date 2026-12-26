package io.github.zapretkvn.android.slots

import io.github.zapretkvn.android.config.TorrentRefusal

/**
 * Apps the person added on the «Сервисы» tab (owner 2026-12-25: «добавим эту опцию», Windows `Kvn.Slots.OwnApps`): any app through a server
 * of its own. Each becomes a service like the ready ones, with its package and nothing else to match. The ready services stand before
 * them: a site that has a service of its own (YouTube in a browser) goes the way of that service, the rest of the app the way chosen here.
 */
object OwnApps {
    const val PREFIX = "own-"
    const val GROUP = "Мои приложения"

    /** The same app always gets the same id, so a server pinned for it is found again after it was removed and added. */
    fun idOf(packageName: String): String = PREFIX + packageName

    fun isOwn(serviceId: String): Boolean = serviceId.startsWith(PREFIX)

    fun packageOf(serviceId: String): String = serviceId.removePrefix(PREFIX)

    fun spec(serviceId: String, title: String? = null): ServiceSpec = packageOf(serviceId).let { name ->
        ServiceSpec(serviceId, title ?: name, name, GROUP, packages = setOf(name))
    }

    /** The ready services and the person's apps ([apps]: package to its name), the apps by name. */
    fun catalog(apps: Map<String, String>): List<ServiceSpec> =
        ServiceCatalog.all + apps.entries.sortedBy { it.value.lowercase() }.map { (name, title) -> spec(idOf(name), title) }

    /** Which of [installed] are not offered here: they have a ready service, or are torrent programs, which never go through a server ([TorrentRefusal]). */
    fun ready(installed: Collection<String>): Set<String> =
        installed.filterTo(mutableSetOf()) { name -> name in TorrentRefusal.PROGRAMS || ServiceCatalog.all.any { name in it.packages || it.packagePrefixes.any(name::startsWith) } }
}
