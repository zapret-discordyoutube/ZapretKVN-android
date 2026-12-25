package io.github.zapretkvn.android.apps

data class AppsUiState(
    val apps: List<InstalledApp> = emptyList(),
    val allowedPackages: Set<String> = emptySet(),
    val blockedPackages: Set<String> = emptySet(),
    /** See [HomeApps]. */
    val homePackages: Set<String> = emptySet(),
    /** Apps the person was asked about, or that were added by themselves once. */
    val homeOffered: Set<String> = emptySet(),
    val scopeMode: AppScopeMode = AppScopeMode.Include,
    val initialized: Boolean = false,
    val catalogLoaded: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val warning: String? = null,
    /** Разовое сообщение для пользователя: например, какие приложения добавлены в VPN. */
    val message: String? = null,
) {
    val needsAppSelection: Boolean
        get() = initialized && when (scopeMode) {
            AppScopeMode.Include -> allowedPackages.isEmpty() && blockedPackages.isEmpty()
            AppScopeMode.Exclude -> allowedPackages.isEmpty()
        }

    val missingAllowedPackages: Set<String>
        get() = if (catalogLoaded) {
            allowedPackages - apps.asSequence().map(InstalledApp::packageName).toSet()
        } else {
            emptySet()
        }

    val missingHomePackages: Set<String>
        get() = if (catalogLoaded) homePackages - apps.asSequence().map(InstalledApp::packageName).toSet() else emptySet()

    val missingBlockedPackages: Set<String>
        get() = if (catalogLoaded) {
            blockedPackages - apps.asSequence().map(InstalledApp::packageName).toSet()
        } else {
            emptySet()
        }
}
