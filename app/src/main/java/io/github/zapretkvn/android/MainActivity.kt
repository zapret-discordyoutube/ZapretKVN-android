package io.github.zapretkvn.android

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import android.widget.Toast
import io.github.zapretkvn.android.diagnostics.DiagnosticDownloadsSaver
import io.github.zapretkvn.android.diagnostics.DiagnosticExporter
import io.github.zapretkvn.android.diagnostics.MainThreadGuard
import java.io.File
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.zapretkvn.android.ui.AppDependencies
import io.github.zapretkvn.android.importer.QuickLink
import io.github.zapretkvn.android.ui.TAB_REQUEST
import io.github.zapretkvn.android.ui.ZapretRoot
import io.github.zapretkvn.android.ui.nav.AppTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import io.github.zapretkvn.android.apps.AppsViewModel
import io.github.zapretkvn.android.profiles.ProfilesViewModel
import io.github.zapretkvn.android.routing.RoutingViewModel
import io.github.zapretkvn.android.ui.ThemeMode
import io.github.zapretkvn.core.designsystem.ZapretTheme
import io.github.zapretkvn.android.updates.SupportLinks
import io.github.zapretkvn.android.updates.UpdateState
import io.github.zapretkvn.android.vpn.external.ExternalControlComponent
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.android.vpn.VpnController

class MainActivity : ComponentActivity() {
    private val vpnController: VpnController
        get() = (application as ZapretApplication).container.vpnController
    private var pendingProfileId: String? = null
    private var pendingUpdateInstall = false
    private var installWhenReady = false
    private val updateController
        get() = (application as ZapretApplication).container.updateController
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val profileId = pendingProfileId
        pendingProfileId = null
        if (result.resultCode == Activity.RESULT_OK && profileId != null) {
            vpnController.start(profileId)
        } else {
            vpnController.publishMessage("Android не выдал разрешение VPN.")
            io.github.zapretkvn.android.clientreports.AppErrorFacts.permission("vpn_denied")
                ?.let((application as ZapretApplication).container.clientReporter::onAppError)
        }
    }
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        continueVpnPermissionRequest()
    }
    // Итог подтверждения приходит ещё и широковещательным сообщением сессии установки: здесь он не нужен.
    private val updateConfirmationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {}
    private val unknownSourceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val shouldContinue = pendingUpdateInstall
        pendingUpdateInstall = false
        if (shouldContinue && canRequestPackageInstalls()) {
            performUpdateInstall()
        } else if (shouldContinue) {
            vpnController.publishMessage("Android не разрешил установку из этого источника.")
        }
    }
    private val profilesViewModel: ProfilesViewModel by viewModels {
        (application as ZapretApplication).container.profilesViewModelFactory
    }
    private val appsViewModel: AppsViewModel by viewModels {
        (application as ZapretApplication).container.appsViewModelFactory
    }
    private val routingViewModel: RoutingViewModel by viewModels {
        (application as ZapretApplication).container.routingViewModelFactory
    }

    private val disconnectAsked = kotlinx.coroutines.flow.MutableStateFlow(false)

    override fun onStart() {
        super.onStart()
        // Opening the app refetches our own service's list once it is an hour old (a server-side change reaches people at once, s5x6 2026-12-07).
        (application as ZapretApplication).container.refreshServiceSubscriptionsIfStale()
        (application as ZapretApplication).container.sendPreviousCrashDiagnostics()
    }

    override fun onStop() {
        (application as ZapretApplication).container.clientReporter.saveWindow()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as ZapretApplication).container
        val dependencies = AppDependencies(
            profiles = profilesViewModel,
            apps = appsViewModel,
            routing = routingViewModel,
            vpn = vpnController,
            updates = updateController,
            startVpn = ::requestVpnStart,
            restartVpn = {
                if (vpnController.state.value is VpnConnectionState.Paused) {
                    vpnController.resumePaused()
                } else {
                    vpnController.restartIfConnected("Перезапуск пользователем")
                }
            },
            installUpdate = ::requestUpdateInstall,
            createDiagnosticShare = { container.diagnosticExporter.createShareIntent() },
            runPathTest = { includeNames, allServers, onProgress -> container.pathTestService.run(includeNames, allServers, onProgress) },
            resolveSupportUrl = { withContext(Dispatchers.IO) { SupportLinks.resolve() } },
            directServices = container.directServiceChecker.state,
            checkServicesDirect = container.directServiceChecker::check,
            breaks = container.breakHistory,
            dropsHint = container.dropsHint,
            fullHint = container.fullHint,
            masking = container.maskingActions,
            maskingTuner = container.maskingTuner,
            failureReport = container.clientReporter.failureReport,
            installCode = container.clientReporter.installCode,
            problems = container.clientReporter.let { io.github.zapretkvn.android.ui.ProblemsPort(it.problemVersion, it::problemList, it::clearProblems) },
            lineResults = container.clientReporter.lineResults,
            sendFailureReport = container.clientReporter::forceReport,
            serviceLines = container.clientReporter,
            deviceLink = container.deviceLink,
            disconnectAsked = disconnectAsked,
        )
        observeUpdates()
        syncExternalControlComponent(container)
        val reopened = intent.getBooleanExtra(MainThreadGuard.EXTRA_REOPENED, false)
        // After a failure of the window nothing is switched on: the person may have switched the VPN off a moment before.
        if (savedInstanceState == null && !reopened) connectOnLaunchIfEnabled(container)
        if (savedInstanceState == null && reopened) {
            val unbroken = if (vpnController.state.value is VpnConnectionState.Connected) " VPN не прерывался." else ""
            vpnController.publishMessage("Окно открылось заново после ошибки.$unbroken")
        }
        val initialSettings = profilesViewModel.state.value.settings
        val initialAppearance = initialSettings.themeMode to initialSettings.dynamicColor
        setContent {
            // Корень читает только оформление: остальное собирают сами экраны.
            val appearance by remember {
                profilesViewModel.state
                    .map { it.settings.themeMode to it.settings.dynamicColor }
                    .distinctUntilChanged()
            }.collectAsStateWithLifecycle(initialValue = initialAppearance)
            val (themeMode, dynamicColor) = appearance
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (themeMode) {
                ThemeMode.System -> systemDark
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
                ThemeMode.Amoled -> true
            }
            DisposableEffect(darkTheme) {
                val systemBarStyle = if (darkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = systemBarStyle, navigationBarStyle = systemBarStyle)
                onDispose {}
            }
            ZapretTheme(
                darkTheme = darkTheme,
                amoledTheme = themeMode == ThemeMode.Amoled,
                dynamicColor = dynamicColor,
            ) {
                ZapretRoot(dependencies)
            }
        }
        if (savedInstanceState == null) handleIntent(intent)
    }

    /**
     * Разовая проверка обновлений при запуске (в Stable обновление скачивается само) и открытие
     * подтверждения установки, когда пользователь уже нажал «Установить».
     */
    /**
     * «Подключаться при запуске» (по умолчанию выключено, как на ПК): только холодный
     * старт экрана, а не поворот; VPN уже работает или профиля нет — ничего не делаем.
     */
    private fun connectOnLaunchIfEnabled(container: AppContainer) {
        lifecycleScope.launch {
            val settings = container.uiSettingsStore.settings.first()
            val profileId = settings.activeProfileId ?: return@launch
            if (settings.connectOnLaunch && vpnController.state.value is VpnConnectionState.Stopped) {
                requestVpnStart(profileId)
            }
        }
    }

    /**
     * Приёмник внешнего управления включён в системе ровно тогда, когда включён
     * переключатель: следим за настройкой и при каждом открытии приложения сверяем
     * состояние (оно переживает перезапуск, а после очистки данных настройка снова выключена).
     */
    private fun syncExternalControlComponent(container: AppContainer) {
        lifecycleScope.launch {
            container.uiSettingsStore.settings
                .map { it.externalControl.enabled }
                .distinctUntilChanged()
                .collect { enabled -> ExternalControlComponent.apply(applicationContext, enabled) }
        }
    }

    private fun observeUpdates() {
        lifecycleScope.launch {
            val settings = profilesViewModel.state.first { it.initialized }.settings
            updateController.checkOnce(settings.updateChannel)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                updateController.state.collect { updateState ->
                    if (updateState is UpdateState.Ready && installWhenReady) {
                        installWhenReady = false
                        requestUpdateInstall()
                    }
                    if (updateState is UpdateState.Ready && updateState.needsConfirmation &&
                        updateController.consumeConfirmationLaunchRequest()
                    ) {
                        launchUpdateConfirmation()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        if (intent.action == ACTION_INSTALL_UPDATE) {
            intent.action = null
            // Процесс мог быть запущен самим уведомлением: проверка ещё не закончилась, установим, когда APK будет готов.
            if (updateController.state.value is UpdateState.Ready) requestUpdateInstall() else installWhenReady = true
            return
        }
        if (intent.action == ACTION_OPEN_TAILSCALE) {
            intent.action = null
            vpnController.requestPage(io.github.zapretkvn.android.ui.settings.SettingsPage.Tailscale.id)
            return
        }
        if (intent.action == ACTION_SAVE_DIAGNOSTIC) {
            intent.action = null
            saveDiagnosticToDownloads()
            return
        }
        if (intent.action == ACTION_REQUEST_VPN_START) {
            val profileId = intent.getStringExtra(EXTRA_PROFILE_ID).orEmpty()
            intent.action = null
            intent.removeExtra(EXTRA_PROFILE_ID)
            if (profileId.isNotBlank()) requestVpnStart(profileId)
            return
        }
        intent.quickLink()?.let { link ->
            intent.action = null
            intent.data = null
            openQuickLink(link)
            return
        }
        val uri = intent.externalImportUri() ?: return
        profilesViewModel.importDocument(uri)
    }

    /** A tapped link ([QuickLink]). Nothing is added and the VPN is not stopped without the person's word on the screen. */
    private fun openQuickLink(text: String) {
        val container = (application as ZapretApplication).container
        when (val link = QuickLink.parse(text)) {
            is QuickLink.Import -> profilesViewModel.importTapped(link.url, link.name)
            is QuickLink.Raw -> profilesViewModel.importTapped(link.text)
            QuickLink.Connect -> connectByLink(container)
            QuickLink.Disconnect -> askDisconnect()
            QuickLink.Toggle -> if (vpnIsOff()) connectByLink(container) else askDisconnect()
            QuickLink.Update -> updateByLink(container)
            is QuickLink.Open -> vpnController.requestPage(pageOf(link.page))
            // An ordinary address shared as text is a subscription; anything else has no meaning here.
            QuickLink.Unknown ->
                if (text.startsWith("https://", ignoreCase = true)) profilesViewModel.importTapped(text)
                else profilesViewModel.showMessage("Эту ссылку приложение не понимает.")
        }
    }

    private fun vpnIsOff(): Boolean = vpnController.state.value.let { it is VpnConnectionState.Stopped || it is VpnConnectionState.Paused || it is VpnConnectionState.Error }

    private fun askDisconnect() {
        if (vpnIsOff()) vpnController.publishMessage("VPN уже отключён.") else disconnectAsked.value = true
    }

    private fun connectByLink(container: AppContainer) {
        if (vpnController.state.value is VpnConnectionState.Paused) {
            vpnController.resumePaused()
            return
        }
        if (!vpnIsOff()) {
            vpnController.publishMessage("VPN уже включён.")
            return
        }
        lifecycleScope.launch {
            val profileId = container.uiSettingsStore.settings.first().activeProfileId
            if (profileId == null) {
                vpnController.requestPage(TAB_REQUEST + AppTab.Subscriptions.name)
                profilesViewModel.showMessage("Сначала добавьте подписку или сервер.")
            } else {
                requestVpnStart(profileId)
            }
        }
    }

    private fun updateByLink(container: AppContainer) {
        lifecycleScope.launch {
            profilesViewModel.showMessage("Обновляю подписки…")
            val report = withContext(Dispatchers.IO) { container.subscriptionAutoRefresher.refreshAll() }
            profilesViewModel.showMessage(
                when {
                    report.updated == 0 && report.skipped == 0 -> "Подписок для обновления нет."
                    report.skipped == 0 -> "Подписки обновлены."
                    else -> "Обновлено подписок: ${report.updated}, не обновилось: ${report.skipped}."
                },
            )
        }
    }

    private fun pageOf(page: String): String = when (page) {
        "home" -> TAB_REQUEST + AppTab.Home.name
        "subscriptions" -> TAB_REQUEST + AppTab.Subscriptions.name
        "servers" -> TAB_REQUEST + AppTab.Servers.name
        "services" -> TAB_REQUEST + AppTab.Services.name
        "routing" -> TAB_REQUEST + AppTab.Routing.name
        "settings" -> TAB_REQUEST + AppTab.Settings.name
        else -> page // the same ids as the pages of the settings: devices, masking, diagnostics, updates
    }

    /** Действие «Сохранить в Загрузки» окна отправки диагностики: копия последнего архива, итог показывает тост. */
    private fun saveDiagnosticToDownloads() {
        val appContext = applicationContext
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                val source = File(File(appContext.cacheDir, DiagnosticExporter.DIRECTORY_NAME), DiagnosticExporter.FILE_NAME)
                DiagnosticDownloadsSaver.save(appContext, source)
            }
            Toast.makeText(
                appContext,
                saved?.let { "Сохранено в Загрузки: $it" } ?: "Не удалось сохранить в Загрузки",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun requestVpnStart(profileId: String) {
        pendingProfileId = profileId
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            continueVpnPermissionRequest()
        }
    }

    private fun continueVpnPermissionRequest() {
        val profileId = pendingProfileId ?: return
        val permissionIntent = vpnController.permissionIntent()
        if (permissionIntent == null) {
            pendingProfileId = null
            vpnController.start(profileId)
        } else {
            try {
                vpnPermissionLauncher.launch(permissionIntent)
            } catch (_: ActivityNotFoundException) {
                // Firmware without the system VPN consent dialog (some TV boxes): Android cannot grant VPN at all.
                pendingProfileId = null
                vpnController.publishMessage("Android не открыл запрос разрешения VPN: на устройстве нет системного окна VPN.")
                io.github.zapretkvn.android.clientreports.AppErrorFacts.permission("vpn_no_dialog")
                    ?.let((application as ZapretApplication).container.clientReporter::onAppError)
            }
        }
    }

    /** Установка по нажатию пользователя: плашка на Главной, страница настроек или уведомление. */
    private fun requestUpdateInstall() {
        val state = updateController.state.value as? UpdateState.Ready ?: return
        // Подтверждение уже запрошено системой: разрешение на неизвестные источники проверяет сама Android.
        if (state.needsConfirmation) {
            performUpdateInstall()
            return
        }
        if (!canRequestPackageInstalls()) {
            pendingUpdateInstall = true
            try {
                unknownSourceLauncher.launch(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:$packageName".toUri(),
                    ),
                )
            } catch (_: ActivityNotFoundException) {
                pendingUpdateInstall = false
                vpnController.publishMessage("Android не открыл настройку установки из источника.")
            } catch (_: SecurityException) {
                pendingUpdateInstall = false
                vpnController.publishMessage("Android запретил открыть настройку установки.")
            }
            return
        }
        performUpdateInstall()
    }

    private fun canRequestPackageInstalls(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()

    private fun performUpdateInstall() {
        val state = updateController.state.value as? UpdateState.Ready ?: return
        if (state.needsConfirmation) launchUpdateConfirmation() else updateController.install(userInitiated = true)
    }

    private fun launchUpdateConfirmation() {
        val confirmation = updateController.confirmationIntent() ?: return
        try {
            updateConfirmationLauncher.launch(confirmation)
        } catch (_: ActivityNotFoundException) {
            vpnController.publishMessage("Системный установщик APK не найден.")
        } catch (_: SecurityException) {
            vpnController.publishMessage("Android запретил запуск системной установки.")
        }
    }

    companion object {
        const val ACTION_REQUEST_VPN_START =
            "io.github.zapretkvn.android.action.REQUEST_VPN_START"
        const val EXTRA_PROFILE_ID = "profile_id"

        /** Нажатие на уведомление «Обновление готово — нажмите, чтобы установить». */
        const val ACTION_OPEN_TAILSCALE = "io.github.zapretkvn.android.action.OPEN_TAILSCALE"
        const val ACTION_INSTALL_UPDATE = "io.github.zapretkvn.android.action.INSTALL_UPDATE"

        /** Действие окна отправки диагностики «Сохранить в Загрузки» (Android 14+), см. [DiagnosticDownloadsSaver]. */
        const val ACTION_SAVE_DIAGNOSTIC = "io.github.zapretkvn.android.action.SAVE_DIAGNOSTIC"
    }
}

/** The link of a tapped address, or the one inside a text another app shared; null = this is a file or nothing of ours. */
private fun Intent.quickLink(): String? = when (action) {
    Intent.ACTION_VIEW -> dataString?.takeIf(QuickLink::handles)
    Intent.ACTION_SEND -> getStringExtra(Intent.EXTRA_TEXT)
        ?.takeIf { IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java) == null }
        ?.let(QuickLink::inText)
    else -> null
}

private fun Intent.externalImportUri(): Uri? {
    if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND) return null
    val streamUri = IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)
    val clipUri = clipData
        ?.takeIf { it.itemCount == 1 }
        ?.getItemAt(0)
        ?.uri
    val uri = if (action == Intent.ACTION_VIEW) {
        data ?: streamUri ?: clipUri
    } else {
        streamUri ?: clipUri ?: data
    }
    return uri?.takeIf { it.scheme in setOf("content", "file", "android.resource") }
}
