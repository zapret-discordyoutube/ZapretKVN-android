package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.config.ConfigAnalyzer
import io.github.zapretkvn.core.uimodel.GENERIC_SUBSCRIPTION_NAME
import io.github.zapretkvn.core.uimodel.subscriptionDefaultName

/**
 * A subscription nobody named is called after its protocols («Hysteria2», «VLESS · Hysteria2»), not «Подписка»
 * (owner 2026-12-16). Applied to a new import and, once, to the profiles imported before under the generic name.
 */
object SubscriptionNaming {
    /** The name for [current], or null to keep it: only the generic name of a link subscription is replaced. */
    fun renamed(current: String, source: ProfileSource, rawJson: String): String? {
        if (current.trim() != GENERIC_SUBSCRIPTION_NAME) return null
        if (source != ProfileSource.Url && source != ProfileSource.Subscription) return null
        val types = runCatching { ConfigAnalyzer.serverOutboundTypes(rawJson) }.getOrDefault(emptyList())
        return subscriptionDefaultName(types).takeIf { it != GENERIC_SUBSCRIPTION_NAME }
    }
}
