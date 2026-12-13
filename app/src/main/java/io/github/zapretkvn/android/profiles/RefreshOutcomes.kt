package io.github.zapretkvn.android.profiles

/** Что делать с работающим VPN после подтверждённого обновления подписки. */
internal enum class VpnFollowUp { None, Restart, Stop }

internal data class RefreshOutcome(val followUp: VpnFollowUp, val message: String)

/** Исход обновления одного профиля подписки. */
internal fun refreshOutcome(
    restartConnected: Boolean,
    connectedNow: Boolean,
    activeRefresh: Boolean,
    selectionChanged: Boolean,
): RefreshOutcome = when {
    restartConnected && connectedNow -> RefreshOutcome(
        VpnFollowUp.Restart,
        if (selectionChanged) {
            "Выбранный сервер исчез: выбран первый доступный; VPN контролируемо перезапущен."
        } else {
            "Подписка сохранена; подтверждён контролируемый перезапуск VPN."
        },
    )
    restartConnected && activeRefresh -> RefreshOutcome(
        VpnFollowUp.None,
        "Подписка сохранена; VPN уже отключён, перезапуск не требуется.",
    )
    selectionChanged -> RefreshOutcome(
        VpnFollowUp.None,
        "Выбранный сервер исчез: выбран первый доступный. VPN не перезапущен.",
    )
    else -> RefreshOutcome(VpnFollowUp.None, "Подписка обновлена. Работающий VPN не изменён.")
}

/** Исход обновления группы раздельной подписки. */
internal fun splitRefreshOutcome(
    plan: SplitRefreshPlan,
    createdCount: Int,
    restartConnected: Boolean,
    connectedBefore: String?,
    connectedStill: Boolean,
    activeRefresh: Boolean,
): RefreshOutcome = when {
    restartConnected && connectedBefore in plan.removedProfileIds && connectedStill ->
        RefreshOutcome(
            VpnFollowUp.Stop,
            "Группа подписки обновлена; удалённый подключённый профиль отключается.",
        )
    restartConnected && connectedBefore != null && connectedStill ->
        RefreshOutcome(
            VpnFollowUp.Restart,
            "Группа подписки обновлена; VPN контролируемо перезапущен.",
        )
    restartConnected && activeRefresh ->
        RefreshOutcome(VpnFollowUp.None, "Группа подписки обновлена; VPN уже отключён.")
    else -> RefreshOutcome(
        VpnFollowUp.None,
        "Группа подписки обновлена: ${plan.updatedJson.size} обновлено, " +
            "$createdCount добавлено, ${plan.removedProfileIds.size} удалено.",
    )
}

/**
 * Whether a one-tap refresh must stop at the preview: the connected server left a split subscription (the VPN would be stopped), or the
 * running profile's chosen server disappeared (the person decides whether to reconnect). Everything else applies at once.
 */
internal fun needsRefreshDecision(preview: ImportPreviewState): Boolean =
    preview.splitRefreshSummary?.connectedProfileRemoved == true || (preview.activeRefresh && preview.selectionChanged)

/** The short message after a one-tap refresh. */
internal fun quickRefreshMessage(serverCount: Int, selectionChanged: Boolean): String {
    val n = serverCount.coerceAtLeast(0)
    val word = when {
        n % 10 == 1 && n % 100 != 11 -> "сервер"
        n % 10 in 2..4 && n % 100 !in 12..14 -> "сервера"
        else -> "серверов"
    }
    return "Подписка обновлена: $n $word" + if (selectionChanged) ". Выбранный сервер исчез, выбран первый доступный." else ""
}
