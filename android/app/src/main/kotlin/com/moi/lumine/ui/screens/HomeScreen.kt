package com.moi.lumine.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Help
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.theme.StatusBadContent
import com.moi.lumine.ui.theme.StatusBadFill
import com.moi.lumine.ui.theme.StatusOkContent
import com.moi.lumine.ui.theme.StatusOkFill
import com.moi.lumine.ui.theme.StatusWarnContent
import com.moi.lumine.ui.theme.StatusWarnFill
import com.moi.lumine.ui.Screen
import com.moi.lumine.network.NetworkMonitor
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun HomeScreen(
    navController: NavController,
    viewModel: ConfigViewModel,
    onToggle: () -> Unit
) {
    val isConnected by viewModel.isVpnActive.collectAsState()
    val vpnStatus by viewModel.vpnStatus.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val msg = viewModel.importConfigUri(uri) ?: "配置导入成功"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    var pendingExportUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val src = pendingExportUri
        pendingExportUri = null
        if (uri != null && src != null) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openInputStream(src)?.use { input ->
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            input.copyTo(out)
                        }
                    }
                    true
                }.getOrDefault(false)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(context, if (ok) "配置已保存" else "保存失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Lumine",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = {
                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                }) {
                    Icon(Icons.Default.Download, contentDescription = "导入配置")
                }
                IconButton(onClick = {
                    scope.launch {
                        try {
                            val exported = viewModel.exportCurrentConfig()
                            pendingExportUri = exported.uri
                            exportLauncher.launch(exported.fileName)
                        } catch (e: Exception) {
                            Toast.makeText(context, "导出失败：${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }) {
                    Icon(Icons.Default.Save, contentDescription = "保存配置到文件")
                }
            }
        }

        item {
            StatusCard(
                isConnected = isConnected,
                statusMessage = vpnStatus.message,
                isBusy = vpnStatus.phase == "authorizing" || vpnStatus.phase == "starting" || vpnStatus.phase == "stopping"
            ) {
                if (!isConnected) requestNotificationPermissionIfNeeded()
                onToggle()
            }
        }

        item {
            SessionBadges(active = isConnected)
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MenuCard(Icons.Default.Tune, "分流规则", Modifier.weight(1f)) {
                        navController.navigate(Screen.Rules.route)
                    }
                    MenuCard(Icons.Default.PhoneAndroid, "分应用路由", Modifier.weight(1f)) {
                        navController.navigate(Screen.AppRouting.route)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MenuCard(Icons.Default.Dns, "DNS 设置", Modifier.weight(1f)) {
                        navController.navigate(Screen.Dns.route)
                    }
                    MenuCard(Icons.Default.Language, "NAT64 设置", Modifier.weight(1f)) {
                        navController.navigate(Screen.Nat64.route)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MenuCard(Icons.AutoMirrored.Filled.Assignment, "实时日志", Modifier.weight(1f)) {
                        navController.navigate(Screen.Logs.route)
                    }
                    MenuCard(Icons.Default.Settings, "系统设置", Modifier.weight(1f)) {
                        navController.navigate(Screen.Settings.route)
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionBadges(active: Boolean) {
    val networkStatus by NetworkMonitor.status.collectAsState()
    var down by remember { mutableStateOf("0 B/s") }
    var up by remember { mutableStateOf("0 B/s") }
    var tcp by remember { mutableStateOf("0") }
    var udp by remember { mutableStateOf("0") }
    var warpState by remember { mutableStateOf("off") }
    // Realtime badges: rates are derived from cumulative-counter
    // deltas between polls; TCP/UDP show live connection counts.
    var prevDown by remember { mutableStateOf<Long?>(null) }
    var prevUp by remember { mutableStateOf<Long?>(null) }
    var prevAtMs by remember { mutableStateOf(0L) }
    LaunchedEffect(active) {
        prevDown = null; prevUp = null; prevAtMs = 0L
        while (isActive) {
            warpState = runCatching { mobile.Mobile.warpRouteStatus() }.getOrDefault("off")
            if (active) {
                runCatching {
                    val json = JSONObject(mobile.Mobile.getStats())
                    val nowMs = System.currentTimeMillis()
                    val curDown = json.optLong("down", 0L)
                    val curUp = json.optLong("up", 0L)
                    val dtMs = nowMs - prevAtMs
                    down = rateText(prevDown, curDown, dtMs)
                    up = rateText(prevUp, curUp, dtMs)
                    prevDown = curDown; prevUp = curUp; prevAtMs = nowMs
                    tcp = json.optLong("tcp_active", json.optLong("tcp_conns", 0L)).toString()
                    udp = json.optLong("udp_active", json.optLong("udp_conns", 0L)).toString()
                }
            } else {
                down = "0 B/s"; up = "0 B/s"; tcp = "0"; udp = "0"
                prevDown = null; prevUp = null; prevAtMs = 0L
            }
            delay(1000L)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Traffic badges scroll on very narrow screens; the IPv6 and
        // WARP capsules stay pinned to the right edge.
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatBadge(icon = Icons.Default.PlayArrow, iconRotation = 90f, value = down)
            StatBadge(icon = Icons.Default.PlayArrow, iconRotation = -90f, value = up)
            StatBadge(label = "TCP", value = tcp)
            StatBadge(label = "UDP", value = udp)
        }
        Ipv6Badge(networkStatus.ipv6Available)
        WarpBadge(warpState)
    }
}

@Composable
private fun WarpBadge(state: String) {
    val scheme = MaterialTheme.colorScheme
    val (container, fg) = when (state) {
        "on" -> StatusOkFill to StatusOkContent
        "starting" -> StatusWarnFill to StatusWarnContent
        "failed" -> StatusBadFill to StatusBadContent
        else -> scheme.surfaceContainerLow to scheme.onSurfaceVariant
    }
    Surface(
        shape = CircleShape,
        color = container,
        modifier = if (state == "failed") {
            Modifier.clip(CircleShape).clickable { runCatching { mobile.Mobile.retryWarpRoute() } }
        } else {
            Modifier
        }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Cloud,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = fg
            )
            Text(
                text = "WARP",
                style = MaterialTheme.typography.labelMedium,
                color = fg
            )
        }
    }
}

@Composable
private fun StatBadge(
    value: String,
    icon: ImageVector? = null,
    iconRotation: Float = 0f,
    label: String? = null,
    highlighted: Boolean = false
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = if (highlighted) scheme.tertiaryContainer else scheme.surfaceContainerLow
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp).rotate(iconRotation),
                    tint = if (highlighted) scheme.onTertiaryContainer else scheme.onSurfaceVariant
                )
            }
            if (label != null) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (highlighted) scheme.onTertiaryContainer.copy(alpha = 0.75f)
                        else scheme.onSurfaceVariant
                )
            }
            Text(
                text = value,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge,
                color = if (highlighted) scheme.onTertiaryContainer else scheme.onSurface
            )
        }
    }
}

@Composable
private fun Ipv6Badge(available: Boolean?) {
    val scheme = MaterialTheme.colorScheme
    val (container, fg, iconVec) = when (available) {
        true -> Triple(StatusOkFill, StatusOkContent, Icons.Default.CheckCircle)
        false -> Triple(StatusBadFill, StatusBadContent, Icons.Default.Warning)
        null -> Triple(scheme.surfaceContainerLow, scheme.onSurfaceVariant, Icons.Default.Help)
    }
    Surface(shape = CircleShape, color = container) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = iconVec,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = fg
            )
            Text(
                text = "IPv6",
                style = MaterialTheme.typography.labelMedium,
                color = fg
            )
        }
    }
}

private fun rateText(prev: Long?, cur: Long, dtMs: Long): String {
    if (prev == null || dtMs <= 0L || cur < prev) return "0 B/s"
    return formatBytes((cur - prev) * 1000L / dtMs) + "/s"
}

private fun formatBytes(homeBytes: Long): String {
    if (homeBytes < 0) return "-"
    if (homeBytes < 1024L) return "$homeBytes B"
    if (homeBytes < 1024L * 1024L) return String.format("%.1f KB", homeBytes / 1024f)
    return String.format("%.2f MB", homeBytes / (1024f * 1024f))
}

@Composable
fun StatusCard(isConnected: Boolean, statusMessage: String, isBusy: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val isActive = isConnected || isBusy

    val containerColor by animateColorAsState(
        targetValue = if (isActive) scheme.primaryContainer else scheme.surfaceContainerHigh,
        animationSpec = tween(durationMillis = 320),
        label = "status_container"
    )
    val contentColor by animateColorAsState(
        targetValue = if (isActive) scheme.onPrimaryContainer else scheme.onSurface,
        animationSpec = tween(durationMillis = 220),
        label = "status_content"
    )

    val title = when {
        isBusy && isConnected -> "断开中"
        isBusy -> "连接中"
        isConnected -> "已连接"
        else -> "未连接"
    }
    val summary = statusMessage

    val infiniteTransition = rememberInfiniteTransition(label = "card_shimmer")
    val shimmerProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "card_shimmer_progress"
    )
    val shimmerColor = contentColor.copy(alpha = 0.14f)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraLarge)
            .clickable(onClick = onClick)
            .drawWithContent {
                drawContent()
                if (isBusy) {
                    val bandWidth = size.width * 0.4f
                    val startX = -bandWidth + shimmerProgress * (size.width + bandWidth)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, shimmerColor, Color.Transparent),
                            startX = startX,
                            endX = startX + bandWidth
                        ),
                        size = size
                    )
                }
            },
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    modifier = Modifier.size(52.dp),
                    shape = CircleShape,
                    color = contentColor.copy(alpha = 0.12f)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.PowerSettingsNew,
                            contentDescription = null,
                            modifier = Modifier.size(26.dp),
                            tint = contentColor
                        )
                    }
                }
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    AnimatedContent(
                        targetState = title,
                        transitionSpec = { statusContentTransform() },
                        label = "status_title"
                    ) { text ->
                        Text(
                            text = text,
                            style = MaterialTheme.typography.titleLarge,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (summary.isNotBlank()) {
                        AnimatedContent(
                            targetState = summary,
                            transitionSpec = { statusContentTransform() },
                            label = "status_summary"
                        ) { text ->
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = contentColor.copy(alpha = 0.78f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = isConnected,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = scheme.onPrimaryContainer,
                        checkedTrackColor = scheme.primary,
                        uncheckedThumbColor = scheme.outline,
                        uncheckedTrackColor = scheme.surfaceContainerHighest,
                        uncheckedBorderColor = scheme.outline
                    )
                )
            }
        }
    }
}

@Composable
private fun MenuCard(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.clip(MaterialTheme.shapes.extraLarge).clickable { onClick() },
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun statusContentTransform(): ContentTransform {
    val duration = 260
    return (fadeIn(animationSpec = tween(durationMillis = duration)) +
        slideInVertically(animationSpec = tween(durationMillis = duration)) { it / 3 }) togetherWith
        (fadeOut(animationSpec = tween(durationMillis = duration)) +
            slideOutVertically(animationSpec = tween(durationMillis = duration)) { -it / 4 })
}

