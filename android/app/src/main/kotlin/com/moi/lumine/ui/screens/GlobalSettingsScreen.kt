package com.moi.lumine.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import com.moi.lumine.model.desyncOf
import com.moi.lumine.model.egressOf
import com.moi.lumine.model.encodeEgressDesync
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import com.moi.lumine.ui.components.CollapsibleSection
import com.moi.lumine.ui.components.LumineSegmentedControl
import com.moi.lumine.ui.theme.StatusBadContent
import com.moi.lumine.ui.theme.StatusBadFill
import com.moi.lumine.ui.theme.StatusOkContent
import com.moi.lumine.ui.theme.StatusOkFill
import com.moi.lumine.ui.theme.StatusWarnContent
import com.moi.lumine.ui.theme.StatusWarnFill
import com.moi.lumine.ui.theme.ThemeMode
import com.moi.lumine.ui.theme.ThemePrefs
import com.moi.lumine.ui.theme.ThemeSettings
import com.moi.lumine.ui.theme.isDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobile.Mobile

private val THEME_OPTIONS = listOf(
    ThemeMode.System.id to "跟随系统",
    ThemeMode.Light.id to "浅色",
    ThemeMode.Dark.id to "深色"
)

private val DEFAULT_EGRESS_OPTIONS = listOf(
    "" to "智能学习",
    "direct" to "直连",
    "nat64" to "NAT64",
    "warp" to "WARP"
)

private val DEFAULT_DNS_OPTIONS = listOf(
    "prefer_ipv4" to "IPv4 优先",
    "prefer_ipv6" to "IPv6 优先",
    "ipv4_only" to "仅 IPv4",
    "ipv6_only" to "仅 IPv6"
)

private val LOG_LEVELS = listOf("DEBUG", "INFO", "WARN", "ERROR").map { it to it }

// The engine's own default when default_policy.sniff_override is absent.
private const val DEFAULT_SNIFF = "policy_exists"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalSettingsScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val config by viewModel.currentConfig.collectAsState()
    val theme by ThemePrefs.settings.collectAsState()
    val systemDark = isSystemInDarkTheme()

    var warpState by remember { mutableStateOf("off") }
    var batteryExempt by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (isActive) {
            warpState = runCatching { Mobile.warpRouteStatus() }.getOrDefault("off")
            batteryExempt = isIgnoringBatteryOptimizations(context)
            delay(1000L)
        }
    }

    var textEditRequest by remember { mutableStateOf<TextEditRequest?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("系统设置") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { innerPadding ->
        SettingsContent(
            config = config,
            theme = theme,
            darkActive = theme.isDark(systemDark),
            materialYouAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
            warpState = warpState,
            batteryExempt = batteryExempt,
            // Every change is applied at once: the config is saved and the
            // running core hot-reloads it; appearance updates the theme
            // singleton, which recomposes the whole app.
            onConfigChange = { updated ->
                viewModel.updateConfig(updated)
                viewModel.saveConfig()
            },
            onThemeChange = { updated -> ThemePrefs.update { updated } },
            onRetryWarp = { runCatching { Mobile.retryWarpRoute() } },
            onOpenLearnMonitor = { navController.navigate(Screen.LearnMonitor.route) },
            onClearLearned = { confirmClear = true },
            onBatteryKeepAlive = { requestBatteryKeepAlive(context, batteryExempt) },
            onEdit = { textEditRequest = it },
            modifier = Modifier
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        )
    }

    textEditRequest?.let { request ->
        TextEditDialog(
            request = request,
            onDismiss = { textEditRequest = null },
            onConfirm = { value ->
                request.onConfirm(value)
                textEditRequest = null
            }
        )
    }

    if (confirmClear) {
        AlertDialog(
            shape = MaterialTheme.shapes.extraLarge,
            onDismissRequest = { confirmClear = false },
            title = { Text("清空学习记录") },
            text = { Text("已学习的出口将被清空。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        val cleared = withContext(Dispatchers.IO) {
                            runCatching {
                                // The learned table lives in the service's working
                                // directory; point the core at it even when the
                                // proxy is stopped.
                                Mobile.setWorkingDir(context.filesDir.absolutePath)
                                Mobile.clearLearnedEntries()
                            }.getOrNull()
                        }
                        snackbar.showSnackbar(
                            if (cleared == null) "清空失败" else "已清空 $cleared 条"
                        )
                    }
                }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text("取消")
                }
            }
        )
    }
}

/**
 * The settings body without navigation, persistence or polling, so the
 * screenshot tests can render every state. Cards are zero-shadow
 * `surfaceContainer` on the page; inner tracks sit one rung higher.
 */
@Composable
internal fun SettingsContent(
    config: LumineConfig,
    theme: ThemeSettings,
    darkActive: Boolean,
    materialYouAvailable: Boolean,
    warpState: String,
    batteryExempt: Boolean,
    onConfigChange: (LumineConfig) -> Unit,
    onThemeChange: (ThemeSettings) -> Unit,
    onRetryWarp: () -> Unit,
    onOpenLearnMonitor: () -> Unit,
    onClearLearned: () -> Unit,
    onBatteryKeepAlive: () -> Unit,
    onEdit: (TextEditRequest) -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    advancedInitiallyExpanded: Boolean = false
) {
    val defaults = config.defaultPolicy
    val defaultEgress = egressOf(defaults.mode, defaults.nat64)
    val defaultDesync = desyncOf(defaults.mode).ifEmpty { "tls-rf" }
    fun editDefaults(transform: (Policy) -> Policy) {
        onConfigChange(config.copy(defaultPolicy = transform(defaults)))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                CardTitle("外观")
                LumineSegmentedControl(
                    options = THEME_OPTIONS,
                    selected = theme.mode.id,
                    onSelect = { id -> onThemeChange(theme.copy(mode = ThemeMode.of(id))) }
                )
                SettingRow(icon = Icons.Default.Palette, title = "Material You") {
                    Switch(
                        checked = theme.dynamicColor && materialYouAvailable,
                        onCheckedChange = { onThemeChange(theme.copy(dynamicColor = it)) },
                        enabled = materialYouAvailable
                    )
                }
                SettingRow(icon = Icons.Default.DarkMode, title = "AMOLED 纯黑", enabled = darkActive) {
                    Switch(
                        checked = theme.amoled,
                        onCheckedChange = { onThemeChange(theme.copy(amoled = it)) },
                        enabled = darkActive
                    )
                }
            }
        }

        SettingsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                CardTitle("流量与全局开关")
                SectionCaption("嗅探覆盖")
                OptionChips(
                    options = SNIFF_OPTIONS,
                    selected = defaults.sniffOverride?.takeIf { it.isNotBlank() } ?: DEFAULT_SNIFF,
                    onSelect = { id -> editDefaults { it.copy(sniffOverride = id) } },
                    mono = false
                )
                SettingRow(icon = Icons.Default.Security, title = "阻断 UDP 443") {
                    Switch(
                        checked = config.blockUdp443,
                        onCheckedChange = { onConfigChange(config.copy(blockUdp443 = it)) }
                    )
                }
                WarpRow(
                    enabled = config.warpOn,
                    state = warpState,
                    onToggle = { on ->
                        // A default exit of WARP cannot survive WARP being
                        // switched off: every new flow would fail at once.
                        if (!on && defaultEgress == "warp") {
                            val (mode, nat64) = encodeEgressDesync("", defaultDesync)
                            onConfigChange(
                                config.copy(
                                    warpEnabled = false,
                                    defaultPolicy = defaults.copy(mode = mode, nat64 = nat64)
                                )
                            )
                        } else {
                            onConfigChange(config.copy(warpEnabled = if (on) null else false))
                        }
                    },
                    onRetry = onRetryWarp
                )
            }
        }

        SettingsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                CardTitle("默认策略基线")
                SectionCaption("出口")
                OptionChips(
                    options = DEFAULT_EGRESS_OPTIONS,
                    selected = defaultEgress,
                    onSelect = { id ->
                        val (mode, nat64) = encodeEgressDesync(id, defaultDesync)
                        editDefaults { it.copy(mode = mode, nat64 = nat64) }
                    },
                    optionEnabled = { id -> id != "warp" || config.warpOn },
                    mono = false
                )
                SectionCaption("解析")
                OptionChips(
                    options = DEFAULT_DNS_OPTIONS,
                    selected = defaults.dnsMode?.takeIf { it.isNotBlank() } ?: "prefer_ipv4",
                    onSelect = { id -> editDefaults { it.copy(dnsMode = id) } },
                    mono = false
                )
                CollapsibleSection(
                    title = "高级默认参数",
                    initiallyExpanded = advancedInitiallyExpanded
                ) {
                    ValueRow(label = "连接超时", value = defaults.connectTimeout) {
                        onEdit(
                            TextEditRequest(
                                title = "连接超时",
                                initial = defaults.connectTimeout ?: "",
                                hint = "例如 10s",
                                duration = DurationRule.Positive,
                                onConfirm = { raw ->
                                    val typed = raw.trim()
                                    editDefaults { it.copy(connectTimeout = typed.ifEmpty { null }) }
                                }
                            )
                        )
                    }
                    ValueRow(label = "尝试次数", value = defaults.attempts?.toString()) {
                        onEdit(
                            TextEditRequest(
                                title = "尝试次数",
                                initial = defaults.attempts?.toString() ?: "",
                                hint = "正整数",
                                numeric = true,
                                onConfirm = { raw ->
                                    val parsed = raw.toIntOrNull()?.takeIf { it > 0 }
                                    editDefaults { it.copy(attempts = parsed) }
                                }
                            )
                        )
                    }
                }
            }
        }

        SettingsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                CardTitle("学习与诊断")
                SettingRow(
                    icon = Icons.Default.Visibility,
                    title = "连接追踪与学习监视",
                    onClick = onOpenLearnMonitor
                ) {
                    Icon(
                        Icons.Default.KeyboardArrowRight,
                        contentDescription = "打开",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                SettingRow(
                    icon = Icons.Default.DeleteSweep,
                    title = "清空学习记录",
                    onClick = onClearLearned
                ) {}
                SectionCaption("日志级别")
                OptionChips(
                    options = LOG_LEVELS,
                    selected = config.logLevel,
                    onSelect = { level -> onConfigChange(config.copy(logLevel = level)) }
                )
                SettingRow(icon = Icons.Default.BatteryChargingFull, title = "后台保活") {
                    Switch(checked = batteryExempt, onCheckedChange = { onBatteryKeepAlive() })
                }
            }
        }
    }
}

@Composable
private fun CardTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(bottom = 8.dp)
    )
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit
) {
    val dim = if (enabled) 1f else 0.38f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.padding(10.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = dim)
            )
        }
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = dim),
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        trailing()
    }
}

/**
 * WARP master switch with the live probe result and a manual retry. The
 * retry appears only once the route has failed; the switch itself turns the
 * tunnel off (and the core stops it) or on again at once.
 */
@Composable
private fun WarpRow(
    enabled: Boolean,
    state: String,
    onToggle: (Boolean) -> Unit,
    onRetry: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Icon(
                imageVector = Icons.Default.Cloud,
                contentDescription = null,
                modifier = Modifier.padding(10.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "WARP",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                modifier = Modifier.padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                WarpStatusPill(enabled = enabled, state = state)
                if (enabled && state == "failed") {
                    TextButton(onClick = onRetry) { Text("重试") }
                }
            }
        }
        Switch(checked = enabled, onCheckedChange = onToggle)
    }
}

@Composable
private fun WarpStatusPill(enabled: Boolean, state: String) {
    val scheme = MaterialTheme.colorScheme
    val (label, container, content) = when {
        !enabled -> Triple("已关闭", scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
        state == "on" -> Triple("可用", StatusOkFill, StatusOkContent)
        state == "starting" -> Triple("探测中", StatusWarnFill, StatusWarnContent)
        state == "failed" -> Triple("不可用", StatusBadFill, StatusBadContent)
        else -> Triple("未运行", scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = container,
        modifier = Modifier.clip(MaterialTheme.shapes.small)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = content,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean =
    runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

/**
 * Background keep-alive is the battery-optimization exemption: off asks the
 * system for it, on opens the system list so it can be revoked.
 */
private fun requestBatteryKeepAlive(context: Context, exempt: Boolean) {
    val request = if (exempt) {
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    } else {
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
    }
    request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(request) }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
