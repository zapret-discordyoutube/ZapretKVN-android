package io.github.zapretkvn.android.diagnostics

import android.os.Process
import android.util.AtomicFile
import io.github.zapretkvn.android.config.JsonConfig
import java.io.File
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Stores only the newest uncaught app crash. It never writes runtime/core traffic logs. */
class AppCrashStore(
    root: File,
    private val isMain: (Thread) -> Boolean = { it === android.os.Looper.getMainLooper().thread },
) {
    /** Told about a background failure the app lived through, on the thread that failed. Until the reporter is there the newest one waits. */
    @Volatile
    var onSurvived: ((AppCrashRecord) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) waiting.getAndSet(null)?.let { runCatching { value(it) } }
        }

    /** Asked about a failure of the main thread; true = the app goes on ([MainThreadGuard]). */
    @Volatile
    var onMain: ((Throwable) -> Boolean)? = null
    private val waiting = java.util.concurrent.atomic.AtomicReference<AppCrashRecord?>()

    private val directory = File(root, DIRECTORY_NAME)
    private val file = AtomicFile(File(directory, FILE_NAME))
    private val installed = AtomicBoolean(false)

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (!isMain(thread)) {
                // One failed helper is no reason to end the app and the VPN with it (owner 2026-12-30: «чтобы такое вообще не могло случаться»). The thread
                // is over, everything else goes on. In 0.7.41-0.7.44 an interrupt nobody caught, in a thread that was not needed any more, ended the app
                // on more than half of the devices. A failure of the main thread is for [MainThreadGuard]; what it gives up still ends the process.
                runCatching { survived(thread.name, throwable) }
                return@setDefaultUncaughtExceptionHandler
            }
            if (runCatching { onMain?.invoke(throwable) }.getOrNull() == true) return@setDefaultUncaughtExceptionHandler
            runCatching { record(thread.name, throwable) }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
            }
        }
    }

    internal fun survived(threadName: String, throwable: Throwable) {
        val record = describe(threadName, throwable)
        RuntimeLog.app(2, "поток «$threadName» завершился ошибкой ${record.rootType ?: record.exceptionType}, приложение работает дальше")
        onSurvived?.invoke(record) ?: waiting.set(record)
    }

    fun read(): AppCrashRecord? = runCatching {
        file.openRead().bufferedReader(Charsets.UTF_8).use { reader ->
            decode(JsonConfig.parse(reader.readText()) as JsonObject)
        }
    }.getOrNull()

    fun clear() {
        file.delete()
        directory.delete()
    }

    internal fun record(threadName: String, throwable: Throwable) {
        if (!directory.exists() && !directory.mkdirs()) return
        val text = JsonConfig.format(encode(describe(threadName, throwable)))
        val output = file.startWrite()
        try {
            OutputStreamWriter(output, Charsets.UTF_8).apply {
                write(text)
                flush()
            }
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }

    internal fun describe(threadName: String, throwable: Throwable): AppCrashRecord {
        val root = generateSequence(throwable.cause) { it.cause }.take(MAX_CAUSE_DEPTH).lastOrNull()
        return AppCrashRecord(
            occurredAtEpochMillis = System.currentTimeMillis(),
            threadName = sanitizeText(threadName, 80),
            exceptionType = safeToken(throwable.javaClass.simpleName, "Throwable"),
            message = throwable.message
                ?.let { sanitizeText(it, MAX_MESSAGE_CHARS) }
                ?.takeIf(String::isNotEmpty),
            causes = generateSequence(throwable.cause) { it.cause }
                .take(MAX_CAUSES)
                .map { safeToken(it.javaClass.simpleName, "Throwable") }
                .toList(),
            stack = frames(throwable),
            rootType = root?.let { safeToken(it.javaClass.simpleName, "Throwable") },
            rootStack = root?.let(::frames).orEmpty(),
        )
    }

    private fun frames(throwable: Throwable): List<AppCrashFrame> = throwable.stackTrace
        .asSequence()
        .take(MAX_STACK_FRAMES)
        .map { frame ->
            AppCrashFrame(
                className = safeToken(frame.className.substringAfterLast('.'), "UnknownClass"),
                methodName = safeToken(frame.methodName, "unknownMethod"),
                lineNumber = frame.lineNumber.coerceAtLeast(-1),
                platform = PLATFORM_PACKAGES.any(frame.className::startsWith),
            )
        }
        .toList()

    internal fun encode(record: AppCrashRecord): JsonObject = buildJsonObject {
        put("occurred_at_epoch_ms", record.occurredAtEpochMillis)
        put("thread", record.threadName)
        put("exception", record.exceptionType)
        record.message?.let { put("message", it) }
        put(
            "causes",
            buildJsonArray { record.causes.forEach { add(JsonPrimitive(it)) } },
        )
        put("stack", encode(record.stack))
        record.rootType?.let {
            put("root", it)
            put("root_stack", encode(record.rootStack))
        }
    }

    private fun encode(frames: List<AppCrashFrame>): JsonArray = buildJsonArray {
        frames.forEach { frame ->
            add(
                buildJsonObject {
                    put("class", frame.className)
                    put("method", frame.methodName)
                    put("line", frame.lineNumber)
                    if (frame.platform) put("platform", true)
                },
            )
        }
    }

    private fun decodeFrames(value: JsonElement?): List<AppCrashFrame> = (value as? JsonArray).orEmpty().mapNotNull { element ->
        val frame = element as? JsonObject ?: return@mapNotNull null
        AppCrashFrame(
            className = frame.text("class") ?: return@mapNotNull null,
            methodName = frame.text("method") ?: return@mapNotNull null,
            lineNumber = frame["line"]?.jsonPrimitive?.intOrNull ?: -1,
            platform = frame["platform"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }.take(MAX_STACK_FRAMES)

    internal fun decode(root: JsonObject): AppCrashRecord {
        return AppCrashRecord(
            occurredAtEpochMillis = root["occurred_at_epoch_ms"]
                ?.jsonPrimitive
                ?.longOrNull
                ?: error("Crash timestamp is missing."),
            threadName = root.text("thread") ?: "unknown",
            exceptionType = root.text("exception") ?: "Throwable",
            message = root.text("message"),
            causes = (root["causes"] as? JsonArray)
                .orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .take(MAX_CAUSES),
            stack = decodeFrames(root["stack"]),
            rootType = root.text("root"),
            rootStack = decodeFrames(root["root_stack"]),
        )
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun sanitizeText(value: String, maxLength: Int): String =
        DiagnosticReportRedactor.redact(value)
            .replace(ANSI_ESCAPE, "")
            .replace(NEW_LINES, " ")
            .trim()
            .take(maxLength)

    private fun safeToken(value: String, fallback: String): String =
        value.takeIf(SAFE_TOKEN::matches)?.take(MAX_TOKEN_CHARS) ?: fallback

    companion object {
        const val DIRECTORY_NAME = "diagnostic-state"
        const val FILE_NAME = "last-crash.json"
        private const val MAX_MESSAGE_CHARS = 360
        private const val MAX_TOKEN_CHARS = 120
        private const val MAX_CAUSES = 4
        private const val MAX_CAUSE_DEPTH = 8
        private const val MAX_STACK_FRAMES = 48
        private val PLATFORM_PACKAGES =
            listOf("android.", "com.android.", "java.", "javax.", "jdk.", "sun.", "libcore.", "dalvik.", "kotlin.", "kotlinx.")
        private val SAFE_TOKEN = Regex("[A-Za-z0-9_$<>-]+")
        private val ANSI_ESCAPE = Regex("\u001B(?:\\[[0-?]*[ -/]*[@-~]|[@-_])")
        private val NEW_LINES = Regex("[\\r\\n]+")
    }
}
