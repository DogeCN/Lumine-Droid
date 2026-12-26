package com.moi.lumine.ui.screens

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.core.bridge.LumineCoreGateway
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.ui.ConfigViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.InetAddress

private data class ActivityStats(val tcp: Long = 0L, val udp: Long = 0L, val uptimeMillis: Long = 0L)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivityScreen(navController: NavController, viewModel: ConfigViewModel) {
    var section by rememberSaveable { mutableIntStateOf(0) }
    val sections = listOf("日志", "诊断")
    val active by viewModel.isVpnActive.collectAsState()
    val logs by viewModel.logSnapshot.collectAsState()
    val context = LocalContext.current
    val core = remember(context) { LumineCoreGateway.get(context) }
    var stats by remember { mutableStateOf(ActivityStats()) }

    LaunchedEffect(active) {
        while (isActive) {
            if (active) {
                runCatching {
                    val json = JSONObject(core.stats())
                    stats = ActivityStats(
                        tcp = json.optLong("tcp_conns"),
                        udp = json.optLong("udp_conns"),
                        uptimeMillis = json.optLong("uptime_ms")
                    )
                }
            } else {
                stats = ActivityStats()
            }
            delay(1_000L)
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ActivitySummary(
            errors = logs.errorCount,
            connections = stats.tcp + stats.udp,
            uptimeMillis = stats.uptimeMillis,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            sections.forEachIndexed { index, label ->
                SegmentedButton(
                    selected = section == index,
                    onClick = { section = index },
                    shape = SegmentedButtonDefaults.itemShape(index, sections.size),
                    label = { Text(label) }
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (section) {
                0 -> LogScreen(navController, viewModel)
                else -> DiagnosticsPanel(Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun ActivitySummary(errors: Int, connections: Long, uptimeMillis: Long, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SummaryMetric("错误", errors.toString(), if (errors > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            SummaryMetric("活跃连接", connections.toString(), MaterialTheme.colorScheme.primary)
            SummaryMetric("运行时长", formatUptime(uptimeMillis), MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun SummaryMetric(label: String, value: String, color: androidx.compose.ui.graphics.Color) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, color = color)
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
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("网络状态", style = MaterialTheme.typography.titleLarge)
                    Text("默认网络：${if (status.hasDefaultNetwork) "可用" else "不可用"}")
                    Text("IPv6：${status.ipv6Available?.let { if (it) "可用" else "不可用" } ?: "检测中"}")
                    Text("NAT64：${status.nat64Prefix ?: "未检测到前缀"}")
                    Text(status.lastEvent ?: "暂无网络事件", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = { NetworkMonitor.refresh(context) }) { Text("刷新网络状态") }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("单域名连通性", style = MaterialTheme.typography.titleLarge)
                    Text("使用设备系统解析器查询单个域名；启用 VPN 时，查询会按当前路由策略处理。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                    if (host.isBlank() || host.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) {
                                        "请输入有效域名"
                                    } else {
                                        val started = SystemClock.elapsedRealtime()
                                        runCatching {
                                            val addresses = InetAddress.getAllByName(host)
                                                .map { it.hostAddress.orEmpty() }
                                                .distinct()
                                            "解析成功 · ${SystemClock.elapsedRealtime() - started} ms\n${addresses.joinToString(" · ")}"
                                        }.getOrElse {
                                            "解析失败 · ${SystemClock.elapsedRealtime() - started} ms\n${it.message ?: "未知错误"}"
                                        }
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

private fun formatUptime(millis: Long): String {
    if (millis <= 0L) return "—"
    val seconds = millis / 1_000L
    val hours = seconds / 3_600L
    val minutes = (seconds % 3_600L) / 60L
    return if (hours > 0L) "${hours}h ${minutes}m" else "${minutes}m ${seconds % 60L}s"
}
