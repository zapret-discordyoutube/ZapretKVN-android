package io.github.zapretkvn.android.apps

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.net.VpnService
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class AppCatalogSnapshot(
    val apps: List<InstalledApp>,
    val discovery: AppDiscoverySummary,
    val rawFailures: List<String>,
) {
    fun rawProblemText(): String? = buildList {
        discovery.rawProblemText()?.let(::add)
        addAll(rawFailures)
    }.takeIf { it.isNotEmpty() }?.joinToString(separator = "\n")
}

private data class HandlerPackagesResult(
    val packages: Set<String>,
    val rawFailures: List<String>,
)

private data class ApplicationLabelResult(
    val label: String,
    val rawFailures: List<String>,
)

class AppCatalog(context: Context) {
    private val appContext = context.applicationContext
    private val packageManager = appContext.packageManager

    /**
     * Номер последнего изменения списка пакетов (установка, удаление, обновление) с загрузки
     * системы. Дешёвый вопрос «менялось ли что-то», чтобы не перечитывать каталог при каждом
     * возврате в приложение; после перезагрузки номер начинается заново.
     */
    internal fun packageChangeSequence(): Int =
        packageManager.getChangedPackages(0)?.sequenceNumber ?: 0

    internal suspend fun load(): AppCatalogSnapshot = withContext(Dispatchers.IO) {
        val browserPackages = installedBrowserPackages()
        val telegramPackages = installedTelegramPackages()
        val youtubePackages = installedYouTubePackages()
        val discovery = discoverApplications()
        val vpnClients = installedVpnClients()
        val apps = discovery.applications
            .asSequence()
            .filterNot { it.packageName == appContext.packageName }
            .map { application ->
                InstalledApp(
                    packageName = application.packageName,
                    label = application.label,
                    system = application.system,
                    enabled = application.enabled,
                    suggestion = suggestedAppLabel(
                        packageName = application.packageName,
                        browserPackages = browserPackages.packages,
                        telegramPackages = telegramPackages.packages,
                        youtubePackages = youtubePackages.packages,
                    ),
                    sideloaded = !application.system && application.packageName !in vpnClients && usesNetwork(application.packageName) && installedFromFile(application.packageName),
                )
            }
            .distinctBy(InstalledApp::packageName)
            .sortedWith(
                compareBy<InstalledApp> { it.label.lowercase() }
                    .thenBy(InstalledApp::packageName),
            )
            .toList()
        AppCatalogSnapshot(
            apps = apps,
            discovery = discovery.summary,
            rawFailures = buildList {
                addAll(browserPackages.rawFailures)
                addAll(telegramPackages.rawFailures)
                addAll(youtubePackages.rawFailures)
                discovery.applications.flatMapTo(this) { it.rawFailures }
            },
        )
    }

    /** Other VPN clients: a phone of the project has a dozen of them, all from files, and none is the client of a home server (2026-12-25). */
    @Suppress("DEPRECATION")
    private fun installedVpnClients(): Set<String> = runCatching {
        packageManager.queryIntentServices(Intent(VpnService.SERVICE_INTERFACE), PackageManager.MATCH_ALL).mapNotNull { it.serviceInfo?.packageName }.toSet()
    }.getOrDefault(emptySet())

    private fun usesNetwork(packageName: String): Boolean =
        packageManager.checkPermission(Manifest.permission.INTERNET, packageName) == PackageManager.PERMISSION_GRANTED

    private fun installedFromFile(packageName: String): Boolean = runCatching {
        HomeApps.isFromFile(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                packageManager.getInstallSourceInfo(packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                packageManager.getInstallerPackageName(packageName)
            },
        )
    }.getOrDefault(false)

    private fun installedBrowserPackages(): HandlerPackagesResult {
        return handlerPackages(
            "BrowserHandlers",
            Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
                .addCategory(Intent.CATEGORY_BROWSABLE),
        )
    }

    private fun installedTelegramPackages(): HandlerPackagesResult = handlerPackages(
        "TelegramHandlers",
        Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=telegram"))
            .addCategory(Intent.CATEGORY_BROWSABLE),
    )

    private fun installedYouTubePackages(): HandlerPackagesResult = handlerPackages(
        "YouTubeHandlers",
        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
            .addCategory(Intent.CATEGORY_BROWSABLE),
        Intent(Intent.ACTION_VIEW, Uri.parse("https://youtu.be/dQw4w9WgXcQ"))
            .addCategory(Intent.CATEGORY_BROWSABLE),
        Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:dQw4w9WgXcQ"))
            .addCategory(Intent.CATEGORY_BROWSABLE),
    )

    private fun handlerPackages(
        operation: String,
        vararg intents: Intent,
    ): HandlerPackagesResult {
        val packages = linkedSetOf<String>()
        val rawFailures = mutableListOf<String>()
        intents.forEachIndexed { index, intent ->
            try {
                resolveActivities(intent)
                    .mapNotNullTo(packages) { it.activityInfo?.packageName }
            } catch (failure: Exception) {
                rawFailures += "$operation[$index]: $failure"
            }
        }
        return HandlerPackagesResult(packages = packages, rawFailures = rawFailures)
    }

    private fun discoverApplications(): AppDiscoveryReport = AppDiscoveryCoordinator(
        ownPackageName = appContext.packageName,
        primaryInventory = NamedAppDiscoverySource(
            id = AppDiscoverySourceId.InstalledApplications,
            source = AppDiscoverySource {
                installedApplications().map(::toDiscoveredApplication)
            },
        ),
        fallbackInventory = NamedAppDiscoverySource(
            id = AppDiscoverySourceId.InstalledPackages,
            source = AppDiscoverySource {
                installedPackageApplications().map(::toDiscoveredApplication)
            },
        ),
        supplements = listOf(
            NamedAppDiscoverySource(
                id = AppDiscoverySourceId.Launcher,
                source = AppDiscoverySource {
                    launcherApplications(Intent.CATEGORY_LAUNCHER)
                        .map(::toDiscoveredApplication)
                },
            ),
            NamedAppDiscoverySource(
                id = AppDiscoverySourceId.LeanbackLauncher,
                source = AppDiscoverySource {
                    launcherApplications(Intent.CATEGORY_LEANBACK_LAUNCHER)
                        .map(::toDiscoveredApplication)
                },
            ),
        ),
    ).discover()

    private fun toDiscoveredApplication(application: ApplicationInfo): DiscoveredApplication =
        applicationLabel(application).let { label ->
            DiscoveredApplication(
                packageName = application.packageName,
                label = label.label,
                system = application.flags and (
                    ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                ) != 0,
                enabled = application.enabled,
                rawFailures = label.rawFailures,
            )
        }

    private fun applicationLabel(application: ApplicationInfo): ApplicationLabelResult {
        return try {
            val loaded = application.loadLabel(packageManager).toString()
            ApplicationLabelResult(
                label = loaded.ifBlank { application.packageName },
                rawFailures = emptyList(),
            )
        } catch (failure: RuntimeException) {
            ApplicationLabelResult(
                label = application.packageName,
                rawFailures = listOf(
                    "loadLabel(${application.packageName}): $failure",
                ),
            )
        }
    }

    private fun launcherApplications(category: String): List<ApplicationInfo> =
        resolveActivities(
            Intent(Intent.ACTION_MAIN).addCategory(category),
        ).mapNotNull { it.activityInfo?.applicationInfo }

    @Suppress("DEPRECATION")
    private fun resolveActivities(intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
            )
        } else {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }

    @Suppress("DEPRECATION")
    private fun installedApplications(): List<ApplicationInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledApplications(
                PackageManager.ApplicationInfoFlags.of(
                    PackageManager.MATCH_DISABLED_COMPONENTS.toLong(),
                ),
            )
        } else {
            packageManager.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS)
        }

    @Suppress("DEPRECATION")
    private fun installedPackageApplications(): List<ApplicationInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledPackages(
                PackageManager.PackageInfoFlags.of(
                    PackageManager.MATCH_DISABLED_COMPONENTS.toLong(),
                ),
            )
        } else {
            packageManager.getInstalledPackages(PackageManager.MATCH_DISABLED_COMPONENTS)
        }.mapNotNull { it.applicationInfo }
}

object PopularAppSuggestions {
    private val labelsByPackage = mapOf(
        "com.openai.chatgpt" to "ChatGPT",
        "com.anthropic.claude" to "Claude",
        "com.google.android.apps.bard" to "Gemini",
        // The Gemini assistant runs inside the Google app, so Gemini needs it in the VPN too.
        "com.google.android.googlequicksearchbox" to "Google (для Gemini)",
        "com.google.android.apps.labs.language.tailwind" to "Gemini Notebook",
        "ai.mistral.chat" to "Mistral (Vibe)",
        "ai.perplexity.app.android" to "Perplexity",
        "com.microsoft.copilot" to "Microsoft Copilot",
        "com.deepseek.chat" to "DeepSeek",
        "ai.x.grok" to "Grok",
        "com.suno.android" to "Suno",
        "com.spotify.music" to "Spotify",
        "notion.id" to "Notion",
        "com.instagram.android" to "Instagram",
        "com.instagram.lite" to "Instagram Lite",
        // Owner 2026-12-26: Threads was in the catalogue of services and not here, so it stayed outside the VPN. CatalogAgreementTest holds the two together.
        "com.instagram.barcelona" to "Threads",
        "com.facebook.katana" to "Facebook",
        "com.facebook.lite" to "Facebook Lite",
        "com.facebook.orca" to "Messenger",
        // Closed in Russia: LinkedIn 2016, Viber 13.12.2024, Snapchat, Roblox December 2025 (Habr 973952, RBC 05.12.2025), Bluesky spring 2026 (vpnalert.com monitor).
        "com.viber.voip" to "Viber",
        "com.snapchat.android" to "Snapchat",
        "com.roblox.client" to "Roblox",
        "com.linkedin.android" to "LinkedIn",
        "xyz.blueskyweb.app" to "Bluesky",
        "com.twitter.android" to "X (Twitter)",
        "com.google.android.youtube" to "YouTube",
        "com.google.android.apps.youtube.music" to "YouTube Music",
        "app.revanced.android.youtube" to "YouTube ReVanced",
        "app.revanced.android.apps.youtube.music" to "YouTube Music ReVanced",
        "app.rvx.android.youtube" to "YouTube ReVanced Extended",
        "app.rvx.android.apps.youtube.music" to "YouTube Music ReVanced Extended",
        "com.vanced.android.youtube" to "YouTube Vanced",
        "com.vanced.android.apps.youtube.music" to "YouTube Music Vanced",
        "app.morphe.android.youtube" to "YouTube Morphe",
        "app.morphe.androoid.youtube" to "YouTube Morphe",
        "app.morphe.android.apps.youtube.music" to "YouTube Music Morphe",
        "org.telegram.messenger" to "Telegram",
        "org.telegram.messenger.beta" to "Telegram Beta",
        "org.telegram.messenger.web" to "Telegram Direct / FOSS",
        "org.thunderdog.challegram" to "Telegram X",
        "org.zastogram.messenger" to "ZaStoGram",
        "org.zastogram.messenger.beta" to "ZaStoGram Beta",
        "org.zastogram.messenger.web" to "ZaStoGram Direct",
        "tw.nekomimi.nekogram" to "Nekogram",
        "tw.nekomimi.nekogram.beta" to "Nekogram Beta",
        "nekox.messenger" to "NekoX",
        "xyz.nextalone.nagram" to "Nagram",
        "com.radolyn.ayugram" to "AyuGram",
        "com.exteragram.messenger" to "exteraGram",
        "it.belloworld.mercurygram" to "Mercurygram",
        "it.belloworld.mercurygram.beta" to "Mercurygram Beta",
        "uz.unnarsx.cherrygram" to "Cherrygram",
        "org.forkgram.messenger" to "Forkgram",
        "org.forkgram.classic" to "Forkgram Classic",
        "org.vidogram.messenger" to "Vidogram",
        "org.monogram" to "MonoGram",
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "com.discord" to "Discord",
        "org.thoughtcrime.securesms" to "Signal",
        "com.android.chrome" to "Chrome",
        "com.chrome.beta" to "Chrome Beta",
        "com.chrome.dev" to "Chrome Dev",
        "com.chrome.canary" to "Chrome Canary",
        "org.chromium.chrome" to "Chromium / Ultimatum",
        "org.chromium.chrome.dev" to "Chromium / Ultimatum Dev",
        "org.mozilla.firefox" to "Firefox",
        "org.mozilla.firefox_beta" to "Firefox Beta",
        "org.mozilla.fenix" to "Firefox Nightly",
        "org.mozilla.fennec_fdroid" to "Fennec F-Droid",
        "org.mozilla.focus" to "Firefox Focus",
        "com.microsoft.emmx" to "Microsoft Edge",
        "com.microsoft.emmx.beta" to "Microsoft Edge Beta",
        "com.microsoft.emmx.dev" to "Microsoft Edge Dev",
        "com.microsoft.emmx.canary" to "Microsoft Edge Canary",
        "com.brave.browser" to "Brave",
        "com.brave.browser_beta" to "Brave Beta",
        "com.brave.browser_nightly" to "Brave Nightly",
        "com.opera.browser" to "Opera",
        "com.opera.mini.native" to "Opera Mini",
        "com.opera.gx" to "Opera GX",
        "com.sec.android.app.sbrowser" to "Samsung Internet",
        "com.sec.android.app.sbrowser.beta" to "Samsung Internet Beta",
        "com.yandex.browser" to "Яндекс Браузер",
        "com.yandex.browser.beta" to "Яндекс Браузер Beta",
        "com.yandex.browser.lite" to "Яндекс Браузер Lite",
        "com.kiwibrowser.browser" to "Kiwi Browser",
        "com.duckduckgo.mobile.android" to "DuckDuckGo",
        "com.vivaldi.browser" to "Vivaldi",
        "com.vivaldi.browser.snapshot" to "Vivaldi Snapshot",
        "org.cromite.cromite" to "Cromite",
    )

    val packageNames: Set<String> = labelsByPackage.keys

    fun labelFor(packageName: String): String? = labelsByPackage[packageName]
}

private val nonBrowserPackages = setOf(
    // The Pyaterochka app exposes a generic web handler but is not a browser.
    "ru.pyaterochka.app.browser",
)

internal fun suggestedAppLabel(
    packageName: String,
    browserPackages: Set<String>,
    telegramPackages: Set<String> = emptySet(),
    youtubePackages: Set<String> = emptySet(),
): String? = PopularAppSuggestions.labelFor(packageName) ?: when {
    packageName in browserPackages && packageName !in nonBrowserPackages -> "Браузер"
    packageName in telegramPackages -> "Telegram-клиент"
    packageName in youtubePackages -> "YouTube-клиент"
    else -> null
}
