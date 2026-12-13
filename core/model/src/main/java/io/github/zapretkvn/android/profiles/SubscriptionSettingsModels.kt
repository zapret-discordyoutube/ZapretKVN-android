package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.importer.SubscriptionClientProfile

/** Настройки идентификации подписки, редактируемые пользователем. */
data class SubscriptionIdentityInput(
    val clientProfile: SubscriptionClientProfile? = null,
    val sendHwid: Boolean = false,
    val hwid: String = "",
    /** A new subscription link typed in the edit sheet (owner 2026-12-13: «fix a couple of letters of the domain»); null = unchanged. */
    val url: String? = null,
    /** A new profile name from the edit sheet; null = unchanged. */
    val name: String? = null,
)

data class SubscriptionSettingsState(
    val profileId: String,
    val profileName: String,
    val url: String,
    val clientProfile: SubscriptionClientProfile,
    val sendHwid: Boolean,
    val hwid: String,
    val installationHwid: String,
)

/** Верхняя граница разложения подписки: дальше список профилей перестаёт быть управляемым. */
const val MAX_SPLIT_PROFILES = 200
