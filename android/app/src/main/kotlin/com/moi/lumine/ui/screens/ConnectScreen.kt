package com.moi.lumine.ui.screens

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.core.bridge.LumineCoreGateway
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

private data class LiveStats(
    val downloadRate: Long = 0L,
    val uploadRate: Long = 0L,
    val tcpConnections: Long = 0L,
    val udpConnections: Long = 0L,
    val uptimeMillis: Long = 0L
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectScreen(
    navController: NavController,
    viewModel: ConfigViewModel,
    onToggle: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val core = remember(context) { LumineCoreGateway.get(context) }
    val connected by viewModel.isVpnActive.collectAsState()
    val status by viewModel.vpnStatus.collectAsState()
    val configNames by viewModel.configList.collectAsState()
    val selectedConfig by viewModel.selectedConfigName.collectAsState()
    val selectedLabel by viewModel.selectedConfigDisplayName.collectAsState()
    val refreshingSubscriptions by viewModel.isRefreshingAllSubscriptions.collectAsState()
    val workMode by viewModel.homeWorkMode.collectAsState()
    var showConfigSheet by remember { mutableStateOf(false) }
    var liveStats by remember { mutableStateOf(LiveStats()) }
    var importMessage by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            importMessage = viewModel.importConfigUri(uri) ?: "配置已导入"
            viewModel.refreshConfigList()
        }
    }

    LaunchedEffect(connected) {
        var previousDown = 0L
        var previousUp = 0L
        var previousAt = 0L
        while (connected && isActive) {
            runCatching {
                val stats = JSONObject(core.stats())
                val now = SystemClock.elapsedRealtime()
                val elapsed = (now - previousAt).coerceAtLeast(1L)
                val down = stats.optLong("down")
                val up = stats.optLong("up")
                liveStats = LiveStats(
                    downloadRate = if (previousAt == 0L) 0L else (down - previousDown).coerceAtLeast(0L) * 1000L / elapsed,
                    uploadRate = if (previousAt == 0L) 0L else (up - previousUp).coerceAtLeast(0L) * 1000L / elapsed,
                    tcpConnections = stats.optLong("tcp_conns"),
                    udpConnections = stats.optLong("udp_conns"),
                    uptimeMillis = stats.optLong("uptime_ms")
                )
                previousDown = down
                previousUp = up
                previousAt = now
            }
            delay(1_000L)
        }
        if (!connected) liveStats = LiveStats()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            ConnectCard(
                connected = connected,
                busy = status.phase == "authorizing" || status.phase == "starting" || status.phase == "stopping",
                message = status.message,
                onToggle = onToggle
            )
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().clickable { showConfigSheet = true },
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text("当前配置", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(selectedLabel, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text("切换", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("实时流量", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    RateCard("下载", liveStats.downloadRate, Modifier.weight(1f))
                    RateCard("上传", liveStats.uploadRate, Modifier.weight(1f))
                }
            }
        }
        item {
            Card(
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("活跃连接", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        CompactMetric("TCP", liveStats.tcpConnections.toString())
                        CompactMetric("UDP", liveStats.udpConnections.toString())
                        CompactMetric("运行时长", formatDuration(liveStats.uptimeMillis))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("默认策略", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(workMode ?: "tls-rf", fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        item {
            importMessage?.let { message ->
                TextButton(onClick = { importMessage = null }) { Text(message) }
            }
        }
    }

    if (showConfigSheet) {
        ModalBottomSheet(onDismissRequest = { showConfigSheet = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                Text("配置", style = MaterialTheme.typography.headlineSmall)
                Text("选择要用于此连接的配置", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { viewModel.refreshAllSubscriptions() },
                        enabled = !refreshingSubscriptions
                    ) { Text("刷新订阅") }
                    TextButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/*", "*/*")) }) {
                        Text("导入本地配置")
                    }
                    TextButton(onClick = {
                        showConfigSheet = false
                        navController.navigate(Screen.Subscriptions.route)
                    }) { Text("订阅管理") }
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().height(320.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            ) {
                items(configNames, key = { it }) { name ->
                    val chosen = name == selectedConfig
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable {
                            viewModel.activateConfig(name)
                            showConfigSheet = false
                        },
                        color = if (chosen) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                            Text(name, style = MaterialTheme.typography.titleSmall)
                            Text(if (chosen) "当前选择" else "点按切换", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ConnectCard(connected: Boolean, busy: Boolean, message: String, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val scale by animateFloatAsState(
        targetValue = if (busy) 0.985f else 1f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 420f),
        label = "connect-card-spring"
    )
    val container = if (connected) scheme.primaryContainer else scheme.surfaceContainerHigh
    val content = if (connected) scheme.onPrimaryContainer else scheme.onSurface
    Card(
        modifier = Modifier.fillMaxWidth().scale(scale).clickable(onClick = onToggle),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Box(
            Modifier.fillMaxWidth().background(
                Brush.verticalGradient(listOf(container, scheme.surfaceContainerLow.copy(alpha = 0.82f)))
            )
        ) {
            Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(Modifier.size(54.dp), shape = CircleShape, color = content.copy(alpha = 0.11f)) {
                        Box(contentAlignment = Alignment.Center) {
                            if (busy) CircularProgressIndicator(Modifier.size(23.dp), strokeWidth = 2.dp, color = content)
                            else Icon(Icons.Default.PowerSettingsNew, contentDescription = null, tint = content)
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                busy && connected -> "正在断开"
                                busy -> "正在连接"
                                connected -> "已连接"
                                else -> "未连接"
                            },
                            style = MaterialTheme.typography.headlineSmall,
                            color = content
                        )
                        Text(
                            message.ifBlank { if (connected) "Lumine 隧道正在保护此设备" else "轻触卡片以连接" },
                            style = MaterialTheme.typography.bodyMedium,
                            color = content.copy(alpha = 0.78f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Button(onClick = onToggle, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (connected) "断开连接" else "开始连接")
                }
            }
        }
    }
}

@Composable
private fun RateCard(label: String, bytesPerSecond: Long, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(formatRate(bytesPerSecond), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text("每秒", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CompactMetric(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
    }
}

private fun formatRate(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B/s"
    bytes < 1024L * 1024L -> "%.1f KB/s".format(bytes / 1024.0)
    else -> "%.2f MB/s".format(bytes / (1024.0 * 1024.0))
}

private fun formatDuration(millis: Long): String {
    if (millis <= 0L) return "—"
    val totalSeconds = millis / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    return if (hours > 0L) "${hours}h ${minutes}m" else "${minutes}m ${totalSeconds % 60L}s"
}
