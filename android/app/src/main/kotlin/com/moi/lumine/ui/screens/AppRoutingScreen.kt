package com.moi.lumine.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.navigation.NavController
import com.moi.lumine.VpnController
import com.moi.lumine.repository.AppRoutingMode
import com.moi.lumine.repository.ConfigRepository
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.RadioOptionRow
import com.moi.lumine.ui.components.SectionHeader
import kotlinx.coroutines.launch

private data class RoutingAppInfo(val label: String, val packageName: String)
private enum class AppEgress(val label: String) { PROXY("代理"), WARP("WARP"), DIRECT("直连") }

private fun loadLaunchableApps(context: Context): List<RoutingAppInfo> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return runCatching {
        pm.queryIntentActivities(intent, 0).orEmpty()
            .mapNotNull { result ->
                val pkg = result.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                RoutingAppInfo(result.loadLabel(pm).toString().ifBlank { pkg }, pkg)
            }
            .distinctBy { it.packageName }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }.getOrDefault(emptyList())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoutingScreen(navController: NavController, viewModel: ConfigViewModel, embedded: Boolean = false) {
    val context = LocalContext.current
    val repository = remember { ConfigRepository(context) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var mode by remember { mutableStateOf(repository.getAppRoutingMode()) }
    var checked by remember { mutableStateOf(repository.getAppRoutingPackages()) }
    var warpChecked by remember { mutableStateOf(repository.getWarpRoutingPackages()) }
    var query by remember { mutableStateOf("") }
    var manualInput by remember { mutableStateOf("") }
    var showManualEntry by remember { mutableStateOf(false) }
    val appList = remember(context) { loadLaunchableApps(context) }
    val keyword = query.trim()
    val filtered = remember(appList, keyword) {
        if (keyword.isEmpty()) appList else appList.filter {
            it.label.contains(keyword, ignoreCase = true) || it.packageName.contains(keyword, ignoreCase = true)
        }
    }
    val manualApps = remember(checked, warpChecked, appList, keyword) {
        (checked + warpChecked).asSequence()
            .filter { pkg -> appList.none { it.packageName == pkg } }
            .filter { keyword.isEmpty() || it.contains(keyword, ignoreCase = true) }
            .map { RoutingAppInfo(it, it) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.packageName })
            .toList()
    }

    fun applySystemRoutes() {
        val state = VpnController.state.value
        if (state.tunnelActive) {
            VpnController.requestTunnelRebuild(context, state.activeConfig ?: repository.getSelectedConfigName())
        }
    }

    fun saveRouting(
        nextMode: AppRoutingMode = mode,
        nextChecked: Set<String> = checked,
        nextWarp: Set<String> = warpChecked
    ) {
        val reconnectRequired = VpnController.state.value.tunnelActive
        val modeChanged = nextMode != mode
        if (!repository.updateAppRouting(nextMode, nextChecked, nextWarp)) {
            scope.launch { snackbarHostState.showSnackbar("保存失败，请重试") }
            return
        }
        mode = nextMode
        checked = nextChecked
        warpChecked = nextWarp
        applySystemRoutes()
        val messages = buildList {
            if (modeChanged) {
                add(when (nextMode) {
                    AppRoutingMode.ALL -> "已切换：默认代理全部应用，WARP 指定项除外"
                    AppRoutingMode.WHITELIST -> "已切换：默认直连，仅代理所选应用，WARP 指定项除外"
                    AppRoutingMode.BYPASS -> "已切换：默认代理，所选应用直连，WARP 指定项除外"
                })
            }
            if (reconnectRequired) add("重启连接后生效")
        }
        if (messages.isNotEmpty()) scope.launch { snackbarHostState.showSnackbar(messages.joinToString(" · ")) }
    }

    fun setEgress(packageName: String, egress: AppEgress) {
        var nextChecked = checked - packageName
        var nextWarp = warpChecked - packageName
        when (egress) {
            AppEgress.WARP -> nextWarp = nextWarp + packageName
            AppEgress.PROXY -> {
                nextWarp = nextWarp - packageName
                if (mode == AppRoutingMode.WHITELIST) nextChecked = nextChecked + packageName
            }
            AppEgress.DIRECT -> {
                nextWarp = nextWarp - packageName
                nextChecked = when (mode) {
                    AppRoutingMode.WHITELIST -> nextChecked - packageName
                    AppRoutingMode.BYPASS -> nextChecked + packageName
                    AppRoutingMode.ALL -> nextChecked
                }
            }
        }
        saveRouting(nextChecked = nextChecked, nextWarp = nextWarp)
    }

    fun addManualPackages() {
        val packages = manualInput.split(Regex("[\\s,;，；]+"))
            .map(String::trim).filter(String::isNotBlank).toSet()
        if (packages.isNotEmpty()) {
            saveRouting(nextChecked = checked + packages)
            manualInput = ""
            showManualEntry = false
        }
    }

    val routeChoices = if (mode == AppRoutingMode.ALL) listOf(AppEgress.PROXY, AppEgress.WARP) else AppEgress.entries
    val knownPackages = (appList.map { it.packageName } + checked + warpChecked).toSet()
    val proxyCount = when (mode) {
        AppRoutingMode.ALL -> (knownPackages - warpChecked).size
        AppRoutingMode.WHITELIST -> (checked - warpChecked).size
        AppRoutingMode.BYPASS -> (knownPackages - checked - warpChecked).size
    }
    val defaultEgress = if (mode == AppRoutingMode.WHITELIST) "默认直连" else "默认代理"
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = { if (!embedded) TopAppBar(title = { Text("分应用") }) }
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 16.dp)
        ) {
            SectionHeader("分流模式", Modifier.padding(top = 8.dp, bottom = 4.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(Modifier.padding(vertical = 4.dp)) {
                    RadioOptionRow("代理全部应用", mode == AppRoutingMode.ALL, { saveRouting(nextMode = AppRoutingMode.ALL) })
                    RadioOptionRow("仅代理所选应用", mode == AppRoutingMode.WHITELIST, { saveRouting(nextMode = AppRoutingMode.WHITELIST) })
                    RadioOptionRow("绕过所选应用", mode == AppRoutingMode.BYPASS, { saveRouting(nextMode = AppRoutingMode.BYPASS) })
                }
            }
            Text(
                "$defaultEgress · 已选代理 $proxyCount · WARP ${warpChecked.size}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, top = 8.dp)
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.weight(1f).padding(top = 8.dp, bottom = 4.dp),
                    label = { Text("搜索应用") },
                    singleLine = true
                )
                IconButton(
                    onClick = { showManualEntry = !showManualEntry },
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = if (showManualEntry) "关闭手动添加" else "手动添加包名")
                }
            }
            if (showManualEntry) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("应用包名") },
                        placeholder = { Text("支持空格、逗号或分号分隔") },
                        singleLine = true
                    )
                    TextButton(onClick = { addManualPackages() }, enabled = manualInput.isNotBlank()) { Text("添加") }
                    TextButton(onClick = { showManualEntry = false; manualInput = "" }) { Text("取消") }
                }
            }
            Text(
                "选择每个应用的实际出口",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp)
            )
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (manualApps.isNotEmpty()) {
                    item { Text("手动添加", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp)) }
                    items(manualApps, key = { "manual:${it.packageName}" }) { app ->
                        val current = currentEgress(mode, app.packageName, checked, warpChecked)
                        AppEgressRow(app, current, routeChoices) { setEgress(app.packageName, it) }
                    }
                }
                items(filtered, key = { it.packageName }) { app ->
                    val current = currentEgress(mode, app.packageName, checked, warpChecked)
                    AppEgressRow(app, current, routeChoices) { setEgress(app.packageName, it) }
                }
            }
        }
    }
}

private fun currentEgress(mode: AppRoutingMode, packageName: String, checked: Set<String>, warpChecked: Set<String>): AppEgress = when {
    packageName in warpChecked -> AppEgress.WARP
    mode == AppRoutingMode.ALL -> AppEgress.PROXY
    mode == AppRoutingMode.WHITELIST && packageName in checked -> AppEgress.PROXY
    mode == AppRoutingMode.WHITELIST -> AppEgress.DIRECT
    mode == AppRoutingMode.BYPASS && packageName in checked -> AppEgress.DIRECT
    else -> AppEgress.PROXY
}

@Composable
private fun AppEgressRow(app: RoutingAppInfo, current: AppEgress, choices: List<AppEgress>, onSelect: (AppEgress) -> Unit) {
    val context = LocalContext.current
    val appIcon = remember(app.packageName) {
        runCatching {
            val drawable = context.packageManager.getApplicationIcon(app.packageName)
            if (drawable is BitmapDrawable) drawable.bitmap.asImageBitmap() else drawable.toBitmap().asImageBitmap()
        }.getOrNull()
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
            appIcon?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.size(32.dp)) }
        }
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(app.packageName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            choices.forEach { choice ->
                Surface(
                    modifier = Modifier.clickable { onSelect(choice) },
                    shape = RoundedCornerShape(50),
                    color = if (current == choice) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        choice.label,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (current == choice) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
