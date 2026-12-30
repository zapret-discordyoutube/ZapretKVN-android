package io.github.zapretkvn.android.ui.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zapretkvn.core.designsystem.Spacing
import io.github.zapretkvn.core.designsystem.TextWithSide
import io.github.zapretkvn.core.designsystem.Tone
import io.github.zapretkvn.core.designsystem.ZapretCard
import io.github.zapretkvn.core.designsystem.ZapretIcons
import io.github.zapretkvn.core.designsystem.onToneContainer
import io.github.zapretkvn.core.designsystem.toneContainer

@Composable
fun UpdateBanner(
    ui: UpdateBannerUi,
    onAction: (BannerAction) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ZapretCard(
        modifier = modifier.testTag("update-banner"),
        containerColor = toneContainer(Tone.Accent),
        contentPadding = PaddingValues(start = Spacing.l, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
        verticalSpacing = Spacing.xs,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Icon(
                ZapretIcons.Download,
                contentDescription = null,
                tint = onToneContainer(Tone.Accent),
                modifier = Modifier.size(20.dp),
            )
            TextWithSide(
                modifier = Modifier.weight(1f),
                gap = Spacing.xs,
                lineGap = 0.dp,
                side = {
                    ui.action?.let { action ->
                        TextButton(
                            onClick = { onAction(action) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("update-banner-action"),
                            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = onToneContainer(Tone.Accent)),
                        ) { Text(ui.actionLabel ?: action.label) }
                    }
                    if (ui.later) {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("update-banner-later"),
                            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = onToneContainer(Tone.Accent)),
                        ) { Text("Позже") }
                    }
                },
            ) {
                Text(
                    ui.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = onToneContainer(Tone.Accent),
                    modifier = Modifier
                        .padding(vertical = Spacing.s)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (ui.dismissible && !ui.later) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(
                        ZapretIcons.Close,
                        contentDescription = "Скрыть для этой версии",
                        tint = onToneContainer(Tone.Accent),
                    )
                }
            }
        }
        ui.progress?.let { progress ->
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().padding(end = Spacing.l, bottom = Spacing.s),
            )
        }
    }
}
