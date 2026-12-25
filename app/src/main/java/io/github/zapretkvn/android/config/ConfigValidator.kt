package io.github.zapretkvn.android.config

import io.github.zapretkvn.android.diagnostics.SecretRedactor
import io.github.zapretkvn.android.profiles.NaiveKeyException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

sealed interface ConfigValidationResult {
    data object Valid : ConfigValidationResult

    /** [refusedOutbound] is the place in `outbounds` the core stopped at, when it named one: that server alone is to blame. */
    data class Invalid(val message: String, val refusedOutbound: Int? = null) : ConfigValidationResult
}

fun interface ConfigValidator {
    fun validate(config: String): ConfigValidationResult
}

/** What the core says when it stops at one outbound: «initialize outbound[7]: infra/conf: … invalid "password": …». */
internal object CoreRefusal {
    private val OUTBOUND = Regex("""initialize outbound\[(\d+)]""")

    fun outboundIndex(message: String?): Int? = OUTBOUND.find(message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
}

class LibboxConfigValidator : ConfigValidator {
    override fun validate(config: String): ConfigValidationResult {
        val checked = try {
            val root = JsonConfig.parse(config) as? JsonObject
            root?.let(NaiveRuntimeOutbound::checkedCopy)?.toString() ?: config
        } catch (error: NaiveKeyException) {
            return ConfigValidationResult.Invalid(error.message.orEmpty())
        } catch (_: SerializationException) {
            return ConfigValidationResult.Invalid("JSON содержит синтаксическую ошибку.")
        } catch (_: IllegalArgumentException) {
            return ConfigValidationResult.Invalid("JSON содержит синтаксическую ошибку.")
        }

        return try {
            CoreConfigCheck.check(checked)
            ConfigValidationResult.Valid
        } catch (error: Exception) {
            ConfigValidationResult.Invalid(formatCoreError(error.message), CoreRefusal.outboundIndex(error.message))
        } catch (_: LinkageError) {
            ConfigValidationResult.Invalid(
                "Ядро недоступно для архитектуры этого устройства. Установите подходящую сборку.",
            )
        }
    }

    private fun formatCoreError(message: String?): String {
        val safe = message
            .orEmpty()
            .let(SecretRedactor::redactInline)
            .replace(NEW_LINES, " ")
            .trim()
            .take(MAX_ERROR_LENGTH)
        return if (safe.isBlank()) {
            "sing-box отклонил конфигурацию."
        } else {
            "sing-box: $safe"
        }
    }

    private companion object {
        const val MAX_ERROR_LENGTH = 320
        val NEW_LINES = Regex("[\\r\\n\\t]+")
    }
}
