package com.moi.lumine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moi.lumine.ui.components.LumineFilterChip
import kotlin.math.roundToLong

/** Advance an integer without ever producing the invalid zero segment count. */
internal fun steppedInteger(
    value: Int,
    delta: Int,
    min: Int,
    max: Int,
    skipZero: Boolean = false
): Int {
    var next = (value.toLong() + delta).coerceIn(min.toLong(), max.toLong()).toInt()
    if (skipZero && next == 0) next = if (delta > 0) 1 else -1
    return next.coerceIn(min, max)
}

/** The millisecond representation used by the duration stepper. */
internal fun durationMillis(value: String?): Long? =
    value?.let { goDurationNanos(it)?.div(1_000_000.0)?.roundToLong() }

/** Format a stepper value with Go duration units; days are deliberately absent. */
internal fun formatDurationMillis(millis: Long): String = when {
    millis == 0L -> "0"
    millis % 60_000L == 0L -> "${millis / 60_000L}m"
    millis % 1_000L == 0L -> "${millis / 1_000L}s"
    else -> "${millis}ms"
}

/**
 * A nullable integer with a default chip, presets and +/- stepping. Byte and
 * port fields can opt into a slider; the slider has one step per integer.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NumericField(
    label: String,
    value: Int?,
    min: Int,
    max: Int,
    step: Int = 1,
    defaultValue: Int,
    presets: List<Int> = emptyList(),
    enabled: Boolean = true,
    useSlider: Boolean = false,
    skipZero: Boolean = false,
    defaultLabel: String = "跟随默认",
    onValue: (Int?) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val current = value ?: defaultValue
    val canDecrease = steppedInteger(current, -step, min, max, skipZero) != current
    val canIncrease = steppedInteger(current, step, min, max, skipZero) != current
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = 0.38f),
                modifier = Modifier.weight(1f)
            )
            Text(
                text = value?.toString() ?: "默认",
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.38f)
            )
            IconButton(
                onClick = { onValue(steppedInteger(current, -step, min, max, skipZero)) },
                enabled = enabled && canDecrease
            ) {
                Icon(Icons.Default.Remove, contentDescription = "减少$label")
            }
            IconButton(
                onClick = {
                    onValue(steppedInteger(current, step, min, max, skipZero))
                },
                enabled = enabled && canIncrease
            ) {
                Icon(Icons.Default.Add, contentDescription = "增加$label")
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            LumineFilterChip(
                selected = value == null,
                enabled = enabled,
                onClick = { onValue(null) },
                label = defaultLabel
            )
            presets.forEach { preset ->
                LumineFilterChip(
                    selected = value == preset,
                    enabled = enabled,
                    onClick = { onValue(preset) },
                    label = preset.toString(),
                    mono = true
                )
            }
        }
        if (useSlider) {
            Slider(
                value = current.toFloat().coerceIn(min.toFloat(), max.toFloat()),
                onValueChange = { if (enabled) onValue(it.toInt()) },
                valueRange = min.toFloat()..max.toFloat(),
                steps = (max - min - 1).coerceAtLeast(0),
                enabled = enabled,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * Duration presets plus a millisecond stepper. The parser remains the Go
 * parser (`goDurationNanos`), so values such as `1m30s` are accepted and `d`
 * is rejected rather than being silently interpreted as days.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DurationField(
    label: String,
    value: String?,
    presets: List<String>,
    defaultMillis: Long,
    positive: Boolean = false,
    enabled: Boolean = true,
    onValue: (String?) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val current = durationMillis(value)
    val minimum = if (positive) 1L else 0L
    val effective = current ?: defaultMillis
    val step = when {
        current == null -> defaultMillis.coerceAtLeast(1L)
        current < 1_000L -> 100L
        current < 10_000L -> 100L
        else -> 1_000L
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = 0.38f),
                modifier = Modifier.weight(1f)
            )
            Text(
                text = value ?: "默认",
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.38f)
            )
            IconButton(
                onClick = {
                    val next = effective - step
                    onValue(formatDurationMillis(next.coerceAtLeast(minimum)))
                },
                enabled = enabled && effective > minimum
            ) {
                Icon(Icons.Default.Remove, contentDescription = "减少$label")
            }
            IconButton(
                onClick = {
                    val next = effective + step
                    onValue(formatDurationMillis(next.coerceAtLeast(minimum)))
                },
                enabled = enabled
            ) {
                Icon(Icons.Default.Add, contentDescription = "增加$label")
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            LumineFilterChip(
                selected = value == null,
                enabled = enabled,
                onClick = { onValue(null) },
                label = "跟随默认"
            )
            presets.forEach { preset ->
                LumineFilterChip(
                    selected = value == preset,
                    enabled = enabled,
                    onClick = { onValue(preset) },
                    label = preset,
                    mono = true
                )
            }
        }
    }
}
