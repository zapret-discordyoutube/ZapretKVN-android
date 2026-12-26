package io.github.zapretkvn.android.apps

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

data class AppSelection(
    val allowedPackages: Set<String> = emptySet(),
    val blockedPackages: Set<String> = emptySet(),
    val mode: AppScopeMode = AppScopeMode.Include,
    val initialized: Boolean = false,
    val homePackages: Set<String> = emptySet(),
    val homeOffered: Set<String> = emptySet(),
)

/** The apps that see the home devices of Tailscale and keep their own internet ([HomeApps]). */
internal fun AppSelection.homeOnlyPackages(): Set<String> = HomeApps.homeOnly(mode, allowedPackages, blockedPackages, homePackages)

/** [withHome]: Tailscale is on, so the apps of [homeOnlyPackages] enter the TUN too. */
internal fun AppSelection.selectedPackagesForTunBoundary(withHome: Boolean = false): Set<String> {
    val home = if (withHome) homeOnlyPackages() else emptySet()
    return when (mode) {
        AppScopeMode.Include -> allowedPackages + blockedPackages + home
        // An empty list of direct apps is refused at the start: the last app stays outside then.
        AppScopeMode.Exclude -> (allowedPackages - home).ifEmpty { allowedPackages }
    }
}

private val Context.vpnScopeDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vpn_scope",
)

class AppSelectionStore(context: Context) {
    private val appContext = context.applicationContext
    private val dataStore = appContext.vpnScopeDataStore

    val selection: Flow<AppSelection> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences ->
            val blockedPackages = normalizePackageNames(
                preferences[BLOCKED_PACKAGES].orEmpty(),
                appContext.packageName,
            )
            AppSelection(
                allowedPackages = normalizePackageNames(
                    preferences[ALLOWED_PACKAGES].orEmpty(),
                    appContext.packageName,
                ) - blockedPackages,
                blockedPackages = blockedPackages,
                mode = preferences[SCOPE_MODE]
                    ?.let { stored -> AppScopeMode.entries.firstOrNull { it.name == stored } }
                    ?: AppScopeMode.Include,
                initialized = preferences[INITIALIZED] ?: false,
                homePackages = normalizePackageNames(preferences[HOME_PACKAGES].orEmpty(), appContext.packageName),
                homeOffered = preferences[HOME_OFFERED].orEmpty(),
            )
        }

    suspend fun initializeIfNeeded(suggestedPackages: Set<String>) {
        dataStore.edit { preferences ->
            if (preferences[INITIALIZED] != true) {
                val suggested = normalizePackageNames(suggestedPackages, appContext.packageName)
                preferences[ALLOWED_PACKAGES] = suggested
                preferences[OFFERED_SUGGESTIONS] = suggested
                preferences[INITIALIZED] = true
            }
        }
    }

    /**
     * Первый запуск выбирает установленные рекомендуемые приложения; каждый следующий
     * добавляет только те, что появились позже (второй Telegram, ZaStoGram), — по правилу
     * [adoptSuggestions]. Возвращает добавленные сейчас пакеты, чтобы их назвать пользователю.
     */
    suspend fun adoptSuggestions(installedSuggested: Set<String>): Set<String> {
        var adopted = emptySet<String>()
        dataStore.edit { preferences ->
            val suggested = normalizePackageNames(installedSuggested, appContext.packageName)
            if (preferences[INITIALIZED] != true) {
                preferences[ALLOWED_PACKAGES] = suggested
                preferences[OFFERED_SUGGESTIONS] = suggested
                preferences[INITIALIZED] = true
                return@edit
            }
            val result = adoptSuggestions(
                installedSuggested = suggested,
                allowed = normalizePackageNames(preferences[ALLOWED_PACKAGES].orEmpty(), appContext.packageName),
                blocked = normalizePackageNames(preferences[BLOCKED_PACKAGES].orEmpty(), appContext.packageName),
                offered = preferences[OFFERED_SUGGESTIONS],
                mode = preferences[SCOPE_MODE]
                    ?.let { stored -> AppScopeMode.entries.firstOrNull { it.name == stored } }
                    ?: AppScopeMode.Include,
            )
            preferences[ALLOWED_PACKAGES] = result.allowed
            preferences[OFFERED_SUGGESTIONS] = result.offered
            adopted = result.adopted
        }
        return adopted
    }

    /**
     * Apps and the services they sign in through stay on one side of the VPN ([CompanionApps]). [installed]: which of [CompanionApps.ALL] are on
     * the phone. Returns the companions that go through the VPN from now on, to name them to the person.
     */
    suspend fun followCompanions(installed: Set<String>): Set<String> {
        var toVpn = emptySet<String>()
        dataStore.edit { preferences ->
            if (preferences[INITIALIZED] != true) return@edit
            val result = CompanionApps.follow(
                installed = installed,
                mode = preferences.scopeMode(),
                ticked = normalizePackageNames(preferences[ALLOWED_PACKAGES].orEmpty(), appContext.packageName),
                blocked = preferences[BLOCKED_PACKAGES].orEmpty(),
                offered = preferences.companionsOffered(),
            )
            preferences[ALLOWED_PACKAGES] = result.ticked
            preferences[COMPANIONS_OFFERED] = result.offered
            toVpn = result.toVpn
        }
        return toVpn
    }

    private fun Preferences.scopeMode(): AppScopeMode =
        this[SCOPE_MODE]?.let { stored -> AppScopeMode.entries.firstOrNull { it.name == stored } } ?: AppScopeMode.Include

    /** Before 0.7.25 only the Google app of Gemini was added, once, under a flag of its own: a person who cleared it then is not asked again. */
    private fun Preferences.companionsOffered(): Set<String> =
        this[COMPANIONS_OFFERED] ?: if (this[GEMINI_COMPANION_MIGRATED] == true) setOf(GOOGLE_APP_PACKAGE) else emptySet()

    /** [installed]: the packages on the phone, so that a companion that is not there is not added. */
    suspend fun setAllowed(packageName: String, allowed: Boolean, installed: Set<String> = emptySet()) {
        dataStore.edit { preferences ->
            val normalized = packageName.trim()
            val packages = normalizePackageNames(preferences[ALLOWED_PACKAGES].orEmpty(), appContext.packageName)
            if (normalized.isNotEmpty() && normalized != appContext.packageName) {
                val blocked = normalizePackageNames(preferences[BLOCKED_PACKAGES].orEmpty(), appContext.packageName) - (if (allowed) setOf(normalized) else emptySet())
                val result = CompanionApps.afterChoice(normalized, allowed, installed, preferences.scopeMode(), packages, blocked, preferences.companionsOffered())
                preferences[ALLOWED_PACKAGES] = result.ticked
                preferences[COMPANIONS_OFFERED] = result.offered
                if (allowed) preferences[BLOCKED_PACKAGES] = blocked
            } else {
                preferences[ALLOWED_PACKAGES] = packages
            }
            preferences[INITIALIZED] = true
        }
    }

    /** The app goes through the VPN whatever the list of the page means (the chosen ones, or the ones that stay outside), and has the internet. */
    suspend fun bringIntoVpn(packageName: String, installed: Set<String>) {
        val mode = dataStore.data.map { it.scopeMode() }.first()
        setBlocked(packageName, blocked = false)
        setAllowed(packageName, allowed = mode == AppScopeMode.Include, installed)
    }

    suspend fun setBlocked(packageName: String, blocked: Boolean) {
        dataStore.edit { preferences ->
            val packages = normalizePackageNames(
                preferences[BLOCKED_PACKAGES].orEmpty(),
                appContext.packageName,
            ).toMutableSet()
            val normalized = packageName.trim()
            if (normalized.isNotEmpty() && normalized != appContext.packageName) {
                if (blocked) {
                    packages += normalized
                    val allowed = normalizePackageNames(
                        preferences[ALLOWED_PACKAGES].orEmpty(),
                        appContext.packageName,
                    ).toMutableSet()
                    allowed -= normalized
                    preferences[ALLOWED_PACKAGES] = allowed
                } else {
                    packages -= normalized
                }
            }
            preferences[BLOCKED_PACKAGES] = packages
            preferences[INITIALIZED] = true
        }
    }

    /** «Только домашние устройства»: lets the apps in or takes them out; an app taken out is not brought back by itself. */
    suspend fun setHome(packages: Set<String>, on: Boolean) {
        dataStore.edit { preferences ->
            val chosen = normalizePackageNames(packages, appContext.packageName)
            val home = preferences[HOME_PACKAGES].orEmpty()
            preferences[HOME_PACKAGES] = if (on) home + chosen else home - chosen
            preferences[HOME_OFFERED] = preferences[HOME_OFFERED].orEmpty() + chosen
        }
    }

    /** The person does not need these apps at home: not asked again. */
    suspend fun skipHome(packages: Set<String>) {
        dataStore.edit { preferences -> preferences[HOME_OFFERED] = preferences[HOME_OFFERED].orEmpty() + packages }
    }

    /** Before a start with Tailscale: known clients of a home server join by themselves. Returns the ones that joined now. */
    suspend fun adoptKnownHome(installed: Set<String>): Set<String> {
        var adopted = emptySet<String>()
        dataStore.edit { preferences ->
            val home = preferences[HOME_PACKAGES].orEmpty()
            val offered = preferences[HOME_OFFERED].orEmpty()
            val mode = preferences[SCOPE_MODE]?.let { stored -> AppScopeMode.entries.firstOrNull { it.name == stored } } ?: AppScopeMode.Include
            adopted = HomeApps.adoptKnown(installed, mode, preferences[ALLOWED_PACKAGES].orEmpty(), preferences[BLOCKED_PACKAGES].orEmpty(), home, offered)
            if (adopted.isNotEmpty()) {
                preferences[HOME_PACKAGES] = home + adopted
                preferences[HOME_OFFERED] = offered + adopted
            }
        }
        return adopted
    }

    /** Which of these apps the person has had no notice about yet; they count as told from now on. */
    suspend fun takeUntoldHome(packages: Set<String>): Set<String> {
        var untold = emptySet<String>()
        dataStore.edit { preferences ->
            val told = preferences[HOME_TOLD].orEmpty()
            untold = packages - told
            if (untold.isNotEmpty()) preferences[HOME_TOLD] = told + untold
        }
        return untold
    }

    suspend fun setMode(mode: AppScopeMode) {
        dataStore.edit { preferences ->
            preferences[SCOPE_MODE] = mode.name
            preferences[INITIALIZED] = true
        }
    }

    suspend fun replaceAllowlist(
        packages: Set<String>,
        initialized: Boolean = true,
    ) {
        dataStore.edit { preferences ->
            val normalized = normalizePackageNames(
                packages,
                appContext.packageName,
            )
            preferences[ALLOWED_PACKAGES] = normalized
            preferences[BLOCKED_PACKAGES] = normalizePackageNames(
                preferences[BLOCKED_PACKAGES].orEmpty(),
                appContext.packageName,
            ) - normalized
            preferences[INITIALIZED] = initialized
        }
    }

    suspend fun replaceBlocklist(packages: Set<String>) {
        dataStore.edit { preferences ->
            val normalized = normalizePackageNames(
                packages,
                appContext.packageName,
            )
            preferences[BLOCKED_PACKAGES] = normalized
            preferences[ALLOWED_PACKAGES] = normalizePackageNames(
                preferences[ALLOWED_PACKAGES].orEmpty(),
                appContext.packageName,
            ) - normalized
            preferences[INITIALIZED] = true
        }
    }

    private companion object {
        val ALLOWED_PACKAGES = stringSetPreferencesKey("allowed_packages")
        val BLOCKED_PACKAGES = stringSetPreferencesKey("blocked_packages")
        val INITIALIZED = booleanPreferencesKey("initialized")
        val SCOPE_MODE = stringPreferencesKey("scope_mode")
        val GEMINI_COMPANION_MIGRATED = booleanPreferencesKey("gemini_companion_migrated")
        val COMPANIONS_OFFERED = stringSetPreferencesKey("companions_offered")
        val OFFERED_SUGGESTIONS = stringSetPreferencesKey("offered_suggestions")
        val HOME_PACKAGES = stringSetPreferencesKey("home_packages")
        val HOME_OFFERED = stringSetPreferencesKey("home_offered")
        val HOME_TOLD = stringSetPreferencesKey("home_told")
    }
}

internal data class SuggestionAdoption(
    val allowed: Set<String>,
    val offered: Set<String>,
    val adopted: Set<String>,
)

/**
 * Рекомендуемое приложение, которое пользователю ещё не предлагали, само попадает в VPN.
 *
 * До 0.5.5 выбор делался один раз, при первом запуске: Telegram-клиент, поставленный позже,
 * оставался вне VPN, и пользователь видел «один Telegram работает, второй нет» (15.10.2026).
 * [offered] — что уже предлагалось; снятую пользователем галочку правило не возвращает.
 * `null` значит, что версия с этим учётом запускается впервые: уже предложенным считается
 * только текущий список, поэтому пропущенные раньше рекомендуемые приложения добавятся один раз.
 * В режиме «Все кроме» новое приложение и так идёт через VPN — оно только запоминается.
 * Заблокированное пользователем приложение не добавляется.
 */
internal fun adoptSuggestions(
    installedSuggested: Set<String>,
    allowed: Set<String>,
    blocked: Set<String>,
    offered: Set<String>?,
    mode: AppScopeMode,
): SuggestionAdoption {
    val known = offered ?: allowed
    val fresh = installedSuggested - known - allowed
    // One company, one decision: a person who took Instagram out of the VPN does not get Threads put in.
    val refused = SUGGESTION_FAMILIES.filter { family -> family.any { it in installedSuggested && it in known } && family.none { it in allowed } }.flatten().toSet()
    val adopted = if (mode == AppScopeMode.Include) fresh - blocked - refused else emptySet()
    return SuggestionAdoption(
        allowed = allowed + adopted,
        offered = known + installedSuggested,
        adopted = adopted,
    )
}

/** Apps of one company that people see as one thing. */
private val SUGGESTION_FAMILIES: List<Set<String>> = listOf(
    setOf("com.instagram.android", "com.instagram.lite", "com.instagram.barcelona", "com.facebook.katana", "com.facebook.lite", "com.facebook.orca"),
)

internal const val GEMINI_PACKAGE = "com.google.android.apps.bard"
internal const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"

internal fun normalizePackageNames(
    packages: Iterable<String>,
    ownPackageName: String? = null,
): Set<String> = packages
    .asSequence()
    .map(String::trim)
    .filter(String::isNotEmpty)
    .filterNot { it == ownPackageName }
    .toSortedSet()
