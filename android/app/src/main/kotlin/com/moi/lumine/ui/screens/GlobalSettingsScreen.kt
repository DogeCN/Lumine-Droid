package com.moi.lumine.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalSettingsScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val config by viewModel.currentConfig.collectAsState()
    var logLevel by remember(config.logLevel) { mutableStateOf(config.logLevel) }
    var showLicenses by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey += 1
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(config.logLevel) { logLevel = config.logLevel }

    val batteryExempt = remember(refreshKey) {
        val manager = context.getSystemService(PowerManager::class.java)
        manager?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val notificationsEnabled = remember(refreshKey) {
        androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
    val accessibilityEnabled = remember(refreshKey) { isLumineAccessibilityEnabled(context) }
    val versionName = remember {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "未知"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    androidx.compose.material3.IconButton(onClick = { navController.popBackStack() }) {
                        androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SettingsSection(title = "日志级别", subtitle = "更改会通过配置事务应用到运行中的核心") {
                listOf("DEBUG", "INFO", "WARN", "ERROR").forEach { level ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = logLevel == level, onClick = { logLevel = level })
                        Text(level, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                OutlinedButton(
                    onClick = {
                        viewModel.updateConfig(config.copy(logLevel = logLevel))
                        viewModel.saveConfig()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("应用日志级别") }
            }

            SettingsSection(title = "后台运行", subtitle = "系统权限状态") {
                StatusRow("电池优化豁免", if (batteryExempt) "已允许" else "受系统管理")
                StatusRow("通知", if (notificationsEnabled) "已允许" else "已关闭")
                StatusRow("无障碍保活服务", if (accessibilityEnabled) "已开启" else "未开启")
                Text("可选，用于后台服务恢复", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(
                    onClick = { openSystemSettings(context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("电池设置") }
                OutlinedButton(
                    onClick = { openSystemSettings(context, Settings.ACTION_APP_NOTIFICATION_SETTINGS, "android.provider.extra.APP_PACKAGE") },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("通知设置") }
                OutlinedButton(
                    onClick = { openSystemSettings(context, Settings.ACTION_ACCESSIBILITY_SETTINGS) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("管理无障碍权限") }
            }

            SettingsSection(title = "关于", subtitle = "Lumine · $versionName") {
                Text("原生 Android VPN 客户端", color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { showLicenses = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("版本与开源许可")
                }
            }
        }
    }

    if (showLicenses) {
        AlertDialog(
            onDismissRequest = { showLicenses = false },
            title = { Text("版本与开源许可") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Lumine $versionName", style = MaterialTheme.typography.titleMedium)
                    Text("本项目依据 GNU Affero General Public License v3.0（AGPL-3.0）发布。")
                    Text("第三方组件及版权归属详见随源码提供的 NOTICE 文件。")
                    Text("软件按“现状”提供，不附带任何明示或默示保证。")
                }
            },
            confirmButton = { TextButton(onClick = { showLicenses = false }) { Text("关闭") } }
        )
    }
}

@Composable
private fun SettingsSection(title: String, subtitle: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            content()
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

private fun isLumineAccessibilityEnabled(context: android.content.Context): Boolean {
    val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?: return false
    val expected = "${context.packageName}/com.moi.lumine.keepalive.KeepAliveAccessibilityService"
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}

private fun openSystemSettings(context: android.content.Context, action: String, packageExtra: String? = null) {
    val intent = when (action) {
        Settings.ACTION_APP_NOTIFICATION_SETTINGS ->
            Intent(action).putExtra(packageExtra ?: "android.provider.extra.APP_PACKAGE", context.packageName)
        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS ->
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
        else -> Intent(action)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
