package io.github.zapretkvn.android.ui.update

import androidx.compose.runtime.Immutable
import io.github.zapretkvn.android.updates.UpdateState
import io.github.zapretkvn.core.uimodel.formatBytes
import io.github.zapretkvn.core.uimodel.plural

enum class BannerAction(val label: String) {
    Install("Установить"),
    Download("Скачать"),
}

/** A version older than this is told by its age (texts: the owner, 2026-12-30 23:04 MSK). */
const val OLD_AFTER_DAYS = 7

/** Узкая плашка на Главной: без окон и без блокировки экрана. */
@Immutable
data class UpdateBannerUi(
    val versionCode: Long,
    val text: String,
    val action: BannerAction?,
    /** null — полосы прогресса нет. */
    val progress: Float?,
    val dismissible: Boolean,
    /** The word on the button; null = the usual one of the action. */
    val actionLabel: String? = null,
    /** «Позже» instead of the cross: the reminder of an old version comes back in a week. */
    val later: Boolean = false,
)

/**
 * Что показать на плашке для состояния обновления. Скрытая для этой версии плашка не показывается,
 * кроме момента установки: пока система ставит обновление, пользователь должен это видеть.
 */
fun presentBanner(state: UpdateState, dismissedVersionCode: Long, ownAgeDays: Int = 0): UpdateBannerUi? {
    val banner = when (state) {
        is UpdateState.Ready -> {
            val metadata = state.candidate.metadata
            UpdateBannerUi(
                versionCode = metadata.versionCode,
                text = "Готова новая версия ${metadata.versionName}: VPN реже обрывается. Установка займёт полминуты",
                action = BannerAction.Install,
                progress = null,
                dismissible = true,
            )
        }
        is UpdateState.Downloading -> {
            val metadata = state.candidate.metadata
            UpdateBannerUi(
                versionCode = metadata.versionCode,
                text = "Загружается обновление ${metadata.versionName} · " +
                    "${formatBytes(state.downloadedBytes)} из ${formatBytes(state.totalBytes)}",
                action = null,
                progress = if (state.totalBytes > 0) {
                    (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                },
                dismissible = true,
            )
        }
        is UpdateState.Available -> {
            val metadata = state.candidate.metadata
            UpdateBannerUi(
                versionCode = metadata.versionCode,
                text = "Доступна версия ${metadata.versionName}",
                action = BannerAction.Download,
                progress = null,
                dismissible = true,
            )
        }
        is UpdateState.Installing -> UpdateBannerUi(
            versionCode = state.candidate.metadata.versionCode,
            text = "Устанавливается обновление ${state.candidate.metadata.versionName}…",
            action = null,
            progress = null,
            dismissible = false,
        )
        else -> return null
    }
    if (ownAgeDays > OLD_AFTER_DAYS && banner.action != null) {
        val days = "$ownAgeDays ${plural(ownAgeDays, "день", "дня", "дней")}"
        return banner.copy(text = "Ваша версия вышла $days назад. Новая лучше держит связь", actionLabel = "Обновить", later = true)
            .takeUnless { it.versionCode == dismissedVersionCode }
    }
    return banner.takeUnless { it.dismissible && it.versionCode == dismissedVersionCode }
}
