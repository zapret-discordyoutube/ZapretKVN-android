package io.github.zapretkvn.android.ui.servers

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import io.github.zapretkvn.android.importer.QR_PROMPT_IMPORT
import io.github.zapretkvn.android.importer.qrScanOptions
import io.github.zapretkvn.android.profiles.ProfilesViewModel
import io.github.zapretkvn.android.profiles.SubscriptionLinkPrompt

private val IMPORT_MIME_TYPES = arrayOf(
    "application/json",
    "application/x-wireguard-profile",
    "application/x-amneziawg-profile",
    "text/plain",
    "application/octet-stream",
)

/**
 * Возвращает действия импорта и сама рисует связанные с ними диалоги
 * (ссылка, выбор QR-источника, отказ в камере, подписка из QR).
 */
@Composable
internal fun rememberProfileImporter(
    viewModel: ProfilesViewModel,
    subscriptionLinkPrompt: SubscriptionLinkPrompt?,
    hideServerAddresses: Boolean,
): ProfileImporter {
    var urlDialogOpen by rememberSaveable { mutableStateOf(false) }
    var qrSourceDialogOpen by rememberSaveable { mutableStateOf(false) }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }
    var pickerMissing by rememberSaveable { mutableStateOf(false) }
    var phoneDialogOpen by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current

    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::importDocument)
    }
    val qrImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::importQrImage)
    }
    // The system document picker is another app: some TV boxes and stripped firmware have none, and launch() then
    // throws (field check #3 2026-11-23: crash:ActivityNotFoundException from a Compose click on 0.6.49).
    val openDocument = { launch: () -> Unit ->
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            pickerMissing = true
        }
    }
    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.takeIf(String::isNotBlank)?.let(viewModel::importQr)
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) qrLauncher.launch(qrScanOptions(QR_PROMPT_IMPORT)) else cameraDenied = true
    }
    val requestCamera = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            qrLauncher.launch(qrScanOptions(QR_PROMPT_IMPORT))
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    if (urlDialogOpen) {
        UrlImportDialog(
            initialUrl = "",
            hideServerAddresses = hideServerAddresses,
            onDismiss = { urlDialogOpen = false },
            onImport = { url, identity ->
                urlDialogOpen = false
                viewModel.importUrl(url, identity)
            },
        )
    }
    subscriptionLinkPrompt?.let { SubscriptionPromptDialog(viewModel, it, hideServerAddresses) }
    if (qrSourceDialogOpen) {
        AlertDialog(
            onDismissRequest = { qrSourceDialogOpen = false },
            title = { Text("Считать QR-код") },
            text = { Text("Выберите камеру или изображение из галереи.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        qrSourceDialogOpen = false
                        requestCamera()
                    },
                ) { Text("Камера") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        qrSourceDialogOpen = false
                        openDocument { qrImageLauncher.launch(arrayOf("image/*")) }
                    },
                ) { Text("Галерея") }
            },
        )
    }
    if (cameraDenied) {
        AlertDialog(
            onDismissRequest = { cameraDenied = false },
            title = { Text("Камера недоступна") },
            text = { Text("Разрешение камеры нужно только на время открытия QR-сканера.") },
            confirmButton = {
                TextButton(onClick = { cameraDenied = false }) { Text("Понятно") }
            },
        )
    }

    if (phoneDialogOpen) {
        PhoneSendDialog(
            onDismiss = { phoneDialogOpen = false },
            onText = { text -> phoneDialogOpen = false; viewModel.importFromPhone(text) },
        )
    }

    if (pickerMissing) {
        AlertDialog(
            onDismissRequest = { pickerMissing = false },
            title = { Text("Не открылся выбор файла") },
            text = { Text("На устройстве нет приложения для выбора файлов. Добавьте сервер по ссылке, из буфера обмена или камерой.") },
            confirmButton = {
                TextButton(onClick = { pickerMissing = false }) { Text("Понятно") }
            },
        )
    }

    return remember(viewModel, fileLauncher) {
        ProfileImporter(
            pickFile = { openDocument { fileLauncher.launch(IMPORT_MIME_TYPES) } },
            pasteClipboard = viewModel::importClipboard,
            askUrl = { urlDialogOpen = true },
            askQr = { qrSourceDialogOpen = true },
            askPhone = { phoneDialogOpen = true },
        )
    }
}

/** The form for a subscription link read from a code, on a page that has no importer of its own («Устройства»). */
@Composable
internal fun SubscriptionPromptHost(viewModel: ProfilesViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    state.subscriptionLinkPrompt?.let { SubscriptionPromptDialog(viewModel, it, state.settings.hideServerAddresses) }
}

@Composable
private fun SubscriptionPromptDialog(viewModel: ProfilesViewModel, prompt: SubscriptionLinkPrompt, hideServerAddresses: Boolean) {
    UrlImportDialog(
        initialUrl = prompt.url,
        title = prompt.origin.title,
        hideServerAddresses = hideServerAddresses,
        onDismiss = viewModel::closeSubscriptionLinkPrompt,
        onImport = viewModel::importPromptedSubscription,
    )
}
