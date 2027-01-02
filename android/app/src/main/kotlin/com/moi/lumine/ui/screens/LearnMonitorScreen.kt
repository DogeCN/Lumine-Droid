package com.moi.lumine.ui.screens

import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.ConnAuditEntry
import com.moi.lumine.model.ConnAuditState
import com.moi.lumine.model.ConnFilter
import com.moi.lumine.model.countByFilter
import com.moi.lumine.model.matchesQuery
import com.moi.lumine.model.parseConnAudit
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.EMPTY_RESULT_TEXT
import com.moi.lumine.ui.components.LumineFilterChip
import com.moi.lumine.ui.components.LumineSegmentedControl
import com.moi.lumine.ui.components.emptyStateItem
import com.moi.lumine.ui.theme.StatusBadContent
import com.moi.lumine.ui.theme.StatusBadFill
import com.moi.lumine.ui.theme.StatusOkContent
import com.moi.lumine.ui.theme.StatusOkFill
import com.moi.lumine.ui.theme.StatusWarnContent
import com.moi.lumine.ui.theme.StatusWarnFill
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobile.Mobile

internal const val VIEW_CONN = "conn"
internal const val VIEW_LOG = "log"
private const val CONN_POLL_MS = 1500L

/** The single diagnostics destination: connection tracking and runtime logs. */
@Composable
fun LearnMonitorScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val exportEvent by viewModel.logExportEvent.collectAsState()
    val exportMessage by viewModel.logExportMessage.collectAsState()
    val isExporting by viewModel.isExportingLogs.collectAsState()
    val logSnapshot by viewModel.logSnapshot.collectAsState()
    val vpnStatus by viewModel.vpnStatus.collectAsState()

    var pendingExportUri by remember { mutableStateOf<Uri?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val src = pendingExportUri
        pendingExportUri = null
        if (uri != null && src != null) {
            scope.launch(Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openInputStream(src)?.use { input ->
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            input.copyTo(out)
                        }
                    }
                    true
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    viewModel.reportLogExportMessage(if (ok) "日志已保存" else "日志保存失败")
                }
            }
        }
    }
    LaunchedEffect(exportMessage) {
        val current = exportMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(current)
        viewModel.consumeLogExportMessage()
    }
    LaunchedEffect(exportEvent) {
        val payload = exportEvent ?: return@LaunchedEffect
        pendingExportUri = payload.uri
        exportLauncher.launch(payload.fileName)
        viewModel.consumeLogExportEvent()
    }

    var view by rememberSaveable { mutableStateOf(VIEW_CONN) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ConnFilter.All) }
    var confirmClearLearned by remember { mutableStateOf(false) }
    var audit by remember { mutableStateOf(ConnAuditState()) }

    LaunchedEffect(view) {
        if (view != VIEW_CONN) return@LaunchedEffect
        while (true) {
            val rev = audit.rev
            val snapshot = withContext(Dispatchers.IO) {
                runCatching { parseConnAudit(Mobile.getConnAudit(rev)) }.getOrNull()
            }
            if (snapshot != null) audit = audit.merge(snapshot)
            delay(CONN_POLL_MS)
        }
    }

    val packageManager = context.packageManager
    val labels = remember { HashMap<String, String>() }
    val labelOf: (String) -> String = { pkg ->
        if (pkg.isEmpty()) "" else labels.getOrPut(pkg) { appLabelOf(packageManager, pkg) }
    }

    Scaffold(
        topBar = {
            LearnMonitorTopBar(
                title = "日志与诊断",
                canClear = view == VIEW_CONN,
                exporting = isExporting,
                onBack = { navController.popBackStack() },
                onClear = {
                    audit = ConnAuditState(rev = audit.rev)
                    scope.launch(Dispatchers.IO) { runCatching { Mobile.clearConnAudit() } }
                },
                onExport = { viewModel.exportLogs() },
                onClearLearned = { confirmClearLearned = true }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(8.dp))
            LumineSegmentedControl(
                options = listOf(VIEW_CONN to "连接追踪", VIEW_LOG to "运行日志"),
                selected = view,
                onSelect = { view = it }
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (view == VIEW_CONN) {
                LearnMonitorContent(
                    entries = audit.entries,
                    query = query,
                    onQuery = { query = it },
                    filter = filter,
                    onFilter = { filter = it },
                    labelOf = labelOf,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            } else {
                LogContent(
                    entries = logSnapshot.entries,
                    isRunning = vpnStatus.phase == "running" || vpnStatus.phase == "starting",
                    onClear = viewModel::clearLogs,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
        }
    }

    if (confirmClearLearned) {
        AlertDialog(
            shape = MaterialTheme.shapes.extraLarge,
            onDismissRequest = { confirmClearLearned = false },
            title = { Text("清空学习记录") },
            text = { Text("已学习的出口将被清空。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearLearned = false
                    scope.launch {
                        val cleared = withContext(Dispatchers.IO) {
                            runCatching {
                                Mobile.setWorkingDir(context.filesDir.absolutePath)
                                Mobile.clearLearnedEntries()
                            }.getOrNull()
                        }
                        snackbarHostState.showSnackbar(
                            if (cleared == null) "清空失败" else "已清空 $cleared 条"
                        )
                    }
                }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearLearned = false }) { Text("取消") }
            }
        )
    }
}

/** Top bar with at most three actions and one SAF export entry point. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LearnMonitorTopBar(
    title: String,
    canClear: Boolean,
    exporting: Boolean,
    onBack: () -> Unit,
    onClear: () -> Unit,
    onExport: () -> Unit,
    onClearLearned: () -> Unit = {}
) {
    TopAppBar(
        title = {
            Text(text = title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
        },
        actions = {
            if (canClear) {
                IconButton(onClick = onClear) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "清空连接记录")
                }
            }
            IconButton(onClick = onClearLearned) {
                Icon(Icons.Default.DeleteSweep, contentDescription = "清空学习记录")
            }
            if (exporting) {
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            } else {
                IconButton(onClick = onExport) {
                    Icon(Icons.Default.Save, contentDescription = "导出完整诊断日志（SAF 保存）")
                }
            }
        }
    )
}

/** Search and filter the connection-audit list; no learned-table UI here. */
@Composable
internal fun LearnMonitorContent(
    entries: List<ConnAuditEntry>,
    query: String,
    onQuery: (String) -> Unit,
    filter: ConnFilter,
    onFilter: (ConnFilter) -> Unit,
    labelOf: (String) -> String,
    modifier: Modifier = Modifier
) {
    val searched = remember(entries, query) {
        entries.filter { it.matchesQuery(query, labelOf(it.app)) }
    }
    val counts = remember(searched) { searched.countByFilter() }
    val visible = remember(searched, filter) { searched.filter { filter.matches(it) } }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Column(modifier = modifier) {
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("搜索连接") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }) {
                        Icon(Icons.Default.Close, contentDescription = "清除")
                    }
                }
            },
            singleLine = true,
            shape = MaterialTheme.shapes.extraLarge
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ConnFilter.entries.forEach { option ->
                LumineFilterChip(
                    selected = filter == option,
                    onClick = { onFilter(option) },
                    label = "${filterName(option)} ${counts[option] ?: 0}"
                )
            }
        }
        ConnectionList(
            entries = visible,
            emptyMessage = if (entries.isEmpty()) "暂无连接" else EMPTY_RESULT_TEXT,
            ownerOf = { entry -> ownerName(entry.app, labelOf(entry.app)) },
            timeOf = { entry -> timeFormat.format(Date(entry.ts)) },
            modifier = Modifier.weight(1f).fillMaxWidth()
        )
    }
}

private fun filterName(filter: ConnFilter): String = when (filter) {
    ConnFilter.All -> "全部"
    ConnFilter.Rule -> "规则"
    ConnFilter.Learned -> "学习"
    ConnFilter.Leak -> "漏网"
    ConnFilter.Failed -> "失败"
}

private fun appLabelOf(packageManager: PackageManager, pkg: String): String = runCatching {
    packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
}.getOrDefault("")

/**
 * Newest flow first. While the user sits at the top the list follows new
 * flows; scrolling away pauses that, and scrolling back to the top resumes it.
 */
@Composable
private fun ConnectionList(
    entries: List<ConnAuditEntry>,
    emptyMessage: String,
    ownerOf: (ConnAuditEntry) -> String,
    timeOf: (ConnAuditEntry) -> String,
    modifier: Modifier = Modifier.fillMaxSize()
) {
    val listState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    val atTop by remember {
        derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            follow = if (scrolling) false else atTop
        }
    }
    val newestId = entries.firstOrNull()?.id
    LaunchedEffect(newestId) {
        if (follow) listState.scrollToItem(0)
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (entries.isEmpty()) {
            emptyStateItem(message = emptyMessage)
        } else {
            items(entries, key = { it.id }) { entry ->
                var expanded by remember(entry.id) { mutableStateOf(false) }
                ConnAuditCard(
                    entry = entry,
                    owner = ownerOf(entry),
                    time = timeOf(entry),
                    expanded = expanded,
                    onToggle = { expanded = !expanded }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnAuditCard(
    entry: ConnAuditEntry,
    owner: String,
    time: String,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraLarge)
            .clickable(onClick = onToggle),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.host.ifEmpty { entry.target },
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val stateText = stateLabel(entry)
                if (stateText.isNotEmpty()) {
                    val (fill, content) = when (stateTone(entry)) {
                        StateTone.Good -> StatusOkFill to StatusOkContent
                        StateTone.Warn -> StatusWarnFill to StatusWarnContent
                        StateTone.Bad -> StatusBadFill to StatusBadContent
                        StateTone.Neutral -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
                    }
                    Pill(text = stateText, container = fill, content = content)
                }
                Pill(text = owner, container = scheme.surfaceContainerHigh, content = scheme.onSurface)
                Pill(
                    text = endpointLabel(entry),
                    container = scheme.surfaceContainerHigh,
                    content = scheme.onSurfaceVariant,
                    mono = true
                )
                val decision = decisionLabel(entry)
                if (decision.isNotEmpty()) {
                    // 漏网 is the flag to scan for, so it takes the warning tone;
                    // a decided flow reads in the accent, a LAN flow stays quiet.
                    val (fill, content) = when {
                        entry.leak -> StatusWarnFill to StatusWarnContent
                        entry.src == "local" -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
                        else -> scheme.surfaceContainerHigh to scheme.primary
                    }
                    Pill(text = decision, container = fill, content = content, mono = entry.src == "rule")
                }
                val egress = egressLabel(entry.egress)
                if (egress.isNotEmpty()) {
                    Pill(text = egress, container = scheme.surfaceContainerHigh, content = scheme.onSurface)
                }
            }
            if (entry.err.isNotEmpty()) {
                Text(
                    text = entry.err,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.error,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (expanded) {
                DetailLine("目标", entry.target)
                DetailLine("策略", entry.mode)
                if (entry.drops > 0) DetailLine("丢弃", "${entry.drops} 个 UDP 包")
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    if (value.isEmpty()) return
    Row {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(36.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun Pill(text: String, container: Color, content: Color, mono: Boolean = false) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = container,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}
