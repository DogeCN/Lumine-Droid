package com.moi.lumine.ui.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import com.moi.lumine.ui.components.LumineFilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.RuntimeLogEntry
import com.moi.lumine.RuntimeLogLevel
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.emptyStateItem

private val LogCanvasColor = Color(0xFF07090E)
private val LogTimeColor = Color(0xFF5C6779)
private val LogTextColor = Color(0xFFE6EAF2)
private val LogInfoColor = Color(0xFF7EE2AE)
private val LogErrorColor = Color(0xFFFF8FA0)
private val LogDebugColor = Color(0xFF7C8AA5)
private val LogOtherColor = Color(0xFFAAB4C8)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val logSnapshot by viewModel.logSnapshot.collectAsState()
    val isLogCaptureEnabled by viewModel.isLogCaptureEnabled.collectAsState()
    val vpnStatus by viewModel.vpnStatus.collectAsState()
    val exportEvent by viewModel.logExportEvent.collectAsState()
    val exportMessage by viewModel.logExportMessage.collectAsState()
    val isExportingLogs by viewModel.isExportingLogs.collectAsState()
    val config by viewModel.currentConfig.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val logScope = rememberCoroutineScope()
    var pendingLogUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val logExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val src = pendingLogUri
        pendingLogUri = null
        if (uri != null && src != null) {
            logScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openInputStream(src)?.use { input ->
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            input.copyTo(out)
                        }
                    }
                    true
                }.getOrDefault(false)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    viewModel.reportLogExportMessage(if (ok) "日志已保存" else "日志保存失败")
                }
            }
        }
    }
    var isAutoScrollEnabled by remember { mutableStateOf(true) }
    var selectedLevel by remember { mutableStateOf(LogLevelFilter.All) }
    var levelMenuExpanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val allLogs = logSnapshot.entries
    val filteredLogs = remember(allLogs, selectedLevel, query) {
        val levelFiltered = if (selectedLevel == LogLevelFilter.All) {
            allLogs
        } else {
            allLogs.filter { selectedLevel.matches(it.level) }
        }
        val q = query.trim()
        if (q.isEmpty()) {
            levelFiltered
        } else {
            levelFiltered.filter { it.raw.contains(q, ignoreCase = true) }
        }
    }
    val displayLogs = remember(filteredLogs) { filteredLogs.asReversed() }
    LaunchedEffect(displayLogs.firstOrNull()?.id, selectedLevel, query, isAutoScrollEnabled) {
        if (isAutoScrollEnabled && displayLogs.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(exportMessage) {
        val current = exportMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(current)
        viewModel.consumeLogExportMessage()
    }

    LaunchedEffect(exportEvent) {
        val payload = exportEvent ?: return@LaunchedEffect
        pendingLogUri = payload.uri
        logExportLauncher.launch(payload.fileName)
        viewModel.consumeLogExportEvent()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("日志") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { levelMenuExpanded = true }) {
                            Icon(Icons.Default.Tune, contentDescription = "日志级别")
                        }
                        DropdownMenu(
                            expanded = levelMenuExpanded,
                            onDismissRequest = { levelMenuExpanded = false }
                        ) {
                            listOf("DEBUG", "INFO", "WARN", "ERROR").forEach { level ->
                                DropdownMenuItem(
                                    text = { Text(level) },
                                    trailingIcon = {
                                        if (config.logLevel == level) {
                                            Icon(Icons.Default.Check, contentDescription = null)
                                        }
                                    },
                                    onClick = {
                                        viewModel.updateConfig(config.copy(logLevel = level))
                                        viewModel.saveConfig()
                                        levelMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    IconButton(onClick = { viewModel.toggleLogCapture() }) {
                        Icon(
                            Icons.Default.BugReport,
                            contentDescription = if (isLogCaptureEnabled) "停止捕捉" else "开始捕捉",
                            tint = if (isLogCaptureEnabled) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    IconButton(onClick = { isAutoScrollEnabled = !isAutoScrollEnabled }) {
                        Icon(
                            if (isAutoScrollEnabled) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "自动滚动"
                        )
                    }
                    IconButton(onClick = { viewModel.clearLogs() }) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "清空")
                    }
                    if (isExportingLogs) {
                        Box(
                            modifier = Modifier.size(48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                    } else {
                        IconButton(onClick = { viewModel.exportLogs() }) {
                            Icon(Icons.Default.Save, contentDescription = "保存日志到文件")
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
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
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LogLevelFilter.entries.forEach { filter ->
                    LumineFilterChip(
                        selected = selectedLevel == filter,
                        onClick = { selectedLevel = filter },
                        label = filter.label,
                        mono = true
                    )
                }
            } 
            Spacer(modifier = Modifier.height(12.dp))
            Surface(
                shape = MaterialTheme.shapes.large,
                color = LogCanvasColor,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (displayLogs.isEmpty()) {
                        if (allLogs.isNotEmpty()) {
                            // Logs exist but the search or level hides them all:
                            // the shared empty state, in the canvas's own tones.
                            emptyStateItem(tint = LogDebugColor)
                        } else {
                            item {
                                EmptyLogState(
                                    isRunning = vpnStatus.phase == "running" || vpnStatus.phase == "starting"
                                )
                            }
                        }
                    } else {
                        items(displayLogs, key = { it.id }) { log ->
                            LogLine(log)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun EmptyLogState(isRunning: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (isRunning) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                color = LogDebugColor
            )
        } else {
            Icon(
                Icons.Default.BugReport,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = LogTimeColor
            )
        }
        Text(
            text = "暂无日志",
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = LogDebugColor
        )
    }
}

@Composable
private fun LogLine(log: RuntimeLogEntry) {
    val (abbr, color) = when (log.level) {
        RuntimeLogLevel.Info -> "INF" to LogInfoColor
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
        if (log.tag != null) {
            Text(
                text = log.tag,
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

private enum class LogLevelFilter(val label: String) {
    All("ALL"),
    Info("INF"),
    Error("ERR"),
    Debug("DBG"),
    Other("OTH");

    fun matches(level: RuntimeLogLevel): Boolean {
        return when (this) {
            All -> true
            Info -> level == RuntimeLogLevel.Info
            Error -> level == RuntimeLogLevel.Error
            Debug -> level == RuntimeLogLevel.Debug
            Other -> level == RuntimeLogLevel.Other
        }
    }
}
