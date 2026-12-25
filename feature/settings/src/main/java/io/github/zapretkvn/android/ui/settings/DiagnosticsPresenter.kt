package io.github.zapretkvn.android.ui.settings

import androidx.compose.runtime.Immutable
import io.github.zapretkvn.android.diagnostics.DiagnosticAttemptOutcome
import io.github.zapretkvn.android.diagnostics.DiagnosticConnectionAttempt
import io.github.zapretkvn.android.diagnostics.DiagnosticLogLine
import io.github.zapretkvn.android.diagnostics.DiagnosticNetworkState
import io.github.zapretkvn.android.diagnostics.DiagnosticStageStatus
import io.github.zapretkvn.android.diagnostics.DiagnosticStageTiming
import io.github.zapretkvn.android.diagnostics.DiagnosticState
import io.github.zapretkvn.android.diagnostics.DiagnosticStopAttempt
import io.github.zapretkvn.android.diagnostics.DiagnosticStopOutcome
import io.github.zapretkvn.android.diagnostics.DiagnosticVpnPolicy
import io.github.zapretkvn.android.diagnostics.AppProcessExitRecord
import io.github.zapretkvn.android.diagnostics.RecordedRuntimeFailure
import io.github.zapretkvn.android.vpn.VpnConnectionState
import java.util.Locale

/** Ключи секций аккордеона. Нужны и для сохранения состояния, и для тестов. */
object DiagnosticsSections {
    const val Problems = "problems"
    const val Error = "error"
    const val Connect = "connect"
    const val Stop = "stop"
    const val Crash = "crash"
    const val Environment = "environment"
    const val Network = "network"
    const val CoreErrors = "core-errors"
    const val Overlay = "overlay"
}

/** One error or warning as the page shows it: what it is, how bad, how many times, when last. */
@Immutable
data class ProblemLine(
    val key: String,
    val severity: String,
    val bad: Boolean,
    val title: String,
    val text: String,
    val count: Int,
    val last: String,
)

/** Сводка наверху экрана: «Всё в порядке» или «Есть проблемы: …». */
@Immutable
data class DiagnosticsSummary(
    val ok: Boolean,
    val headline: String,
    val problems: List<String>,
)

fun summarizeDiagnostics(
    vpnState: VpnConnectionState,
    diagnostics: DiagnosticState,
): DiagnosticsSummary {
    val problems = buildList {
        if (vpnState is VpnConnectionState.Error ||
            (vpnState is VpnConnectionState.Stopped && diagnostics.lastFailure != null)
        ) {
            add("ошибка подключения")
        }
        if (diagnostics.previousCrash != null) add("приложение недавно закрылось с ошибкой")
        if (diagnostics.previousProcessExit?.isCrash() == true) add("Android остановил процесс из-за сбоя")
        val policy = diagnostics.vpnPolicy
        if (policy != null && policy.statusAvailable && (policy.alwaysOn || policy.lockdown)) {
            add("включён режим Always-on или блокировка VPN в Android")
        }
    }
    return if (problems.isEmpty()) {
        DiagnosticsSummary(true, "Всё в порядке", emptyList())
    } else {
        DiagnosticsSummary(false, "Есть проблемы: ${problems.joinToString(", ")}", problems)
    }
}

/**
 * Завершение процесса считается сбоем, только если Android назвал одну из этих причин. Обновление приложения,
 * остановка пользователем, нехватка памяти и прочие «тихие» выходы сбоем не являются: раньше раздел «Предыдущий
 * сбой» показывал «Есть сохранённый сбой» при любой записи, и после обновления приложения (killDueToPackageUpdate)
 * экран жаловался на сбой, которого не было (архив 0.5.43, 2026-11-13).
 */
fun AppProcessExitRecord.isCrash(): Boolean = reason in CRASH_EXIT_REASONS

private val CRASH_EXIT_REASONS = setOf("native_crash", "java_crash", "anr", "initialization_failure")

/** Человеческое название причины «тихого» завершения процесса. */
fun AppProcessExitRecord.reasonText(): String = when {
    description?.contains("PackageUpdate", ignoreCase = true) == true -> "обновление приложения"
    reason == "user_requested" || reason == "user_stopped" -> "остановлено пользователем"
    reason == "exit_self" -> "приложение завершилось само"
    reason == "low_memory" -> "нехватка памяти в системе"
    reason == "signaled" -> "процесс завершён сигналом"
    reason == "permission_change" -> "смена разрешений"
    reason == "excessive_resource_usage" -> "чрезмерное потребление ресурсов"
    reason == "dependency_died" -> "завершилась связанная служба"
    else -> "причина не названа"
}

/**
 * Строка раздела «Предыдущий сбой». Решает одна функция, и верхняя сводка ([summarizeDiagnostics]) и этот раздел
 * согласованы: сбой это своя запись приложения или аварийное завершение процесса, а не любая запись об выходе.
 */
fun crashSectionSummary(diagnostics: DiagnosticState): String {
    if (diagnostics.previousCrash != null) return "Есть сохранённый сбой приложения"
    val exit = diagnostics.previousProcessExit ?: return "Сбоев не было"
    return if (exit.isCrash()) "Android остановил процесс из-за сбоя" else "Сбоев не было · последний выход: ${exit.reasonText()}"
}

/** Ключи секций, раскрытых по умолчанию: только «Последняя ошибка», если она есть. */
fun defaultExpandedSections(hasLastError: Boolean): Set<String> =
    if (hasLastError) setOf(DiagnosticsSections.Error) else emptySet()

/** Раскрыта ли секция: умолчание, перевёрнутое тем, что пользователь уже нажимал. */
fun isSectionExpanded(key: String, defaults: Set<String>, toggled: List<String>): Boolean =
    (key in defaults) != (key in toggled)

fun toggleSection(key: String, toggled: List<String>): List<String> =
    if (key in toggled) toggled - key else toggled + key

fun VpnConnectionState.diagnosticLabel(): String = when (this) {
    VpnConnectionState.Stopped -> "VPN выключен"
    is VpnConnectionState.Starting -> "Подключение: $message"
    is VpnConnectionState.Connected -> "Подключено: $profileName"
    is VpnConnectionState.Paused -> "Пауза: $message"
    is VpnConnectionState.Stopping -> "Отключение"
    is VpnConnectionState.Reconnecting -> "Переподключение: $message"
    is VpnConnectionState.Error -> "Ошибка VPN"
}

fun formatDiagnosticDuration(value: Long?): String = when {
    value == null -> "не измерено"
    value < 1_000 -> "$value мс"
    else -> "%.2f с".format(Locale.US, value / 1_000.0)
}

fun connectionOutcomeTitle(outcome: DiagnosticAttemptOutcome, totalMillis: Long?): String =
    when (outcome) {
        DiagnosticAttemptOutcome.Running -> "Подключение выполняется"
        DiagnosticAttemptOutcome.Connected -> "Подключено за ${formatDiagnosticDuration(totalMillis)}"
        DiagnosticAttemptOutcome.Failed -> "Ошибка через ${formatDiagnosticDuration(totalMillis)}"
        DiagnosticAttemptOutcome.Cancelled -> "Попытка отменена через ${formatDiagnosticDuration(totalMillis)}"
    }

fun stopTitle(attempt: DiagnosticStopAttempt): String =
    if (attempt.outcome == DiagnosticStopOutcome.Running) {
        "Остановка выполняется"
    } else {
        "Остановлено за ${formatDiagnosticDuration(attempt.totalDurationMillis)}"
    }

/** Короткая строка для шапки секции, пока она свёрнута. */
fun connectSectionSummary(attempt: DiagnosticConnectionAttempt?): String =
    attempt?.let { connectionOutcomeTitle(it.outcome, it.totalDurationMillis) }
        ?: "Замеры появятся после следующего подключения"

fun stopSectionSummary(attempt: DiagnosticStopAttempt?): String =
    attempt?.let(::stopTitle) ?: "Замеры появятся после следующей остановки"

/** Одна строка таймлайна этапов — общая для подключения и остановки. */
@Immutable
data class StageLineUi(val text: String, val failed: Boolean)

fun DiagnosticStageStatus.symbol(): String = when (this) {
    DiagnosticStageStatus.Running -> "…"
    DiagnosticStageStatus.Success -> "✓"
    DiagnosticStageStatus.Recovered -> "↻"
    DiagnosticStageStatus.Failed -> "×"
    DiagnosticStageStatus.Cancelled -> "—"
}

fun stageLines(stages: List<DiagnosticStageTiming>): List<StageLineUi> = stages.map { stage ->
    StageLineUi(
        text = "${stage.status.symbol()} ${stage.label} — " +
            (stage.durationMillis?.let(::formatDiagnosticDuration) ?: "выполняется") +
            (stage.detail?.let { " · $it" } ?: ""),
        failed = stage.status == DiagnosticStageStatus.Failed,
    )
}

fun runningStageText(stages: List<DiagnosticStageTiming>): String? =
    stages.lastOrNull { it.status == DiagnosticStageStatus.Running }?.let { "Сейчас: ${it.label}" }

fun slowestStageText(stage: DiagnosticStageTiming?): String? = stage?.let {
    "Самый долгий этап: ${it.label} — ${formatDiagnosticDuration(it.durationMillis)}"
}

fun previousAttemptLine(previous: DiagnosticConnectionAttempt): String =
    "${previous.trigger}: " +
        connectionOutcomeTitle(previous.outcome, previous.totalDurationMillis) +
        (previous.failure?.let { " · ${it.supportCode}" } ?: "") +
        (previous.slowestCompletedStage?.let { " · ${it.label}" } ?: "")

fun logLineText(line: DiagnosticLogLine): String =
    "${line.levelName}/${line.category.code}: ${line.message}" +
        if (line.repeatCount > 1) " ×${line.repeatCount}" else ""

fun runtimeErrorText(record: RecordedRuntimeFailure): String {
    val error = record.failure
    return "[${error.component}][${error.stage}] ${error.message}\n${error.code}; событий: ${record.occurrences}"
}

@Immutable
data class PolicyText(val text: String, val warning: Boolean)

fun vpnPolicyText(policy: DiagnosticVpnPolicy?): PolicyText = when {
    policy == null -> PolicyText("Always-on и блокировка VPN: статус появится при запуске VPN.", false)
    !policy.statusAvailable ->
        PolicyText("Always-on и блокировка VPN: Android 9 и старше не сообщает статус.", false)
    policy.alwaysOn || policy.lockdown -> PolicyText(
        "Always-on: ${policy.alwaysOn.yesNo()} · блокировка: ${policy.lockdown.yesNo()}. " +
            "Эти режимы пока не поддерживаются — отключите их в настройках Android.",
        true,
    )
    else -> PolicyText("Always-on: нет · блокировка: нет", false)
}

fun networkLines(network: DiagnosticNetworkState?): List<String> =
    if (network == null) {
        listOf("Состояние появится при подключении или экспорте отчёта.")
    } else {
        listOf(
            "${network.transport} · ${network.interfaceName ?: "интерфейс не определён"}",
            "Validated: ${network.validated.yesNo()} · Metered: ${network.metered.yesNo()}",
            "Private DNS: ${network.privateDnsMode} · active: ${network.privateDnsActive.yesNo()}",
        )
    }

fun logsSectionHint(streamActive: Boolean): String = if (streamActive) {
    "Поток логов ядра работает, пока открыт этот экран."
} else {
    "Поток логов ядра сейчас не работает; в памяти только последние строки текущего запуска."
}

fun logsToggleLabel(expanded: Boolean, count: Int): String =
    if (expanded) "Скрыть ($count)" else "Показать ($count)"

fun Boolean.yesNo(): String = if (this) "да" else "нет"
