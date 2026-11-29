package io.github.zapretkvn.core.designsystem

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * «Проверить соединение»: запускает проверку пути до сохранённых серверов и открывает системное окно отправки с одним
 * полным журналом. Проверка идёт теми же клиентами, что и подключение (владелец, 2026-11-29), своих отпечатков у неё нет.
 *
 * Имена серверов в журнале скрыты (`ep-…`), пока владелец не отметит «Показать имена серверов» для этого запуска.
 * По умолчанию проверяется ОДИН выбранный сервер (правило проверок: по кнопке — по одному серверу); все сохранённые — по явной
 * отметке, по очереди, с паузой 10–20 с. Пока идёт проверка, та же кнопка её останавливает.
 */
@Composable
fun PathTestButton(
    onRunPathTest: suspend (includeHostNames: Boolean, allServers: Boolean, onProgress: (done: Int, total: Int) -> Unit) -> Intent,
    modifier: Modifier = Modifier,
    label: String = "Проверить соединение",
    testTag: String = "path-test",
    /** Журнал создан и окно отправки открыто. */
    onShared: () -> Unit = {},
    /** Как отдать журнал. По умолчанию открывается системное окно отправки; тест подставляет свой приёмник. */
    share: ((Intent) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var includeNames by rememberSaveable { mutableStateOf(false) }
    var allServers by rememberSaveable { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var done by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(modifier = modifier) {
        OutlinedButton(
            onClick = {
                if (running) {
                    // Проход по серверам с паузами бывает долгим: та же кнопка его останавливает.
                    job?.cancel()
                    return@OutlinedButton
                }
                job = scope.launch {
                    running = true
                    error = null
                    done = 0
                    total = 0
                    try {
                        val shareIntent = onRunPathTest(includeNames, allServers) { finished, all ->
                            done = finished
                            total = all
                        }
                        val launch = share ?: { intent -> context.startActivity(Intent.createChooser(intent, "Передать журнал проверки")) }
                        launch(shareIntent)
                        onShared()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: ActivityNotFoundException) {
                        error = "Не найдено приложение для передачи файла."
                    } catch (_: Throwable) {
                        error = "Не удалось выполнить проверку."
                    } finally {
                        running = false
                        job = null
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
        ) {
            if (running) CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp), strokeWidth = 2.dp)
            Text(
                if (running) {
                    if (total > 0) "Остановить · $done из $total" else "Остановить проверку"
                } else {
                    label
                },
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = includeNames,
                onCheckedChange = { includeNames = it },
                enabled = !running,
                modifier = Modifier.testTag("$testTag-names"),
            )
            Text("Показать имена серверов в журнале", style = MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = allServers,
                onCheckedChange = { allServers = it },
                enabled = !running,
                modifier = Modifier.testTag("$testTag-all"),
            )
            Text("Все сохранённые серверы (по очереди, с паузами 10–20 с)", style = MaterialTheme.typography.bodySmall)
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
