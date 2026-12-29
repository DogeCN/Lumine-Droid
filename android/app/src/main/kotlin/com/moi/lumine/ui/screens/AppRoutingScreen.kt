package com.moi.lumine.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.navigation.NavController
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.RadioOptionRow
import com.moi.lumine.ui.components.SectionHeader

private data class RoutingAppInfo(val label: String, val packageName: String)

private enum class AppExitState { DIRECT, FOLLOW, WARP }

/**
 * One storage model for all three routing modes: a package is either in
 * the WARP set (forced WARP exit), in the mode list (meaning depends on
 * mode: whitelist = in-tunnel, bypass/all = direct), or in neither.
 * The UI presents exactly one tri-state per app derived from that.
 */
private fun exitStateOf(
    pkg: String,
    listed: Set<String>,
    warp: Set<String>
): AppExitState = when {
    pkg in warp -> AppExitState.WARP
    pkg in listed -> AppExitState.DIRECT
    else -> AppExitState.FOLLOW
}

private fun applyExitState(
    pkg: String,
    state: AppExitState,
    listed: Set<String>,
    warp: Set<String>
): Pair<Set<String>, Set<String>> {
    val nextWarp = if (state == AppExitState.WARP) warp + pkg else warp - pkg
    val nextListed = when (state) {
        AppExitState.DIRECT -> listed + pkg
        else -> listed - pkg
    }
    return nextListed to nextWarp
}

private fun loadLaunchableApps(context: Context): List<RoutingAppInfo> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val selfPackage = context.packageName
    return runCatching {
        pm.queryIntentActivities(intent, 0).orEmpty()
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == selfPackage) return@mapNotNull null
                val label = info.loadLabel(pm).toString().takeIf { it.isNotBlank() } ?: pkg
                RoutingAppInfo(label = label, packageName = pkg)
            }
            .distinctBy { it.packageName }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }.getOrDefault(emptyList())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoutingScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val config by viewModel.currentConfig.collectAsState()

    var listed by remember { mutableStateOf(config.appRoutingPackages.toSet()) }
    var warpSet by remember { mutableStateOf(config.warpRoutingPackages.toSet()) }
    LaunchedEffect(config.appRoutingPackages, config.warpRoutingPackages) {
        listed = config.appRoutingPackages.toSet()
        warpSet = config.warpRoutingPackages.toSet()
    }
    var query by remember { mutableStateOf("") }
    var manualInput by remember { mutableStateOf("") }

    val appList = remember(context) { loadLaunchableApps(context) }
    val keyword = query.trim()
    val filtered = remember(appList, keyword) {
        if (keyword.isEmpty()) {
            appList
        } else {
            appList.filter {
                it.label.contains(keyword, ignoreCase = true) ||
                    it.packageName.contains(keyword, ignoreCase = true)
            }
        }
    }
    val manualApps = remember(listed, warpSet, appList, keyword) {
        (listed + warpSet)
            .filter { pkg -> appList.none { it.packageName == pkg } }
            .filter { keyword.isEmpty() || it.contains(keyword, ignoreCase = true) }
            .map { RoutingAppInfo(label = it, packageName = it) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.packageName })
    }

    fun setExitState(pkg: String, state: AppExitState) {
        val (nextListed, nextWarp) = applyExitState(pkg, state, listed, warpSet)
        listed = nextListed
        warpSet = nextWarp
        viewModel.updateConfig(
            config.copy(
                appRoutingPackages = nextListed.toList(),
                warpRoutingPackages = nextWarp.toList()
            )
        )
        viewModel.saveConfig()
    }

    fun addManualPackages() {
        val pkgs = manualInput.split(Regex("[\\s,;，；]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (pkgs.isEmpty()) return
        pkgs.forEach { setExitState(it, AppExitState.FOLLOW) }
        manualInput = ""
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("分应用路由") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            Text(
                text = "逐应用出口：直连 = 不经隧道（修改需重启代理）；WARP = 强制经 WARP 出口且不受分流规则限制（会话内生效，需 Android 10+）；默认 = 跟随全局路由策略。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 10.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("搜索应用") },
                singleLine = true
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = manualInput,
                    onValueChange = { manualInput = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("手动添加包名") },
                    placeholder = { Text("com.example.app，支持空格/逗号批量") },
                    singleLine = true
                )
                Spacer(modifier = Modifier.width(8.dp))
                TextButton(
                    onClick = { addManualPackages() },
                    enabled = manualInput.isNotBlank()
                ) { Text("添加") }
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (manualApps.isNotEmpty()) {
                    item(key = "manual_header") {
                        Text(
                            text = "手动添加",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    items(items = manualApps, key = { "manual:" + it.packageName }) { app ->
                        RoutingAppRow(
                            app = app,
                            state = exitStateOf(app.packageName, listed, warpSet),
                            onSelect = { setExitState(app.packageName, it) }
                        )
                    }
                }
                items(items = filtered, key = { it.packageName }) { app ->
                    RoutingAppRow(
                        app = app,
                        state = exitStateOf(app.packageName, listed, warpSet),
                        onSelect = { setExitState(app.packageName, it) }
                    )
                }
            }
        }
    }
}

@Composable
private fun RoutingAppRow(
    app: RoutingAppInfo,
    state: AppExitState,
    onSelect: (AppExitState) -> Unit
) {
    val context = LocalContext.current
    val pm = context.packageManager
    val icon = remember(app.packageName) {
        runCatching {
            val drawable = pm.getApplicationIcon(app.packageName)
            if (drawable is BitmapDrawable) drawable.bitmap.asImageBitmap() else drawable.toBitmap().asImageBitmap()
        }.getOrNull()
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(36.dp),
            contentAlignment = Alignment.Center
        ) {
            if (icon != null) {
                Image(
                    bitmap = icon,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = app.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        ExitChip("直连", state == AppExitState.DIRECT) { onSelect(AppExitState.DIRECT) }
        ExitChip("默认", state == AppExitState.FOLLOW) { onSelect(AppExitState.FOLLOW) }
        ExitChip("WARP", state == AppExitState.WARP) { onSelect(AppExitState.WARP) }
    }
}

@Composable
private fun ExitChip(label: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
            ),
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}
