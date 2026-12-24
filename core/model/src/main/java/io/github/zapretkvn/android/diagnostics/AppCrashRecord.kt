package io.github.zapretkvn.android.diagnostics

/** [platform]: a frame of Android, Java or Kotlin itself. The app's and the libraries' frames say what was being done. */
data class AppCrashFrame(
    val className: String,
    val methodName: String,
    val lineNumber: Int,
    val platform: Boolean = false,
)

/**
 * [rootType] and [rootStack]: the innermost cause when the exception wraps another one. Android throws «Failure delivering
 * result» around whatever a result callback threw, and its own stack has no frame of the app (0.7.6-0.7.8, 2026-12-24).
 */
data class AppCrashRecord(
    val occurredAtEpochMillis: Long,
    val threadName: String,
    val exceptionType: String,
    val message: String?,
    val causes: List<String>,
    val stack: List<AppCrashFrame>,
    val rootType: String? = null,
    val rootStack: List<AppCrashFrame> = emptyList(),
)
