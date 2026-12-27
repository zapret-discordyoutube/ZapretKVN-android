package io.github.zapretkvn.android.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.android.diagnostics.DiagnosticAttemptOutcome
import io.github.zapretkvn.android.diagnostics.DiagnosticConnectionAttempt
import io.github.zapretkvn.android.diagnostics.DiagnosticState
import io.github.zapretkvn.android.diagnostics.DiagnosticStopAttempt
import io.github.zapretkvn.android.vpn.VpnConnectionState
import io.github.zapretkvn.core.designsystem.DiagnosticShareButton
import io.github.zapretkvn.core.designsystem.PathTestButton
import io.github.zapretkvn.core.designsystem.FactRow
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons
import io.github.zapretkvn.core.designsystem.toneColor
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun ProblemsContent(problems: List<ProblemLine>, onClear: () -> Unit) {
    if (problems.isEmpty()) {
        Text("Ошибок нет.", style = MaterialTheme.typography.bodyMedium)
        return
    }
    problems.forEach { problem ->
        Column(Modifier.fillMaxWidth().testTag("diagnostic-problem")) {
            Text(
                "${problem.severity} · ${problem.title}",
                color = toneColor(if (problem.bad) Tone.Bad else Tone.Warning),
                style = MaterialTheme.typography.titleSmall,
            )
            SelectionContainer {
                Text(problem.text, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            HintText(if (problem.count > 1) "${problem.last}, раз: ${problem.count}" else problem.last)
        }
    }
    TextButton(onClick = onClear, modifier = Modifier.testTag("diagnostic-problems-clear")) { Text("Очистить список") }
}

@Composable
fun DiagnosticsScreen(
    contentPadding: PaddingValues,
    appInfo: AppInfo,
    vpnState: VpnConnectionState,
    diagnostics: DiagnosticState,
    onCreateDiagnosticShare: suspend () -> Intent,
    onClearDnsCache: () -> Unit,
    /** «Проверить соединение»: один полный журнал проверки пути до серверов. */
    onRunPathTest: suspend (Boolean, Boolean, (Int, Int) -> Unit) -> Intent = { _, _, _ -> Intent() },
    /** Адрес страницы обращений: открытое зеркало сайта или входная страница Zapret Links; пустая строка — не открывать. */
    onResolveSupportUrl: suspend () -> String = { "" },
    /** The install's short code («KVN-3F9A-C21B-7E04»): a screenshot of it lets support find this install's reports and journals (owner 2026-12-07). */
    installCode: String = "",
    /** Errors and warnings with a type and a severity, the worst first (owner 2026-12-26). */
    problems: List<ProblemLine> = emptyList(),
    onClearProblems: () -> Unit = {},
) {
    var toggled by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var logsExpanded by rememberSaveable { mutableStateOf(false) }
    val hasError = diagnostics.lastFailure != null
    val defaults = remember(hasError) { defaultExpandedSections(hasError) }
    fun expanded(key: String) = isSectionExpanded(key, defaults, toggled)
    val onToggle: (String) -> Unit = { key -> toggled = toggleSection(key, toggled) }

    val summary = summarizeDiagnostics(vpnState, diagnostics)
    // Слияние и сортировка 80 строк — только когда лог раскрыт и строки менялись.
    val logs = remember(logsExpanded, diagnostics.applicationLogs, diagnostics.coreLogs) {
        if (logsExpanded) diagnostics.logs else emptyList()
    }
    val logCount = if (logsExpanded) logs.size else diagnostics.applicationLogs.size + diagnostics.coreLogs.size

    SettingsPageList(contentPadding, tag = "diagnostics-screen") {
        item(key = "summary", contentType = "summary") {
            SummaryCard(summary, vpnState, onCreateDiagnosticShare, onResolveSupportUrl)
        }

        item(key = DiagnosticsSections.Problems, contentType = "section") {
            CollapsibleCard(
                title = "Ошибки и предупреждения",
                summary = problems.firstOrNull()?.let { "${it.severity} · ${it.title}" } ?: "Ошибок нет",
                expanded = expanded(DiagnosticsSections.Problems),
                onToggle = { onToggle(DiagnosticsSections.Problems) },
                headerTag = "diagnostic-problems-toggle",
            ) {
                ProblemsContent(problems, onClearProblems)
            }
        }

        if (installCode.isNotBlank()) item(key = "install-code", contentType = "install-code") {
            ZapretCard {
                Text("Код установки", style = MaterialTheme.typography.titleSmall)
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(installCode, style = MaterialTheme.typography.titleMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace), modifier = Modifier.testTag("diagnostics-install-code"))
                }
                HintText(
                    "Назовите его поддержке или пришлите снимок экрана: по нему находятся отчёты и журналы этой установки. " +
                        "Если подписка из бота Zapret VPN, поддержка видит их и на карточке вашего аккаунта.",
                )
            }
        }

        item(key = "path-test", contentType = "path-test") {
            ZapretCard {
                Text("Проверка соединения", style = MaterialTheme.typography.titleSmall)
                HintText(
                    "Проверяет DNS, TCP и рукопожатие до сохранённых серверов теми же клиентами, что и подключение, " +
                        "12 попыток на сервер, и собирает один полный журнал. Пароли и ключи в него не попадают. " +
                        "Для чистого замера выключите VPN.",
                )
                PathTestButton(onRunPathTest = onRunPathTest, modifier = Modifier.fillMaxWidth())
            }
        }

        item(key = DiagnosticsSections.Error, contentType = "section") {
            val failure = diagnostics.lastFailure
            CollapsibleCard(
                title = "Последняя ошибка",
                summary = failure?.let { "${it.supportCode} · ${it.type.title}" }
                    ?: "Ошибок текущего запуска нет",
                expanded = expanded(DiagnosticsSections.Error),
                onToggle = { onToggle(DiagnosticsSections.Error) },
            ) {
                if (failure == null) {
                    Text("Ошибок текущего запуска нет.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(
                        "${failure.supportCode} · ${failure.type.title}",
                        modifier = Modifier.testTag("diagnostic-error-type"),
                        color = toneColor(Tone.Bad),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(failure.message, style = MaterialTheme.typography.bodyMedium)
                    failure.technicalDetail?.let { detail ->
                        HintText("Технически: $detail")
                    }
                }
            }
        }

        item(key = DiagnosticsSections.Connect, contentType = "section") {
            CollapsibleCard(
                title = "Подключение (этапы)",
                summary = connectSectionSummary(diagnostics.connectionAttempt),
                expanded = expanded(DiagnosticsSections.Connect),
                onToggle = { onToggle(DiagnosticsSections.Connect) },
                headerTag = "diagnostic-timeline-toggle",
            ) {
                ConnectionContent(diagnostics)
            }
        }

        item(key = DiagnosticsSections.Stop, contentType = "section") {
            CollapsibleCard(
                title = "Остановка (этапы)",
                summary = stopSectionSummary(diagnostics.stopAttempt),
                expanded = expanded(DiagnosticsSections.Stop),
                onToggle = { onToggle(DiagnosticsSections.Stop) },
                headerTag = "diagnostic-stop-timeline-toggle",
            ) {
                StopContent(diagnostics.stopAttempt)
            }
        }

        item(key = DiagnosticsSections.Crash, contentType = "section") {
            CollapsibleCard(
                title = "Предыдущий сбой",
                summary = crashSectionSummary(diagnostics),
                expanded = expanded(DiagnosticsSections.Crash),
                onToggle = { onToggle(DiagnosticsSections.Crash) },
            ) {
                CrashContent(diagnostics, appInfo)
            }
        }

        item(key = DiagnosticsSections.Environment, contentType = "section") {
            CollapsibleCard(
                title = "Среда",
                summary = "Zapret KVN ${appInfo.versionName} · Android ${appInfo.androidRelease}",
                expanded = expanded(DiagnosticsSections.Environment),
                onToggle = { onToggle(DiagnosticsSections.Environment) },
            ) {
                EnvironmentContent(diagnostics, appInfo)
            }
        }

        item(key = DiagnosticsSections.Network, contentType = "section") {
            val lines = networkLines(diagnostics.network)
            CollapsibleCard(
                title = "Сеть Android",
                summary = lines.first(),
                expanded = expanded(DiagnosticsSections.Network),
                onToggle = { onToggle(DiagnosticsSections.Network) },
            ) {
                lines.forEachIndexed { index, line ->
                    Text(
                        line,
                        style = if (index == 0) {
                            MaterialTheme.typography.bodyMedium
                        } else {
                            MaterialTheme.typography.bodySmall
                        },
                    )
                }
            }
        }

        item(key = "logs", contentType = "logs-header") {
            ZapretCard {
                Text("Логи", style = MaterialTheme.typography.titleMedium)
                HintText(logsSectionHint(diagnostics.logStreamActive))
                HintText(
                    "Ядро: получено ${diagnostics.coreLogStats.receivedLines}, " +
                        "схлопнуто ${diagnostics.coreLogStats.coalescedLines}, " +
                        "отброшено ${diagnostics.coreLogStats.droppedLines}.",
                )
                OutlinedButton(
                    onClick = { logsExpanded = !logsExpanded },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("diagnostic-logs-toggle"),
                ) { Text(logsToggleLabel(logsExpanded, logCount)) }
                if (logsExpanded && logs.isEmpty()) Text("Строк логов пока нет.")
            }
        }
        itemsIndexed(
            items = logs,
            key = { index, _ -> "log-$index" },
            contentType = { _, _ -> "log-line" },
        ) { _, line ->
            Text(
                logLineText(line),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = Spacing.m, vertical = 2.dp),
            )
        }

        item(key = DiagnosticsSections.CoreErrors, contentType = "section") {
            CollapsibleCard(
                title = "Ошибки ядра",
                summary = "Записей: ${diagnostics.runtimeErrors.size}",
                expanded = expanded(DiagnosticsSections.CoreErrors),
                onToggle = { onToggle(DiagnosticsSections.CoreErrors) },
            ) {
                HintText("Исходные сообщения ядра. Секреты скрыты; неизвестные ошибки тоже сохраняются.")
                if (diagnostics.runtimeErrors.isEmpty()) {
                    Text("Ошибок ядра нет.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                            diagnostics.runtimeErrors.forEach { record ->
                                Text(
                                    runtimeErrorText(record),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }
        }

        diagnostics.effectiveOverlay?.let { overlay ->
            item(key = DiagnosticsSections.Overlay, contentType = "section") {
                CollapsibleCard(
                    title = "Effective overlay",
                    summary = "Структура управляемых настроек ядра",
                    expanded = expanded(DiagnosticsSections.Overlay),
                    onToggle = { onToggle(DiagnosticsSections.Overlay) },
                ) {
                    HintText("Только структура managed zapret-* без адресов, правил сопоставления и учётных данных.")
                    Text(
                        overlay,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        item(key = "footer", contentType = "footer") {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                OutlinedButton(
                    onClick = onClearDnsCache,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("Очистить DNS-кэш и перезапустить ядро") }
                HintText(
                    "Журнал хранится на этом устройстве, не больше 100 МБ, старые записи стираются сами. " +
                        "Временный архив удаляется при следующем запуске.",
                )
            }
        }
    }
}

@Composable
private fun SummaryCard(
    summary: DiagnosticsSummary,
    vpnState: VpnConnectionState,
    onCreateDiagnosticShare: suspend () -> Intent,
    onResolveSupportUrl: suspend () -> String,
) {
    // Страница обращений предлагается, когда отчёт уже ушёл в окно отправки.
    var shared by remember { mutableStateOf(false) }
    ZapretCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Icon(
                if (summary.ok) ZapretIcons.Ok else ZapretIcons.Warning,
                contentDescription = null,
                tint = toneColor(if (summary.ok) Tone.Good else Tone.Bad),
                modifier = Modifier.size(24.dp),
            )
            Text(
                summary.headline,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "Текущее состояние",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(vpnState.diagnosticLabel(), style = MaterialTheme.typography.bodyLarge)
        }
        val uploads = io.github.zapretkvn.core.designsystem.DiagnosticUploadHook.upload != null
        DiagnosticShareButton(
            label = if (uploads) "Отправить диагностику" else "Экспортировать диагностику",
            onCreateDiagnosticShare = onCreateDiagnosticShare,
            modifier = Modifier.fillMaxWidth(),
            onShared = { shared = true },
        )
        HintText(
            if (uploads) {
                "Сводка без секретов и журнал работы за последнее время сразу уходят в поддержку, ещё 10 минут после нажатия досылаются новые строки. " +
                    "В журнале есть домены и IP-адреса, в том числе адрес вашего сервера. «Передать файлом» — тот же архив через системное окно отправки."
            } else {
                "Создаёт архив: сводку без секретов и подробный журнал работы за последнее время. " +
                    "В журнале есть домены и IP-адреса, в том числе адрес вашего сервера: отправляйте архив только тем, кому доверяете. " +
                    "Затем открывается системное окно отправки."
            },
        )
        if (shared) {
            SupportPageButton(onResolveSupportUrl)
        }
    }
}

/** «Открыть страницу обращений»: рабочее зеркало сайта проекта, иначе входная страница Zapret Links. */
@Composable
private fun SupportPageButton(onResolveSupportUrl: suspend () -> String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        OutlinedButton(
            enabled = !opening,
            onClick = {
                scope.launch {
                    opening = true
                    error = null
                    try {
                        val url = onResolveSupportUrl()
                        if (url.isNotBlank()) {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: ActivityNotFoundException) {
                        error = "Не найден браузер, чтобы открыть страницу обращений."
                    } catch (_: Throwable) {
                        error = "Не удалось открыть страницу обращений."
                    } finally {
                        opening = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open-support-page"),
        ) {
            if (opening) {
                CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp).size(18.dp), strokeWidth = 2.dp)
            }
            Text("Открыть страницу обращений")
        }
        HintText(
            error ?: "Создайте обращение и приложите отправленный файл. Страница открывается на рабочем " +
                "зеркале сайта проекта, а если приложение не нашло ни одного — через входную страницу " +
                "Zapret Links, где зеркала проверяет сам браузер.",
        )
    }
}

/** Таймлайн этапов — один компонент и для подключения, и для остановки. */
@Composable
fun StageTimeline(lines: List<StageLineUi>, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        lines.forEach { line ->
            Text(
                line.text,
                style = MaterialTheme.typography.bodySmall,
                color = if (line.failed) toneColor(Tone.Bad) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ConnectionContent(diagnostics: DiagnosticState) {
    val attempt: DiagnosticConnectionAttempt? = diagnostics.connectionAttempt
    if (attempt == null) {
        Text("Замеры появятся после следующей попытки подключения.", style = MaterialTheme.typography.bodyMedium)
        return
    }
    Text(
        connectionOutcomeTitle(attempt.outcome, attempt.totalDurationMillis),
        style = MaterialTheme.typography.titleSmall,
        color = if (attempt.outcome == DiagnosticAttemptOutcome.Failed) {
            toneColor(Tone.Bad)
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    )
    HintText("Триггер: ${attempt.trigger}")
    runningStageText(attempt.stages)?.let { HintText(it) }
    slowestStageText(attempt.slowestCompletedStage)?.let {
        HintText(it, modifier = Modifier.testTag("diagnostic-slowest-stage"))
    }
    StageTimeline(remember(attempt.stages) { stageLines(attempt.stages) })
    if (diagnostics.previousConnectionAttempts.isNotEmpty()) {
        Text("Предыдущие попытки", style = MaterialTheme.typography.titleSmall)
        diagnostics.previousConnectionAttempts.takeLast(2).asReversed().forEach { previous ->
            Text(
                previousAttemptLine(previous),
                style = MaterialTheme.typography.bodySmall,
                color = if (previous.outcome == DiagnosticAttemptOutcome.Failed) {
                    toneColor(Tone.Bad)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
    HintText("Замеры делаются только в моменты запуска: без таймеров и фонового трафика.")
}

@Composable
private fun StopContent(attempt: DiagnosticStopAttempt?) {
    if (attempt == null) {
        Text("Замеры появятся после следующей остановки VPN.", style = MaterialTheme.typography.bodyMedium)
        return
    }
    Text(stopTitle(attempt), style = MaterialTheme.typography.titleSmall)
    runningStageText(attempt.stages)?.let { HintText(it) }
    slowestStageText(attempt.slowestCompletedStage)?.let {
        HintText(it, modifier = Modifier.testTag("diagnostic-stop-slowest-stage"))
    }
    StageTimeline(remember(attempt.stages) { stageLines(attempt.stages) })
    HintText("Туннель закрывается раньше клиентов и ядра; каждый этап измеряется отдельно.")
}

@Composable
private fun CrashContent(diagnostics: DiagnosticState, appInfo: AppInfo) {
    var stackExpanded by rememberSaveable { mutableStateOf(false) }
    val crash = diagnostics.previousCrash
    if (crash == null) {
        Text("Сохранённых сбоев приложения нет.", style = MaterialTheme.typography.bodyMedium)
    } else {
        Text(
            crash.exceptionType,
            color = toneColor(Tone.Bad),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.testTag("diagnostic-previous-crash"),
        )
        Text(formatDiagnosticTimestamp(crash.occurredAtEpochMillis), style = MaterialTheme.typography.bodyMedium)
        crash.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (crash.stack.isNotEmpty()) {
            TextButton(onClick = { stackExpanded = !stackExpanded }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (stackExpanded) "Свернуть стек" else "Показать короткий стек")
            }
        }
        if (stackExpanded) {
            Text(
                crash.stack.joinToString("\n") { frame ->
                    "${frame.className}.${frame.methodName}:${frame.lineNumber}"
                },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
        HintText("Хранится один последний сбой без сетевого лога.")
    }
    diagnostics.previousProcessExit?.let { exit ->
        Text("Предыдущее завершение процесса", style = MaterialTheme.typography.titleSmall)
        Text(
            "${exit.reason} · status ${exit.status}",
            style = MaterialTheme.typography.bodyMedium,
            color = if (exit.isCrash()) toneColor(Tone.Bad) else MaterialTheme.colorScheme.onSurface,
        )
        HintText(
            "${formatDiagnosticTimestamp(exit.occurredAtEpochMillis)} · " +
                "PSS ${exit.pssKilobytes} KiB · RSS ${exit.rssKilobytes} KiB",
        )
        exit.description?.let { HintText(it) }
    }
    if (appInfo.sdkInt < 30) {
        HintText("История аварийных завершений от Android доступна начиная с версии 11.")
    }
}

@Composable
private fun EnvironmentContent(diagnostics: DiagnosticState, appInfo: AppInfo) {
    FactRow("Приложение", "Zapret KVN ${appInfo.versionName} (${appInfo.versionCode})")
    FactRow("Ядро", "${appInfo.coreTag} · ${appInfo.coreCommit.take(12)}")
    FactRow("Hysteria", "${appInfo.hysteriaTag} · ${appInfo.hysteriaCommit.take(12)}")
    FactRow("Патч ядра", appInfo.corePatch.take(12))
    FactRow("Android", "${appInfo.androidRelease} · API ${appInfo.sdkInt}")
    val policy = vpnPolicyText(diagnostics.vpnPolicy)
    Text(
        policy.text,
        style = MaterialTheme.typography.bodySmall,
        color = if (policy.warning) toneColor(Tone.Bad) else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun formatDiagnosticTimestamp(epochMillis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(epochMillis))
