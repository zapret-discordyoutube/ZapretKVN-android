package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.importer.ImportException
import io.github.zapretkvn.android.importer.SubscriptionSourceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Диалог настроек идентификации подписки профиля (клиентский профиль, HWID). */
internal class SubscriptionSettingsController(
    private val state: MutableStateFlow<ProfilesUiState>,
    private val operations: ProfilesOperations,
    private val service: ImportService,
    private val subscriptionSourceStore: SubscriptionSourceStore,
    private val settings: ProfilesSettingsPort,
    /** Renames the profile from the edit sheet (the store and the open editor). */
    private val rename: suspend (id: String, name: String) -> Unit = { _, _ -> },
    /** The link was changed in the edit sheet: fetch it at once, so the person sees right away whether the new link works. */
    private val afterLinkChanged: (profileId: String) -> Unit = {},
) {
    fun open(profileId: String) = operations.run {
        val subscription = subscriptionSourceStore.get(profileId)
            ?: throw ImportException("Для этого профиля не сохранён URL ручного обновления.")
        val name = state.value.profiles.firstOrNull { it.id == profileId }?.name.orEmpty()
        val installationHwid = settings.subscriptionDeviceId()
        state.update {
            it.copy(
                subscriptionSettings = SubscriptionSettingsState(
                    profileId = profileId,
                    profileName = name,
                    url = subscription.url,
                    clientProfile = subscription.clientProfile,
                    sendHwid = subscription.sendHwid,
                    hwid = subscription.hwid,
                    installationHwid = installationHwid,
                ),
                message = null,
            )
        }
    }

    fun close() {
        state.update { it.copy(subscriptionSettings = null) }
    }

    fun save(identity: SubscriptionIdentityInput) = operations.run {
        val current = state.value.subscriptionSettings
            ?: throw ImportException("Настройки подписки уже закрыты.")
        val newName = identity.name?.trim()?.takeIf { it.isNotEmpty() && it != current.profileName }
        val typed = identity.url?.trim()?.takeIf { it.isNotEmpty() }
        val linkChanged = typed != null && typed != current.url
        // A wrong link is refused here with the fetcher's own words, before anything is written.
        if (linkChanged) io.github.zapretkvn.android.importer.HttpSubscriptionFetcher.validatedUrl(typed!!)
        if (newName != null) rename(current.profileId, newName.take(80))
        val subscription = service.resolveSubscription(if (linkChanged) typed!! else current.url, identity)
        subscriptionSourceStore.put(current.profileId, subscription)
        state.update {
            it.copy(
                subscriptionSettings = null,
                message = if (linkChanged) "Ссылка подписки изменена, обновляю…" else "Подписка сохранена.",
            )
        }
        if (linkChanged) afterLinkChanged(current.profileId)
    }
}
