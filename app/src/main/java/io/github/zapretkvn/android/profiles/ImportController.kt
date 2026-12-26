package io.github.zapretkvn.android.profiles

import android.net.Uri
import io.github.zapretkvn.android.importer.ImportException
import io.github.zapretkvn.android.importer.QuickLink
import io.github.zapretkvn.android.importer.SubscriptionUnreachableException
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

/**
 * Импорт профилей (файл, буфер, QR, ссылка на подписку), предпросмотр и ручное обновление подписки.
 * Хранит в [ProfilesUiState] только предпросмотр, итог импорта и форму QR-подписки.
 */
internal class ImportController(
    private val state: MutableStateFlow<ProfilesUiState>,
    private val operations: ProfilesOperations,
    private val service: ImportService,
    private val committer: ImportCommitter,
    private val splitCommitter: SplitRefreshCommitter,
    private val store: ProfileStore,
    private val vpn: ProfilesVpnPort,
    private val settings: ProfilesSettingsPort,
    /** Очередь подписок, до сервера которых не дошли без VPN; `null` — запоминать нечем (как раньше). */
    private val pending: PendingSubscriptions? = null,
    /** Код страницы «Устройства» (приглашение компьютера, его Wi-Fi) прочитан сканером серверов: true — забрала та страница. */
    private val deviceCode: (String) -> Boolean = { false },
    /** A refresh gave servers new names: the stars and the servers fixed for services follow them. */
    private val onServersRenamed: suspend (profileId: String, names: Map<String, String>) -> Unit = { _, _ -> },
) {
    private val retryLock = Mutex()

    fun importDocument(uri: Uri) = operations.run {
        preview(service.documentRequest(uri))
    }

    fun importClipboard() = operations.run {
        val request = service.clipboardRequest()
        val value = plain(request.raw)
        if (service.isSubscriptionLink(value)) {
            promptSubscriptionLink(value, SubscriptionLinkOrigin.Clipboard)
        } else {
            preview(request)
        }
    }

    /** Текст из карточки протокола: подписка по ссылке всё так же идёт через форму, остальное — в предпросмотр. */
    fun importLink(contents: String) = operations.run {
        val value = plain(contents)
        if (service.isSubscriptionLink(value)) {
            promptSubscriptionLink(value, SubscriptionLinkOrigin.Clipboard)
        } else {
            preview(service.linkRequest(value))
        }
    }

    /** A link tapped in another app: a subscription waits in the form for the person's word, a server in the preview. */
    fun importTapped(contents: String, name: String? = null) = operations.run {
        val value = plain(contents)
        if (service.isSubscriptionLink(value)) {
            promptSubscriptionLink(value, SubscriptionLinkOrigin.Link, name)
        } else {
            preview(service.linkRequest(value))
        }
    }

    fun importQr(contents: String) = operations.run {
        handleQrContents(contents, "QR-код")
    }

    /** A link sent from a phone through the page of «С телефона» (Android TV): handled like a scanned code. */
    fun importFromPhone(contents: String) = operations.run {
        handleQrContents(contents, "С телефона")
    }

    fun importQrImage(uri: Uri) = operations.run {
        handleQrContents(service.qrImageContents(uri), "QR-код из галереи")
    }

    fun closeSubscriptionLinkPrompt() {
        state.update { it.copy(subscriptionLinkPrompt = null) }
    }

    fun importPromptedSubscription(url: String, identity: SubscriptionIdentityInput, review: Boolean = false, name: String? = null) {
        closeSubscriptionLinkPrompt()
        importUrl(url, identity, review, name)
    }

    /**
     * Adds a subscription by its link: one confirmation in the form, then the profile is there. The preview opens only when the person asked
     * for it ([review]) or has something to decide ([needsImportDecision]). A link that is stored already is not added a second time.
     */
    fun importUrl(
        url: String,
        identity: SubscriptionIdentityInput = SubscriptionIdentityInput(),
        review: Boolean = false,
        name: String? = null,
    ) =
        operations.run {
            service.storedProfile(url)?.let { stored ->
                operations.showMessage("Эта подписка уже добавлена: «${stored.name}».")
                return@run
            }
            state.update { it.copy(addingSubscription = true) }
            try {
                val preview = service.preview(service.urlRequest(url, identity), state.value.profiles)
                    .let { if (name == null) it else it.copy(suggestedName = name) }
                if (review || needsImportDecision(preview)) {
                    state.update { it.copy(importPreview = preview, message = null) }
                } else {
                    addAtOnce(preview)
                }
            } catch (error: SubscriptionUnreachableException) {
                // До сервера подписки не дойти без VPN, а VPN ещё нет: ссылка не теряется, она повторится
                // сама, когда VPN подключится (retryPendingSubscriptions). Отказ при этом показывается как есть.
                val queue = pending
                if (queue != null && error.vpnUntried && !queue.remember(service.resolveSubscription(url, identity))) {
                    throw SubscriptionUnreachableException(
                        error.message.orEmpty() + " Но в ожидании уже ${PendingSubscriptions.DEFAULT_LIMIT} подписок: " +
                            "эта не запомнена, добавьте её снова после подключения.",
                        error,
                        true,
                    )
                }
                throw error
            } finally {
                state.update { it.copy(addingSubscription = false) }
            }
        }

    private suspend fun addAtOnce(preview: ImportPreviewState) {
        val first = !hasActiveProfile()
        val metadata = committer.create(preview.suggestedName, preview, hasActiveProfile = !first)
        state.update {
            it.copy(
                importCompletion = ImportCompletion(metadata.id, metadata.name, openHome = first),
                refreshableProfileIds = it.refreshableProfileIds + metadata.id,
            )
        }
        operations.showMessage(
            "Подписка «${metadata.name}» добавлена, серверов: ${preview.serverCount}." + if (first) " Нажмите «Подключить»." else "",
        )
    }

    /**
     * Повторяет подписки, запомненные при отказе без VPN: вызывается, когда VPN подключился. Загрузка идёт
     * обычным путём (напрямую, затем через сеть по умолчанию, то есть через туннель), профиль создаётся как
     * при подтверждении предпросмотра, но без вопросов: человек уже добавил эту ссылку.
     *
     * Подписка, до которой всё ещё не дошли, остаётся в ожидании. Подписка, на которую сервер ответил
     * (ссылка отозвана, лимит устройств, формат не подошёл), из ожидания убирается: повтор не поможет,
     * а причина показывается сообщением.
     */
    suspend fun retryPendingSubscriptions() {
        val queue = pending ?: return
        // Подключение могло мигнуть дважды: две попытки не тянут одну подписку одновременно.
        if (!retryLock.tryLock()) return
        try {
            for ((id, source) in queue.all()) {
                try {
                    val preview = service.preview(service.requestFor(source), state.value.profiles)
                    val metadata = committer.create(preview.suggestedName, preview, hasActiveProfile())
                    queue.forget(id)
                    state.update { it.copy(refreshableProfileIds = it.refreshableProfileIds + metadata.id) }
                    operations.showMessage(
                        "Запомненная подписка загружена: профиль «${metadata.name}». Подключение не менялось.",
                    )
                } catch (error: SubscriptionUnreachableException) {
                    // Всё ещё не дошли до сервера подписки: остаётся в ожидании.
                } catch (error: ImportException) {
                    queue.forget(id)
                    operations.showMessage(error.message ?: "Сервер отклонил запомненную подписку.")
                } catch (error: ProfileStoreException) {
                    // Хранилище не приняло профиль: подписка остаётся в ожидании до следующего подключения.
                } catch (error: IOException) {
                    // Сеть оборвалась посреди загрузки: то же.
                }
            }
        } finally {
            retryLock.unlock()
        }
    }

    fun refreshSubscription(profileId: String) = operations.run {
        val preview = service.refreshPreview(profileId, state.value.profiles)
        state.update { it.copy(importPreview = preview, message = null) }
    }

    fun confirmImport(name: String) = operations.run {
        val pending = pendingImport()
        val metadata = committer.create(name, pending, hasActiveProfile())
        state.update {
            it.copy(
                importPreview = null,
                importCompletion = ImportCompletion(metadata.id, metadata.name),
                refreshableProfileIds = if (pending.source != null) {
                    it.refreshableProfileIds + metadata.id
                } else {
                    it.refreshableProfileIds
                },
            )
        }
        operations.showMessage("Профиль сохранён. Подключение не запускалось.")
    }

    fun confirmImportPerServer(baseName: String) = operations.run {
        val pending = pendingImport()
        val created = committer.createPerServer(baseName, pending, hasActiveProfile())
        val first = created.first()
        state.update {
            it.copy(
                importPreview = null,
                importCompletion = ImportCompletion(first.id, first.name),
                refreshableProfileIds = if (pending.source != null) {
                    it.refreshableProfileIds + created.map(ProfileMetadata::id)
                } else {
                    it.refreshableProfileIds
                },
            )
        }
        operations.showMessage("Создано профилей: ${created.size}. Подключение не запускалось.")
    }

    fun confirmAppend(targetProfileId: String) = operations.run {
        val pending = pendingImport()
        val targetName = committer.append(targetProfileId, pending)
        state.update { it.copy(importPreview = null) }
        operations.showMessage("Сервер добавлен в $targetName. Работающий VPN не изменён.")
    }

    /**
     * The ⟳ of the Servers tab: one tap refreshes and applies at once with a short result message (owner 2026-12-13, «too many actions»).
     * The preview dialog opens only when the refresh needs the person's word ([needsRefreshDecision]); the fetch never uses a cache.
     */
    fun refreshNow(profileId: String) = operations.run {
        val preview = service.refreshPreview(profileId, state.value.profiles)
        state.update { it.copy(importPreview = preview, message = null) }
        if (needsRefreshDecision(preview)) return@run
        applyRefresh(preview, restartConnected = false, quick = true)
    }

    fun confirmRefresh(restartConnected: Boolean) = operations.run {
        val pending = state.value.importPreview
            ?.takeIf { it.isRefresh }
            ?: throw ImportException("Предпросмотр обновления уже закрыт.")
        applyRefresh(pending, restartConnected, quick = false)
    }

    private suspend fun applyRefresh(pending: ImportPreviewState, restartConnected: Boolean, quick: Boolean) {
        pending.splitRefreshPlan?.let { plan ->
            confirmSplitRefresh(pending, plan, restartConnected)
            return
        }
        val profileId = checkNotNull(pending.refreshProfileId)
        // Пока открыт предпросмотр, сервер могли сменить: выбор — из профиля на момент записи.
        store.applyRefreshed(profileId, pending.preparedJson, onServersRenamed)
        state.update { it.copy(importPreview = null) }
        val outcome = refreshOutcome(
            restartConnected = restartConnected,
            connectedNow = vpn.isConnectedTo(profileId),
            activeRefresh = pending.activeRefresh,
            selectionChanged = pending.selectionChanged,
        )
        if (outcome.followUp == VpnFollowUp.Restart) {
            vpn.restartIfConnected("Подписка обновлена пользователем")
        }
        operations.showMessage(if (quick) quickRefreshMessage(pending.serverCount, pending.selectionChanged) else outcome.message)
    }

    fun dismissPreview() {
        state.update { it.copy(importPreview = null) }
    }

    fun consumeCompletion() {
        state.update { it.copy(importCompletion = null) }
    }

    private suspend fun handleQrContents(contents: String, sourceDescription: String) {
        val value = plain(contents)
        if (deviceCode(value)) return
        if (service.isSubscriptionLink(value)) {
            promptSubscriptionLink(value, SubscriptionLinkOrigin.Qr)
        } else {
            preview(service.qrRequest(value, sourceDescription))
        }
    }

    private fun promptSubscriptionLink(url: String, origin: SubscriptionLinkOrigin, name: String? = null) {
        state.update { it.copy(subscriptionLinkPrompt = SubscriptionLinkPrompt(url, origin, name), message = null) }
    }

    /** `zapretkvn://import?url=…` and the links of other clients, pasted or scanned: the address inside. */
    private fun plain(contents: String): String = contents.trim().let { text ->
        when (val link = QuickLink.parse(text)) {
            is QuickLink.Import -> link.url
            is QuickLink.Raw -> link.text
            else -> text
        }
    }

    private suspend fun preview(request: ImportRequest) {
        val preview = service.preview(request, state.value.profiles)
        state.update { it.copy(importPreview = preview, message = null) }
    }

    private fun pendingImport(): ImportPreviewState = state.value.importPreview
        ?.takeUnless { it.isRefresh }
        ?: throw ImportException("Предпросмотр импорта уже закрыт.")

    private fun hasActiveProfile(): Boolean = state.value.settings.activeProfileId != null

    private suspend fun confirmSplitRefresh(
        pending: ImportPreviewState,
        plan: SplitRefreshPlan,
        restartConnected: Boolean,
    ) {
        val connectedBefore = vpn.connectedProfileId()?.takeIf(plan.previousBindings::containsKey)
        if (connectedBefore in plan.removedProfileIds && !restartConnected) {
            throw ImportException("Подключённый удаляемый профиль нужно сначала отключить.")
        }
        val commit = splitCommitter.commit(plan)
        state.update {
            it.copy(
                importPreview = null,
                refreshableProfileIds =
                    (it.refreshableProfileIds - plan.removedProfileIds) + commit.survivingIds + commit.createdIds,
                serverSummaries = it.serverSummaries - plan.removedProfileIds,
            )
        }
        if (state.value.settings.activeProfileId in plan.removedProfileIds) {
            settings.setActiveProfile((commit.survivingIds + commit.createdIds).firstOrNull())
        }
        val outcome = splitRefreshOutcome(
            plan = plan,
            createdCount = commit.createdIds.size,
            restartConnected = restartConnected,
            connectedBefore = connectedBefore,
            connectedStill = connectedBefore?.let(vpn::isConnectedTo) == true,
            activeRefresh = pending.activeRefresh,
        )
        when (outcome.followUp) {
            VpnFollowUp.Stop -> vpn.stop()
            VpnFollowUp.Restart -> vpn.restartIfConnected("Группа подписки обновлена пользователем")
            VpnFollowUp.None -> Unit
        }
        operations.showMessage(outcome.message)
    }
}
