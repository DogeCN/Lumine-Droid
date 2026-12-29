package com.moi.lumine.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Help
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.model.IPPool
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.SectionHeader
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

private fun formatBytesSafe(bytes: Long): String {
    if (bytes < 0) return "-"
    if (bytes < 1024L) return "$bytes B"
    if (bytes < 1024L * 1024L) return String.format("%.1f KB", bytes / 1024f)
    return String.format("%.2f MB", bytes / (1024f * 1024f))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalSettingsScreen(navController: NavController, viewModel: ConfigViewModel) {
    val config by viewModel.currentConfig.collectAsState()
    val networkStatus by NetworkMonitor.status.collectAsState()

    var logLevel by remember { mutableStateOf(config.logLevel) }
    var defaultMode by remember { mutableStateOf(config.defaultPolicy.mode ?: "tls-rf") }
    var notice by remember { mutableStateOf<String?>(null) }
    var logFilesLine by remember { mutableStateOf("") }
    var showAddPool by remember { mutableStateOf(false) }

    val context = LocalContext.current

    LaunchedEffect(config.logLevel, config.defaultPolicy.mode) {
        logLevel = config.logLevel
        defaultMode = config.defaultPolicy.mode ?: "tls-rf"
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            runCatching {
                val dir = File(context.filesDir, "logs")
                val files = dir.listFiles()?.filter { it.name.startsWith("lumine") } ?: emptyList()
                val total = files.sumOf { it.length() }
                logFilesLine = if (files.isEmpty()) {
                    "累计诊断日志：暂时没有记录；启动后自动追加，重启后保留"
                } else {
                    "累计诊断日志：${files.size} 个，共 ${formatBytesSafe(total)}；不自动清理，卸载或清除应用数据后删除"
                }
            }
            delay(2000L)
        }
    }

    val scope = rememberCoroutineScope()

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                notice = viewModel.importConfigUri(uri) ?: "配置导入成功"
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("系统设置") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        val updatedConfig = config.copy(
                            logLevel = logLevel,
                            defaultPolicy = config.defaultPolicy.copy(mode = defaultMode)
                        )
                        viewModel.updateConfig(updatedConfig)
                        viewModel.saveConfig()
                        notice = "设置已保存"
                    }) {
                        Icon(Icons.Default.Save, contentDescription = "Save")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            if (notice != null) {
                Text(
                    text = notice ?: "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            SectionHeader(
                text = "核心",
                modifier = Modifier.padding(top = 8.dp, bottom = 8.dp)
            )
            SettingsCard {
                SettingRow(icon = Icons.Default.Language, title = "NAT64 自动故障转移") {
                    Switch(
                        checked = config.dns.nat64Enabled != false,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                val updated = config.copy(dns = config.dns.copy(nat64Enabled = enabled))
                                viewModel.updateConfig(updated)
                                viewModel.saveConfig()
                            }
                        }
                    )
                }
                CardDivider()
                SettingRow(icon = Icons.Default.Security, title = "阻断 UDP/443") {
                    Switch(
                        checked = config.blockUdp443 == true,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                val updated = config.copy(blockUdp443 = enabled)
                                viewModel.updateConfig(updated)
                                viewModel.saveConfig()
                            }
                        }
                    )
                }
            }

            SectionHeader(
                text = "日志",
                modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
            )
            SettingsCard {
                OptionChips(
                    options = listOf("DEBUG", "INFO", "WARN", "ERROR"),
                    selected = logLevel,
                    onSelect = { logLevel = it }
                )
            }

            SectionHeader(
                text = "默认策略",
                modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
            )
            SettingsCard {
                OptionChips(
                    options = listOf("tls-rf", "direct", "raw", "ttl-d", "block"),
                    selected = defaultMode,
                    onSelect = { defaultMode = it },
                    mono = true
                )
            }

            SectionHeader(
                text = "网络",
                modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
            )
            val ipv6Label: String
            val ipv6Icon: ImageVector
            val ipv6Container: Color
            val ipv6Content: Color
            when (networkStatus.ipv6Available) {
                true -> {
                    ipv6Label = "可用"
                    ipv6Icon = Icons.Default.CheckCircle
                    ipv6Container = MaterialTheme.colorScheme.primaryContainer
                    ipv6Content = MaterialTheme.colorScheme.onPrimaryContainer
                }
                false -> {
                    ipv6Label = "不可用"
                    ipv6Icon = Icons.Default.Warning
                    ipv6Container = MaterialTheme.colorScheme.errorContainer
                    ipv6Content = MaterialTheme.colorScheme.onErrorContainer
                }
                null -> {
                    ipv6Label = "未知"
                    ipv6Icon = Icons.Default.Help
                    ipv6Container = MaterialTheme.colorScheme.surfaceContainerHigh
                    ipv6Content = MaterialTheme.colorScheme.onSurfaceVariant
                }
            }
            SettingsCard {
                SettingRow(icon = Icons.Default.Dns, title = "IPv6") {
                    StatusPill(icon = ipv6Icon, label = ipv6Label, container = ipv6Container, content = ipv6Content)
                }
                CardDivider()
                SettingRow(icon = Icons.Default.Language, title = "NAT64 前缀") {
                    StatusPill(
                        label = networkStatus.nat64Prefix?.takeIf { it.isNotBlank() } ?: "—",
                        container = MaterialTheme.colorScheme.surfaceContainerHigh,
                        content = MaterialTheme.colorScheme.onSurfaceVariant,
                        mono = true
                    )
                }
                CardDivider()
                SettingRow(
                    icon = Icons.Default.Info,
                    title = networkStatus.lastEvent?.let { "最近事件：$it" } ?: "最近事件 —"
                ) { }
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = { NetworkMonitor.refresh(context) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("重新检测")
            }

            val pools = config.ipPools ?: emptyMap()
            SectionHeader(
                text = "IP 池",
                modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
            )
            SettingsCard {
                if (pools.isEmpty()) {
                    Text(
                        text = "暂无",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    var firstRow = true
                    pools.forEach { (tag, pool) ->
                        if (!firstRow) CardDivider()
                        firstRow = false
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "\$$tag",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            StatusPill(
                                label = "${pool.ips?.size ?: 0} IP",
                                container = MaterialTheme.colorScheme.surfaceContainerHigh,
                                content = MaterialTheme.colorScheme.onSurfaceVariant,
                                mono = true
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            StatusPill(
                                label = ":${pool.port ?: 443}",
                                container = MaterialTheme.colorScheme.surfaceContainerHigh,
                                content = MaterialTheme.colorScheme.onSurfaceVariant,
                                mono = true
                            )
                            IconButton(onClick = {
                                val next = pools - tag
                                viewModel.updateConfig(config.copy(ipPools = next.ifEmpty { null }))
                                viewModel.saveConfig()
                                notice = "已删除 IP 池 $tag"
                            }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "删除",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = { showAddPool = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("添加")
            }

            SectionHeader(
                text = "配置",
                modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
            )
            SettingsCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("导入")
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                try {
                                    val exported = viewModel.exportCurrentConfig()
                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "application/json"
                                        putExtra(Intent.EXTRA_STREAM, exported.uri)
                                        putExtra(Intent.EXTRA_TEXT, exported.fileName)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(
                                        Intent.createChooser(shareIntent, "导出")
                                    )
                                } catch (e: Exception) {
                                    notice = "导出失败：${e.message}"
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("导出")
                    }
                }
                if (logFilesLine.isNotBlank()) {
                    Text(
                        text = logFilesLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (showAddPool) {
        AddPoolDialog(
            onDismiss = { showAddPool = false },
            onConfirm = { tag, ips, port ->
                val cur = config.ipPools ?: emptyMap()
                val next = cur + (tag to IPPool(ips = ips, port = port))
                viewModel.updateConfig(config.copy(ipPools = next))
                viewModel.saveConfig()
                showAddPool = false
                notice = "已保存 IP 池 $tag"
            }
        )
    }
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column { content() }
    }
}

@Composable
private fun CardDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 72.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    trailing: @Composable () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.padding(10.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        trailing()
    }
}

@Composable
private fun StatusPill(
    label: String,
    container: Color,
    content: Color,
    icon: ImageVector? = null,
    mono: Boolean = false
) {
    Surface(shape = CircleShape, color = container) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = content
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = content,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun OptionChips(
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    mono: Boolean = false
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { option ->
            FilterChip(
                selected = selected == option,
                onClick = { onSelect(option) },
                label = {
                    Text(
                        option,
                        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default
                    )
                }
            )
        }
    }
}

@Composable
private fun AddPoolDialog(
    onDismiss: () -> Unit,
    onConfirm: (tag: String, ips: List<String>, port: Int) -> Unit
) {
    var tag by remember { mutableStateOf("") }
    var ips by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("443") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("IP 池") },
        text = {
            Column {
                OutlinedTextField(
                    value = tag,
                    onValueChange = { tag = it },
                    label = { Text("标签") },
                    singleLine = true,
                    placeholder = { Text("cloudflare") }
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = ips,
                    onValueChange = { ips = it },
                    label = { Text("IP / 域名（逗号分隔）") },
                    placeholder = { Text("1.1.1.1, 104.17.0.1, cdn.example.com") }
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit) },
                    label = { Text("探测端口") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = tag.isNotBlank() && ips.isNotBlank(),
                onClick = {
                    val parsedPort = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
                    val items = ips.split(',', ';', '，')
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                    onConfirm(tag.trim(), items, parsedPort)
                }
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
