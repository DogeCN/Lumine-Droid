package com.moi.lumine.ui.screens

import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.List
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import java.util.Locale

private data class LiveStats(val downloadRate: Long = 0L, val uploadRate: Long = 0L, val uptimeMillis: Long = 0L)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectScreen(navController: NavController, viewModel: ConfigViewModel, onToggle: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val core = remember(context) { LumineCoreGateway.get(context) }
    val connected by viewModel.isVpnActive.collectAsState()
    val status by viewModel.vpnStatus.collectAsState()
    val configNames by viewModel.configList.collectAsState()
    val subscriptions by viewModel.subscriptions.collectAsState()
    val selectedConfig by viewModel.selectedConfigName.collectAsState()
    val selectedLabel by viewModel.selectedConfigDisplayName.collectAsState()
    val refreshingSubscriptions by viewModel.isRefreshingAllSubscriptions.collectAsState()
    val workMode by viewModel.homeWorkMode.collectAsState()
    var showConfigSheet by remember { mutableStateOf(false) }
    var liveStats by remember { mutableStateOf(LiveStats()) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            viewModel.importConfigUri(uri)
            viewModel.refreshConfigList()
        }
    }

    LaunchedEffect(showConfigSheet) {
        if (showConfigSheet) {
            viewModel.refreshConfigList()
            viewModel.refreshSubscriptions()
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
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        item {
            ConnectCard(
                connected = connected,
                busy = status.phase == "authorizing" || status.phase == "starting" || status.phase == "stopping",
                uptimeMillis = liveStats.uptimeMillis,
                onToggle = onToggle
            )
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth().clickable { showConfigSheet = true },
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(Modifier.size(40.dp), shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Description, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text("当前配置", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(selectedLabel, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.tertiaryContainer) {
                        Text(
                            policyLabel(workMode),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "选择配置", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RateCard("下载", liveStats.downloadRate, connected, Modifier.weight(1f))
                RateCard("上传", liveStats.uploadRate, connected, Modifier.weight(1f))
            }
        }
    }

    if (showConfigSheet) {
        val subscriptionByConfig = remember(subscriptions) { subscriptions.associateBy { it.configName } }
        val allConfigNames = remember(configNames, subscriptions, selectedConfig) {
            (configNames + subscriptions.map { it.configName } + selectedConfig)
                .filter(String::isNotBlank)
                .distinct()
        }
        ModalBottomSheet(onDismissRequest = { showConfigSheet = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text("选择配置", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(horizontal = 4.dp))
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { viewModel.refreshAllSubscriptions() },
                        enabled = !refreshingSubscriptions,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(if (refreshingSubscriptions) "刷新中" else "刷新订阅", maxLines = 1, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    FilledTonalButton(
                        onClick = { importLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("导入配置", maxLines = 1, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            showConfigSheet = false
                            navController.navigate(Screen.Subscriptions.route)
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.List, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("管理订阅", maxLines = 1, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                if (allConfigNames.isEmpty()) {
                    Text(
                        "暂无配置。可导入配置文件或添加订阅。",
                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 420.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(allConfigNames, key = { it }) { name ->
                            val chosen = name == selectedConfig
                            val subscription = subscriptionByConfig[name]
                            Surface(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    viewModel.activateConfig(name)
                                    showConfigSheet = false
                                },
                                color = if (chosen) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(18.dp)
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            subscription?.name ?: name,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            if (subscription == null) "本地配置 · $name" else "订阅配置 · $name",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    RadioButton(selected = chosen, onClick = null)
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ConnectCard(connected: Boolean, busy: Boolean, uptimeMillis: Long, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "connection-breath")
    val glow by transition.animateFloat(
        initialValue = 0.90f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_800), RepeatMode.Reverse),
        label = "connection-glow"
    )
    val container = if (connected) scheme.primaryContainer else scheme.surfaceContainerHigh
    val content = if (connected) scheme.onPrimaryContainer else scheme.onSurface
    Card(
        modifier = Modifier.fillMaxWidth().scale(if (busy) 0.99f else 1f),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Box(
            Modifier.fillMaxWidth().background(
                Brush.radialGradient(listOf(container.copy(alpha = if (connected) glow else 1f), container))
            )
        ) {
            Column(
                Modifier.fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    Modifier.size(76.dp),
                    shape = CircleShape,
                    color = content.copy(alpha = if (connected) 0.16f * glow else 0.10f)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (busy) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp, color = content)
                        else Icon(Icons.Default.PowerSettingsNew, contentDescription = null, tint = content, modifier = Modifier.size(34.dp))
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        when {
                            busy && connected -> "正在断开"
                            busy -> "正在连接"
                            connected -> "已连接"
                            else -> "未连接"
                        },
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (connected) Text(formatClock(uptimeMillis), style = MaterialTheme.typography.titleMedium, color = content.copy(alpha = 0.78f))
                }
                Button(
                    onClick = onToggle,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    shape = RoundedCornerShape(28.dp)
                ) { Text(if (connected) "断开" else "连接", style = MaterialTheme.typography.titleMedium) }
            }
        }
    }
}

@Composable
private fun RateCard(label: String, bytesPerSecond: Long, connected: Boolean, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 17.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                formatRate(bytesPerSecond),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

private fun formatRate(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B/s"
    bytes < 1024L * 1024L -> String.format(Locale.getDefault(), "%.1f KB/s", bytes / 1024.0)
    else -> String.format(Locale.getDefault(), "%.1f MB/s", bytes / (1024.0 * 1024.0))
}

private fun formatClock(millis: Long): String {
    val seconds = (millis / 1_000L).coerceAtLeast(0L)
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600L, (seconds % 3600L) / 60L, seconds % 60L)
}

private fun policyLabel(mode: String?): String = when (mode?.lowercase(Locale.ROOT)) {
    "tls-rf" -> "TLS-RF"
    "nat64" -> "NAT64"
    "direct" -> "直连"
    null, "" -> "默认策略"
    else -> mode.uppercase(Locale.ROOT)
}
