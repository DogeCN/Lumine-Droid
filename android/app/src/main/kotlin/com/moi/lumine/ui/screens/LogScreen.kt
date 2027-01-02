package com.moi.lumine.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.moi.lumine.RuntimeLogEntry
import com.moi.lumine.RuntimeLogLevel
import com.moi.lumine.ui.components.EMPTY_RESULT_TEXT
import com.moi.lumine.ui.components.LumineFilterChip
import com.moi.lumine.ui.components.emptyStateItem
import kotlinx.coroutines.launch

private val LogCanvasColor = Color(0xFF07090E)
private val LogTimeColor = Color(0xFF5C6779)
private val LogTextColor = Color(0xFFE6EAF2)
private val LogInfoColor = Color(0xFF7EE2AE)
private val LogWarnColor = Color(0xFFFFC37A)
private val LogErrorColor = Color(0xFFFF8FA0)
private val LogDebugColor = Color(0xFF7C8AA5)
private val LogOtherColor = Color(0xFFAAB4C8)

/** The runtime-log tab, embedded in the single diagnostics page. */
@Composable
internal fun LogContent(
    entries: List<RuntimeLogEntry>,
    isRunning: Boolean,
    onClear: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var selectedLevel by remember { mutableStateOf(LogLevelFilter.All) }
    var follow by remember { mutableStateOf(true) }

    val filteredLogs = remember(entries, selectedLevel, query) {
        val levelFiltered = if (selectedLevel == LogLevelFilter.All) {
            entries
        } else {
            entries.filter { selectedLevel.matches(it.level) }
        }
        val q = query.trim()
        if (q.isEmpty()) levelFiltered else levelFiltered.filter { it.raw.contains(q, ignoreCase = true) }
    }
    // New records are appended by the runtime model; the terminal shows the
    // newest record first, while the persisted export remains oldest first.
    val displayLogs = remember(filteredLogs) { filteredLogs.asReversed() }
    val atTop by remember {
        derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            follow = if (scrolling) false else atTop
        }
    }
    LaunchedEffect(displayLogs.firstOrNull()?.id, selectedLevel, query) {
        if (follow && displayLogs.isNotEmpty()) listState.scrollToItem(0)
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                shape = MaterialTheme.shapes.extraLarge,
                placeholder = { Text("搜索") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "清除")
                        }
                    }
                }
            )
            IconButton(onClick = {
                follow = true
                onClear()
            }) {
                Icon(Icons.Default.DeleteSweep, contentDescription = "清空运行日志")
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LogLevelFilter.entries.forEach { filter ->
                LumineFilterChip(
                    selected = selectedLevel == filter,
                    onClick = { selectedLevel = filter },
                    label = filter.label
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = LogCanvasColor,
                modifier = Modifier.fillMaxSize()
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (displayLogs.isEmpty()) {
                        emptyStateItem(
                            message = when {
                                entries.isNotEmpty() -> EMPTY_RESULT_TEXT
                                isRunning -> "等待日志"
                                else -> "暂无日志"
                            },
                            tint = LogDebugColor
                        )
                    } else {
                        items(displayLogs, key = { it.id }) { log -> LogLine(log) }
                    }
                }
            }
            if (!atTop && displayLogs.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = {
                        follow = true
                        scope.launch { listState.animateScrollToItem(0) }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    icon = { Icon(Icons.Default.ArrowUpward, contentDescription = null) },
                    text = { Text("回到顶部") }
                )
            }
        }
    }
}

@Composable
private fun LogLine(log: RuntimeLogEntry) {
    val (abbr, color) = when (log.level) {
        RuntimeLogLevel.Info -> "INF" to LogInfoColor
        RuntimeLogLevel.Warn -> "WRN" to LogWarnColor
        RuntimeLogLevel.Error -> "ERR" to LogErrorColor
        RuntimeLogLevel.Debug -> "DBG" to LogDebugColor
        RuntimeLogLevel.Other -> "OTH" to LogOtherColor
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        log.timestamp?.let { ts ->
            Text(
                text = ts,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Normal
                ),
                color = LogTimeColor
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = abbr,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            ),
            color = color
        )
        Spacer(modifier = Modifier.width(8.dp))
        log.tag?.let { tag ->
            Text(
                text = tag,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Normal
                ),
                color = LogTimeColor,
                maxLines = 1
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = log.message,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Normal
            ),
            color = LogTextColor,
            modifier = Modifier.weight(1f)
        )
    }
}

internal enum class LogLevelFilter(val label: String) {
    All("全部"),
    Info("信息"),
    Warn("警告"),
    Error("错误"),
    Debug("调试");

    fun matches(level: RuntimeLogLevel): Boolean = when (this) {
        All -> true
        Info -> level == RuntimeLogLevel.Info
        Warn -> level == RuntimeLogLevel.Warn
        Error -> level == RuntimeLogLevel.Error
        Debug -> level == RuntimeLogLevel.Debug
    }
}
