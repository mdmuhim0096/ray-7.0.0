package com.example.feature.effects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.util.TimeFormatter
import com.example.domain.model.VideoClipItem
import com.example.domain.model.VideoEffectPreset
import com.example.feature.editor.VisualEffectTile

@Composable
fun EffectsPanel(
    selectedClip: VideoClipItem?,
    onSetEffect: (VideoEffectPreset, Float, Long, Long?) -> Unit,
    onDeleteEffect: () -> Unit,
    onPreviewEffect: () -> Unit = {}
) {
    if (selectedClip == null) {
        Text(
            text = "Select a clip to apply visual effects.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(12.dp)
        )
        return
    }

    val fx = selectedClip.effect
    val clipDur = selectedClip.effectiveDurationMs.coerceAtLeast(400L)
    val maxEffectEnd = maxOf(clipDur, 30_000L)
    val startMs = fx.startOffsetMs.coerceIn(0L, (clipDur - 200L).coerceAtLeast(0L))
    val endMs = (startMs + fx.durationMs).coerceIn(startMs + 300L, maxEffectEnd)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(VideoEffectPreset.entries) { preset ->
                    VisualEffectTile(
                        preset = preset,
                        isSelected = fx.preset == preset,
                        onClick = {
                            if (preset == VideoEffectPreset.NONE) {
                                onDeleteEffect()
                            } else {
                                onSetEffect(preset, fx.intensity, fx.durationMs, fx.startOffsetMs)
                                onPreviewEffect()
                            }
                        }
                    )
                }
            }
            if (fx.preset != VideoEffectPreset.NONE) {
                IconButton(
                    onClick = onPreviewEffect,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("preview_effect_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "Preview effect",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                IconButton(
                    onClick = onDeleteEffect,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("delete_effect_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "Delete effect",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        if (fx.preset != VideoEffectPreset.NONE) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Power", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = fx.intensity,
                    onValueChange = { onSetEffect(fx.preset, it, fx.durationMs, fx.startOffsetMs) },
                    valueRange = 0.1f..1f,
                    modifier = Modifier.weight(0.9f)
                )
                Text(
                    text = "In ${TimeFormatter.formatDuration(startMs)}",
                    style = MaterialTheme.typography.labelSmall
                )
                Slider(
                    value = startMs.toFloat(),
                    onValueChange = { s ->
                        val nextStart = s.toLong().coerceIn(0L, (clipDur - 300L).coerceAtLeast(0L))
                        val nextDur = (endMs - nextStart).coerceAtLeast(300L)
                        onSetEffect(fx.preset, fx.intensity, nextDur, nextStart)
                    },
                    valueRange = 0f..(clipDur - 300L).coerceAtLeast(100L).toFloat(),
                    modifier = Modifier.weight(0.95f)
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Out ${TimeFormatter.formatDuration(endMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                IconButton(
                    onClick = {
                        onSetEffect(
                            fx.preset,
                            fx.intensity,
                            (fx.durationMs - 500L).coerceAtLeast(300L),
                            startMs
                        )
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("effect_duration_decrease_button")
                ) {
                    Icon(Icons.Filled.Remove, contentDescription = "Decrease effect duration")
                }
                Slider(
                    value = endMs.toFloat(),
                    onValueChange = { e ->
                        val nextEnd = e.toLong().coerceIn(startMs + 300L, maxEffectEnd)
                        onSetEffect(fx.preset, fx.intensity, nextEnd - startMs, startMs)
                    },
                    valueRange = (startMs + 300L).toFloat()..maxEffectEnd.toFloat(),
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        onSetEffect(
                            fx.preset,
                            fx.intensity,
                            (fx.durationMs + 500L).coerceAtMost(maxEffectEnd),
                            startMs
                        )
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("effect_duration_increase_button")
                ) {
                    Icon(Icons.Filled.Add, contentDescription = "Increase effect duration")
                }
                FilledTonalButton(
                    onClick = onPreviewEffect,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("effect_inline_preview_button")
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(3.dp))
                    Text("Play", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
