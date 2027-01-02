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
import org.json.JSONArray

internal const val VIEW_CONN = "conn"
internal const val VIEW_LEARN = "learn"
private const val CONN_POLL_MS = 1500L
private const val LEARN_POLL_MS = 2000L

internal data class LearnedRow(
    val key: String,
    val level: Int,
    val failStreak: Int,
    val succStreak: Int,
    val modeShift: Boolean,
    val uses: Int,
    val updatedAt: Long
)

/**
 * 连接追踪与学习监视: what the engine decided for every flow, live, and what
 * it has learned.
 *
 * 连接追踪 lists each flow newest first with the app that opened it, the rule,
 * learned entry or list that decided its exit, the exit it took and how it
 * ended; 漏网 marks the flows nothing decided. 学习监视 is the learned-egress
 * table (direct, NAT64, WARP) with escalated entries first. The top-right
 * icon saves the complete persisted diagnostic history (plus this live state)
 * through the system file picker.
 */
@Composable
fun LearnMonitorScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val exportEvent by viewModel.logExportEvent.collectAsState()
    val exportMessage by viewModel.logExportMessage.collectAsState()
    val isExporting by viewModel.isExportingLogs.collectAsState()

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

    // The connection audit is polled by revision, so each poll carries only
    // what changed since the last one.
    var audit by remember { mutableStateOf(ConnAuditState()) }
    LaunchedEffect(Unit) {
        while (true) {
            val rev = audit.rev
            val snapshot = withContext(Dispatchers.IO) {
                runCatching { parseConnAudit(Mobile.getConnAudit(rev)) }.getOrNull()
            }
            if (snapshot != null) audit = audit.merge(snapshot)
            delay(CONN_POLL_MS)
        }
    }

    var learned by remember { mutableStateOf<List<LearnedRow>>(emptyList()) }
    LaunchedEffect(view) {
        if (view != VIEW_LEARN) return@LaunchedEffect
        while (true) {
            learned = withContext(Dispatchers.IO) { loadLearnedRows() }
            delay(LEARN_POLL_MS)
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
                title = if (view == VIEW_CONN) "连接追踪" else "学习记录表",
                canClear = view == VIEW_CONN,
                exporting = isExporting,
                onBack = { navController.popBackStack() },
                onClear = {
                    audit = ConnAuditState(rev = audit.rev)
                    scope.launch(Dispatchers.IO) { runCatching { Mobile.clearConnAudit() } }
                },
                onExport = { viewModel.exportLogs() }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { inner ->
        LearnMonitorContent(
            entries = audit.entries,
            learned = learned,
            view = view,
            onView = { view = it },
            query = query,
            onQuery = { query = it },
            filter = filter,
            onFilter = { filter = it },
            labelOf = labelOf,
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 16.dp)
        )
    }
}

/**
 * Top bar: back, clear (connection view only) and, top right, the export of
 * the complete diagnostic log through the system file picker.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LearnMonitorTopBar(
    title: String,
    canClear: Boolean,
    exporting: Boolean,
    onBack: () -> Unit,
    onClear: () -> Unit,
    onExport: () -> Unit
) {
    TopAppBar(
        title = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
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

/**
 * The page below the top bar: view switch, search, and either the filtered
 * connection list or the learned-egress table. Stateless: the screen owns the
 * polling and the inputs.
 */
@Composable
internal fun LearnMonitorContent(
    entries: List<ConnAuditEntry>,
    learned: List<LearnedRow>,
    view: String,
    onView: (String) -> Unit,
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

    val sortedLearned = remember(learned) {
        learned.sortedWith(compareByDescending<LearnedRow> { it.level }.thenByDescending { it.updatedAt })
    }
    val learnedVisible = remember(sortedLearned, query) {
        val q = query.trim()
        if (q.isEmpty()) sortedLearned else sortedLearned.filter { it.key.contains(q, ignoreCase = true) }
    }
    val levelCounts = remember(learned) {
        IntArray(3).also { c -> learned.forEach { if (it.level in 0..2) c[it.level]++ } }
    }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Column(modifier = modifier) {
        Spacer(modifier = Modifier.height(8.dp))
        LumineSegmentedControl(
            options = listOf(VIEW_CONN to "连接追踪", VIEW_LEARN to "学习记录表"),
            selected = view,
            onSelect = onView
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(if (view == VIEW_CONN) "搜索连接" else "搜索学习条目") },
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
        if (view == VIEW_CONN) {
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
                timeOf = { entry -> timeFormat.format(Date(entry.ts)) }
            )
        } else {
            Column(
                modifier = Modifier.padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "共 ${learned.size} 条学习条目",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "直连 ${levelCounts[0]}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "NAT64 ${levelCounts[1]}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "WARP ${levelCounts[2]}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            LearnedList(
                rows = learnedVisible,
                emptyMessage = if (learned.isEmpty()) "暂无学习条目" else EMPTY_RESULT_TEXT
            )
        }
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

private fun loadLearnedRows(): List<LearnedRow> {
    val text = runCatching { Mobile.getLearnedEntries() }.getOrDefault("[]")
    return runCatching {
        val arr = JSONArray(text)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            LearnedRow(
                key = o.optString("key"),
                level = o.optInt("level", 0),
                failStreak = o.optInt("fail_streak", 0),
                succStreak = o.optInt("succ_streak", 0),
                modeShift = o.optBoolean("mode_shift", false),
                uses = o.optInt("uses", 0),
                updatedAt = o.optLong("updated_at", 0L)
            )
        }
    }.getOrDefault(emptyList())
}

/**
 * Newest flow first. While the user sits at the top the list follows new
 * flows; scrolling away pauses that, and scrolling back to the top resumes it.
 */
@Composable
private fun ConnectionList(
    entries: List<ConnAuditEntry>,
    emptyMessage: String,
    ownerOf: (ConnAuditEntry) -> String,
    timeOf: (ConnAuditEntry) -> String
) {
    val listState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    val atTop by remember {
        derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) follow = atTop
        }
    }
    val newestId = entries.firstOrNull()?.id
    LaunchedEffect(newestId) {
        if (follow) listState.scrollToItem(0)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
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

@Composable
private fun LearnedList(rows: List<LearnedRow>, emptyMessage: String) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (rows.isEmpty()) {
            emptyStateItem(message = emptyMessage)
        } else {
            items(rows, key = { it.key }) { row ->
                LearnedRowCard(row)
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

@Composable
private fun LearnedRowCard(row: LearnedRow) {
    val scheme = MaterialTheme.colorScheme
    val (label, content) = when (row.level) {
        2 -> "WARP" to scheme.primary
        1 -> "NAT64" to scheme.secondary
        else -> "直连" to scheme.onSurfaceVariant
    }
    val container = scheme.surfaceContainerHigh
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = row.key,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = container,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = content,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "失败连击 ${row.failStreak}，成功连击 ${row.succStreak}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
            Text(
                text = "累计使用 ${row.uses} 次",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
            val extra = buildList {
                if (row.modeShift) add("干扰模式切换中")
                if (row.updatedAt > 0) {
                    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                    add("更新 ${fmt.format(Date(row.updatedAt * 1000L))}")
                }
            }
            if (extra.isNotEmpty()) {
                Text(
                    text = extra.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}
