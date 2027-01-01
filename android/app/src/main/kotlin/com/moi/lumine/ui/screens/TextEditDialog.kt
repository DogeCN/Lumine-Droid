package com.moi.lumine.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType

/**
 * How a duration field must read. The engine refuses to load a config whose
 * durations Go cannot parse, or whose timeouts are zero, so the editor never
 * lets such a value through.
 */
internal enum class DurationRule(private val allowZero: Boolean) {
    /** Timeouts: zero would break the engine. */
    Positive(false),

    /** Intervals and cache lifetimes: zero is a valid value. */
    NonNegative(true);

    /** Empty always passes: it clears the field, which follows the default. */
    fun accepts(text: String): Boolean {
        val typed = text.trim()
        if (typed.isEmpty()) return true
        val nanos = goDurationNanos(typed) ?: return false
        return allowZero || nanos > 0.0
    }
}

private val GO_DURATION_PART = Regex("""(\d+(?:\.\d*)?|\.\d+)(ns|us|\u00b5s|\u03bcs|ms|s|m|h)""")

// Go's time.ParseDuration overflows past 2^63 nanoseconds.
private const val GO_DURATION_MAX_NANOS = 9.2e18

/**
 * The length of [text] in nanoseconds when Go's `time.ParseDuration` accepts
 * it (`500ms`, `10s`, `1m30s`, `1.5h`, or a bare `0`), otherwise null. Signs
 * are refused: no field takes a negative duration.
 */
internal fun goDurationNanos(text: String): Double? {
    if (text == "0") return 0.0
    var total = 0.0
    var pos = 0
    while (pos < text.length) {
        val part = GO_DURATION_PART.matchAt(text, pos) ?: return null
        val amount = part.groupValues[1].toDoubleOrNull() ?: return null
        val unit = when (part.groupValues[2]) {
            "ns" -> 1.0
            "us", "\u00b5s", "\u03bcs" -> 1e3
            "ms" -> 1e6
            "s" -> 1e9
            "m" -> 60e9
            else -> 3600e9
        }
        total += amount * unit
        if (total > GO_DURATION_MAX_NANOS) return null
        pos = part.range.last + 1
    }
    return if (pos == 0) null else total
}

internal class TextEditRequest(
    val title: String,
    val initial: String,
    val hint: String,
    val numeric: Boolean = false,
    val allowZero: Boolean = false,
    /** Largest accepted number, for fields the engine stores in a byte or a port. */
    val max: Int? = null,
    val duration: DurationRule? = null,
    val onConfirm: (String) -> Unit
) {
    /** Empty always passes: it clears the field, which follows the default. */
    fun accepts(text: String): Boolean {
        val typed = text.trim()
        if (typed.isEmpty()) return true
        if (duration != null) return duration.accepts(typed)
        if (numeric) {
            val number = typed.toIntOrNull() ?: return false
            return (allowZero || number > 0) && (max == null || number <= max)
        }
        return true
    }
}

@Composable
internal fun TextEditDialog(
    request: TextEditRequest,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var value by remember(request) { mutableStateOf(request.initial) }
    val valid = request.accepts(value)
    AlertDialog(
        shape = MaterialTheme.shapes.extraLarge,
        onDismissRequest = onDismiss,
        title = { Text(request.title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { raw ->
                    value = if (request.numeric) raw.filter(Char::isDigit) else raw
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(request.hint) },
                isError = !valid,
                singleLine = request.numeric,
                minLines = if (request.numeric) 1 else 4,
                maxLines = if (request.numeric) 1 else 8,
                shape = MaterialTheme.shapes.extraLarge,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (request.numeric) KeyboardType.Number else KeyboardType.Text
                )
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }, enabled = valid) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
