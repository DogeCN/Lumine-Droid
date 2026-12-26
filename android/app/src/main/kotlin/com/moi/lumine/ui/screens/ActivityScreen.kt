package com.moi.lumine.ui.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.SystemClock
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.RuntimeLogEntry
import com.moi.lumine.RuntimeLogLevel
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.ui.ConfigViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress

private enum class ActivityLogFilter(val title: String) {
    All("全部"), Info("信息"), Warning("警告"), Error("错误");

    fun matches(level: RuntimeLogLevel) = when (this) {
        All -> true
        Info -> level == RuntimeLogLevel.Info
        Warning -> level == RuntimeLogLevel.Warning
        Error -> level == RuntimeLogLevel.Error
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivityScreen(navController: NavController, viewModel: ConfigViewModel) {
    var section by rememberSaveable { mutableIntStateOf(0) }
    val sections = listOf("实时日志", "网络诊断")

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("动态", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(horizontal = 20.dp))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            sections.forEachIndexed { index, label ->
                SegmentedButton(
                    modifier = Modifier.weight(1f),
                    selected = section == index,
                    onClick = { section = index },
                    shape = SegmentedButtonDefaults.itemShape(index, sections.size),
                    label = { Text(label, maxLines = 1, softWrap = false, textAlign = TextAlign.Center) }
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (section == 0) LiveLogPanel(viewModel) else DiagnosticsPanel(Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun LiveLogPanel(viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val logs by viewModel.logSnapshot.collectAsState()
    val captureEnabled by viewModel.isLogCaptureEnabled.collectAsState()
    val connected by viewModel.isVpnActive.collectAsState()
    val exportEvent by viewModel.logExportEvent.collectAsState()
    val exportMessage by viewModel.logExportMessage.collectAsState()
    val exporting by viewModel.isExportingLogs.collectAsState()
    val listState = rememberLazyListState()
    var selectedFilter by rememberSaveable { mutableStateOf(ActivityLogFilter.All) }
    var filterMenu by remember { mutableStateOf(false) }
    var followTail by rememberSaveable { mutableStateOf(true) }
    val filtered = remember(logs.entries, selectedFilter) { logs.entries.filter { selectedFilter.matches(it.level) } }

    LaunchedEffect(filtered.lastOrNull()?.id, followTail) {
        if (followTail && filtered.isNotEmpty()) listState.scrollToItem(filtered.lastIndex)
    }
    LaunchedEffect(exportEvent) {
        val payload = exportEvent ?: return@LaunchedEffect
        try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, payload.uri)
                putExtra(Intent.EXTRA_SUBJECT, "Lumine 日志 ${payload.fileName}")
                putExtra(Intent.EXTRA_TEXT, "Lumine 导出日志：${payload.fileName}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(sendIntent, "分享日志"))
        } catch (_: ActivityNotFoundException) {
            viewModel.reportLogExportMessage("没有可用的分享应用")
        } finally {
            viewModel.consumeLogExportEvent()
        }
    }
    LaunchedEffect(exportMessage) {
        exportMessage ?: return@LaunchedEffect
        // Keep feedback unobtrusive; consuming avoids replay on tab changes.
        viewModel.consumeLogExportMessage()
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box {
                FilterChip(
                    selected = selectedFilter != ActivityLogFilter.All,
                    onClick = { filterMenu = true },
                    label = { Text(selectedFilter.title, maxLines = 1) },
                    trailingIcon = { Icon(Icons.Default.ExpandMore, contentDescription = null, modifier = Modifier.size(18.dp)) }
                )
                DropdownMenu(expanded = filterMenu, onDismissRequest = { filterMenu = false }) {
                    ActivityLogFilter.entries.forEach { filter ->
                        DropdownMenuItem(
                            text = { Text(filter.title) },
                            onClick = { selectedFilter = filter; filterMenu = false }
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { viewModel.toggleLogCapture() }, modifier = Modifier.size(42.dp)) {
                Icon(if (captureEnabled) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (captureEnabled) "暂停捕获" else "继续捕获")
            }
            IconButton(onClick = { followTail = !followTail }, modifier = Modifier.size(42.dp)) {
                Icon(if (followTail) Icons.Default.Lock else Icons.Default.LockOpen,
                    contentDescription = if (followTail) "锁定当前滚动位置" else "跟随最新日志")
            }
            IconButton(onClick = { viewModel.exportLogs() }, enabled = !exporting, modifier = Modifier.size(42.dp)) {
                Icon(Icons.Default.Share, contentDescription = "导出分享")
            }
            IconButton(onClick = { viewModel.clearLogs() }, modifier = Modifier.size(42.dp)) {
                Icon(Icons.Default.DeleteSweep, contentDescription = "清空日志")
            }
        }
        if (!captureEnabled) {
            Text("日志捕获已暂停", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.padding(start = 18.dp, bottom = 4.dp))
        }
        if (filtered.isEmpty()) {
            val emptyMessage = when {
                !captureEnabled -> "日志捕获已暂停"
                !connected -> "服务未运行，连接后将在此实时显示日志"
                else -> "正在监听核心日志…"
            }
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(emptyMessage, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(filtered, key = { it.id }) { log -> TerminalLogRow(log) }
            }
        }
    }
}

@Composable
private fun TerminalLogRow(log: RuntimeLogEntry) {
    val accent = when (log.level) {
        RuntimeLogLevel.Error -> MaterialTheme.colorScheme.error
        RuntimeLogLevel.Warning -> MaterialTheme.colorScheme.tertiary
        RuntimeLogLevel.Info -> MaterialTheme.colorScheme.primary
        RuntimeLogLevel.Debug -> MaterialTheme.colorScheme.secondary
        RuntimeLogLevel.Other -> MaterialTheme.colorScheme.outline
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Surface(Modifier.width(3.dp).height(28.dp), shape = RoundedCornerShape(2.dp), color = accent) {}
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                log.timestamp?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace) }
                log.tag?.let { Text(it, color = accent, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            Text(log.message, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun NetworkStatusBadge(label: String, value: String, positive: Boolean, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = if (positive) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            Text(
                value,
                style = MaterialTheme.typography.titleSmall,
                color = if (positive) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun DiagnosticsPanel(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val status by NetworkMonitor.status.collectAsState()
    val scope = rememberCoroutineScope()
    var domain by rememberSaveable { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NetworkStatusBadge(
                            label = "网络",
                            value = if (status.hasDefaultNetwork) "可用" else "断开",
                            positive = status.hasDefaultNetwork,
                            modifier = Modifier.weight(1f)
                        )
                        NetworkStatusBadge(
                            label = "IPv6",
                            value = status.ipv6Available?.let { if (it) "可用" else "不可用" } ?: "检测中",
                            positive = status.ipv6Available == true,
                            modifier = Modifier.weight(1f)
                        )
                        NetworkStatusBadge(
                            label = "NAT64",
                            value = if (status.nat64Prefix.isNullOrBlank()) "未检测" else "已检测",
                            positive = !status.nat64Prefix.isNullOrBlank(),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    TextButton(onClick = { NetworkMonitor.refresh(context) }, modifier = Modifier.align(Alignment.End)) {
                        Text("刷新状态")
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("网络诊断", style = MaterialTheme.typography.titleLarge)
                    Text("测试当前 DNS 配置对该域名的解析；VPN 运行时按当前路由策略处理。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = domain,
                        onValueChange = { domain = it.take(253) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("域名") },
                        placeholder = { Text("example.com") },
                        singleLine = true
                    )
                    Button(
                        onClick = {
                            val host = domain.trim().trimEnd('.')
                            testing = true
                            result = null
                            scope.launch {
                                result = withContext(Dispatchers.IO) {
                                    if (host.isBlank() || host.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) "请输入有效域名"
                                    else {
                                        val started = SystemClock.elapsedRealtime()
                                        runCatching {
                                            val addresses = InetAddress.getAllByName(host).map { it.hostAddress.orEmpty() }.distinct()
                                            "解析成功 · ${SystemClock.elapsedRealtime() - started} ms\n${addresses.joinToString(" · ")}"
                                        }.getOrElse { "解析失败 · ${SystemClock.elapsedRealtime() - started} ms\n${it.message ?: "未知错误"}" }
                                    }
                                }
                                testing = false
                            }
                        },
                        enabled = domain.isNotBlank() && !testing,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (testing) "正在检测" else "测试域名") }
                    result?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}
