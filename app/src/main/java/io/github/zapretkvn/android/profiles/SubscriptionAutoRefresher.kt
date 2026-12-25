package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.importer.ImportException
import io.github.zapretkvn.android.importer.SubscriptionSourceStore
import java.io.IOException
import kotlinx.coroutines.sync.Mutex

/** Итог одного фонового прохода: сколько профилей обновлено и сколько пропущено. */
internal data class SubscriptionAutoRefreshReport(val updated: Int, val skipped: Int)

/**
 * Фоновое обновление подписок (задание `UpdateCheckJobService`, период — настройка «Автообновление подписок»): тот же путь, что у ручного «Обновить (без кэша)» →
 * «Сохранить без перезапуска» — [ImportService.refreshPreview] и [ProfileStore.update].
 *
 * До 0.5.5 подписки обновлялись только вручную, и новые серверы не доходили до людей,
 * которые не знали про меню профиля (15.10.2026). Работающий VPN не перезапускается:
 * новый список применится при следующем подключении, как и при ручном сохранении без перезапуска.
 * Раздельные группы подписок требуют подтверждения удаления профилей и в фоне не трогаются.
 * Ошибка сети или ответ, который нельзя применить, пропускают профиль до следующего прохода.
 */
internal class SubscriptionAutoRefresher(
    private val service: ImportService,
    private val store: ProfileStore,
    private val subscriptionSourceStore: SubscriptionSourceStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val onServersRenamed: suspend (profileId: String, names: Map<String, String>) -> Unit = { _, _ -> },
) {
    private val running = Mutex()

    suspend fun refreshAll(): SubscriptionAutoRefreshReport = refreshDue(intervalHours = 0, force = true)

    /**
     * Обновляет подписки, чей список старше [intervalHours] (настройка «Автообновление подписок»).
     * 0 — только вручную, ничего не делается. Задание будится чуть раньше срока ([EARLY_MILLIS]),
     * поэтому «раз в 6 ч» не превращается в «раз в 12 ч» из-за минутного опоздания.
     */
    suspend fun refreshDue(intervalHours: Int, force: Boolean = false): SubscriptionAutoRefreshReport {
        if (!force && intervalHours <= 0) return SubscriptionAutoRefreshReport(0, 0)
        // Задание могут разбудить дважды подряд: два прохода не тянут одну подписку одновременно.
        if (!running.tryLock()) return SubscriptionAutoRefreshReport(0, 0)
        try {
            return refresh(if (force) null else intervalHours * HOUR_MILLIS - EARLY_MILLIS)
        } finally {
            running.unlock()
        }
    }

    private suspend fun refresh(minAgeMillis: Long?): SubscriptionAutoRefreshReport {
        var updated = 0
        var skipped = 0
        val updatedAt = store.profiles.value.associate { it.id to it.updatedAtEpochMillis }
        // The provider's own `profile-update-interval` is honoured when it is shorter than the setting (the service asks for 6 h, the setting defaults to 24 h).
        val provider = if (minAgeMillis == null) emptyMap() else subscriptionSourceStore.updateIntervals()
        for (profileId in subscriptionSourceStore.ids().sorted()) {
            val binding = subscriptionSourceStore.binding(profileId)
            if (binding == null || binding.isSplit) {
                skipped++
                continue
            }
            val age = now() - (updatedAt[profileId] ?: 0L)
            val minAge = minAgeMillis?.let { own -> provider[profileId]?.let { minOf(own, it * HOUR_MILLIS - EARLY_MILLIS) } ?: own }
            if (minAge != null && age in 0 until minAge) continue
            // Граница с сетью, сервером подписки и хранилищем: профиль могли удалить,
            // сервер — не ответить или прислать то, что ядро не примет. Профиль ждёт
            // следующего прохода, остальные обновляются.
            try {
                val preview = service.refreshPreview(profileId, store.profiles.value)
                // Предпросмотр собран из профиля, прочитанного до скачивания подписки:
                // выбранный за это время сервер (вручную или автоматикой) не затирается
                // прежним — выбор берётся из профиля на момент записи.
                store.applyRefreshed(profileId, preview.preparedJson, onServersRenamed)
                updated++
            } catch (error: ImportException) {
                skipped++
            } catch (error: ProfileStoreException) {
                skipped++
            } catch (error: IOException) {
                skipped++
            }
        }
        return SubscriptionAutoRefreshReport(updated, skipped)
    }

    /**
     * Our own service's lists, when the app is opened or the VPN connects, once they are older than [SERVICE_FRESH_MILLIS] (s5x6 2026-12-07: during a
     * NaiveProxy outage the service published a one-row list for two hours; the row that stayed kept working, so no failed line refetched, and people stayed
     * piled on that one server until the scheduled pass). [intervalHours] is the setting: 0 («только вручную») fetches nothing. Same rule as Windows.
     */
    suspend fun refreshServiceIfStale(intervalHours: Int): Int {
        if (intervalHours <= 0) return 0
        var updated = 0
        for (profileId in subscriptionSourceStore.serviceProfileIds.value.sorted()) {
            // An ended subscription is asked every time: it may have been paid from another device (owner 2026-12-26: the lines come back by themselves).
            val ended = (subscriptionSourceStore.providerInfo.value[profileId]?.endedAtMillis ?: 0) > 0
            if (refreshOne(profileId, if (ended) 0 else SERVICE_FRESH_MILLIS)) updated++
        }
        return updated
    }

    /**
     * One profile, now, if its list is older than [minAgeMillis] (refresh-on-failure: vpnbot coordinator 2026-12-03, apps kept dialling
     * lines the service had deleted). The same path as the scheduled pass; true when the profile was rewritten.
     */
    suspend fun refreshOne(profileId: String, minAgeMillis: Long): Boolean {
        if (!running.tryLock()) return false
        try {
            val binding = subscriptionSourceStore.binding(profileId) ?: return false
            if (binding.isSplit) return false
            val updatedAt = store.profiles.value.firstOrNull { it.id == profileId }?.updatedAtEpochMillis ?: 0L
            if (now() - updatedAt in 0 until minAgeMillis) return false
            val preview = service.refreshPreview(profileId, store.profiles.value)
            store.applyRefreshed(profileId, preview.preparedJson, onServersRenamed)
            return true
        } catch (error: ImportException) {
            return false
        } catch (error: ProfileStoreException) {
            return false
        } catch (error: IOException) {
            return false
        } finally {
            running.unlock()
        }
    }

    internal companion object {
        /** How old our own service's list may get before opening the app or connecting refetches it. */
        const val SERVICE_FRESH_MILLIS = 60L * 60 * 1000
        const val HOUR_MILLIS = 60L * 60 * 1000
        const val EARLY_MILLIS = 30L * 60 * 1000
    }
}
