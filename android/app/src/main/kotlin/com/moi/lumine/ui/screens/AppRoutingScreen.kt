package com.moi.lumine.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

private fun nextState(state: AppExitState): AppExitState = when (state) {
    AppExitState.FOLLOW -> AppExitState.DIRECT
    AppExitState.DIRECT -> AppExitState.WARP
    AppExitState.WARP -> AppExitState.FOLLOW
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
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun AppRoutingScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val config by viewModel.currentConfig.collectAsState()

    var listed by remember { mutableStateOf(config.appRoutingPackages.toSet()) }
    var warpSet by remember { mutableStateOf(config.warpRoutingPackages.toSet()) }
    var manualSet by remember { mutableStateOf(config.manualPackages.toSet()) }
    LaunchedEffect(config.appRoutingPackages, config.warpRoutingPackages, config.manualPackages) {
        listed = config.appRoutingPackages.toSet()
        warpSet = config.warpRoutingPackages.toSet()
        manualSet = config.manualPackages.toSet()
    }
    var query by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>?>(null) }

    var appList by remember { mutableStateOf<List<RoutingAppInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(context) {
        val loaded = withContext(Dispatchers.IO) { loadLaunchableApps(context) }
        appList = loaded
        loading = false
    }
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
    val manualApps = remember(listed, warpSet, manualSet, appList, keyword) {
        (listed + warpSet + manualSet)
            .filter { pkg -> appList.none { it.packageName == pkg } }
            .filter { keyword.isEmpty() || it.contains(keyword, ignoreCase = true) }
            .map { RoutingAppInfo(label = it, packageName = it) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.packageName })
    }

    fun commit(nextListed: Set<String>, nextWarp: Set<String>) {
        listed = nextListed
        warpSet = nextWarp
        viewModel.updateConfig(
            config.copy(
                appRoutingPackages = nextListed.toList(),
                warpRoutingPackages = nextWarp.toList(),
                manualPackages = manualSet.toList()
            )
        )
        viewModel.saveConfig()
    }

    fun setExitStates(pkgs: Collection<String>, state: AppExitState) {
        var l = listed
        var w = warpSet
        pkgs.forEach { pkg ->
            val (nl, nw) = applyExitState(pkg, state, l, w)
            l = nl
            w = nw
        }
        commit(l, w)
    }

    fun addManualPackages(input: String) {
        val pkgs = input.split(Regex("[\\s,;，；]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (pkgs.isEmpty()) return
        // Remember the packages so they stay visible (default state)
        // in the manual section even with no launcher entry.
        val next = manualSet + pkgs
        manualSet = next
        viewModel.updateConfig(
            config.copy(
                appRoutingPackages = listed.toList(),
                warpRoutingPackages = warpSet.toList(),
                manualPackages = next.toList()
            )
        )
        viewModel.saveConfig()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("分应用路由") },
                navigationIcon = {
                    if (selected != null) {
                        IconButton(onClick = { selected = null }) {
                            Icon(Icons.Default.Close, contentDescription = "退出选择")
                        }
                    } else {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    val sel = selected
                    if (sel != null) {
                        IconButton(onClick = {
                            setExitStates(sel, AppExitState.DIRECT)
                            selected = null
                        }) {
                            Icon(Icons.Default.ArrowForward, contentDescription = "批量直连")
                        }
                        IconButton(onClick = {
                            setExitStates(sel, AppExitState.FOLLOW)
                            selected = null
                        }) {
                            Icon(Icons.Default.Sync, contentDescription = "批量默认")
                        }
                        IconButton(onClick = {
                            setExitStates(sel, AppExitState.WARP)
                            selected = null
                        }) {
                            Icon(Icons.Default.Cloud, contentDescription = "批量 WARP")
                        }
                    } else {
                        IconButton(onClick = { showAddDialog = true }) {
                            Icon(Icons.Default.Add, contentDescription = "手动添加包名")
                        }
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
            Spacer(modifier = Modifier.size(8.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("搜索应用") },
                singleLine = true
            )

            val sel = selected

            if (loading) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp)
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
                                selected = sel?.contains(app.packageName) == true,
                                onCycle = {
                                    setExitStates(
                                        listOf(app.packageName),
                                        nextState(exitStateOf(app.packageName, listed, warpSet))
                                    )
                                },
                                onClick = {
                                    val cur = selected
                                    if (cur != null) {
                                        val next = if (app.packageName in cur) cur - app.packageName else cur + app.packageName
                                        selected = next.takeIf { it.isNotEmpty() }
                                    } else {
                                        setExitStates(
                                            listOf(app.packageName),
                                            nextState(exitStateOf(app.packageName, listed, warpSet))
                                        )
                                    }
                                },
                                onLongClick = { selected = setOf(app.packageName) }
                            )
                        }
                    }
                    items(items = filtered, key = { it.packageName }) { app ->
                        RoutingAppRow(
                            app = app,
                            state = exitStateOf(app.packageName, listed, warpSet),
                            selected = sel?.contains(app.packageName) == true,
                            onCycle = {
                                setExitStates(
                                    listOf(app.packageName),
                                    nextState(exitStateOf(app.packageName, listed, warpSet))
                                )
                            },
                            onClick = {
                                val cur = selected
                                if (cur != null) {
                                    val next = if (app.packageName in cur) cur - app.packageName else cur + app.packageName
                                    selected = next.takeIf { it.isNotEmpty() }
                                } else {
                                    setExitStates(
                                        listOf(app.packageName),
                                        nextState(exitStateOf(app.packageName, listed, warpSet))
                                    )
                                }
                            },
                            onLongClick = { selected = setOf(app.packageName) }
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var manualInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("手动添加包名") },
            text = {
                OutlinedTextField(
                    value = manualInput,
                    onValueChange = { manualInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("com.example.app，空格/逗号批量") },
                    singleLine = false,
                    minLines = 2
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        addManualPackages(manualInput)
                        showAddDialog = false
                    },
                    enabled = manualInput.isNotBlank()
                ) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("取消") }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoutingAppRow(
    app: RoutingAppInfo,
    state: AppExitState,
    selected: Boolean,
    onCycle: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val context = LocalContext.current
    val pm = context.packageManager
    val iconState = produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, app.packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val drawable = pm.getApplicationIcon(app.packageName)
                if (drawable is BitmapDrawable) drawable.bitmap.asImageBitmap() else drawable.toBitmap().asImageBitmap()
            }.getOrNull()
        }
    }
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selected) {
                    Modifier.border(2.dp, scheme.primary, MaterialTheme.shapes.extraLarge)
                } else {
                    Modifier
                }
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) scheme.primaryContainer else scheme.surfaceContainerLow
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(36.dp),
                contentAlignment = Alignment.Center
            ) {
                val icon = iconState.value
                if (icon != null) {
                    Image(
                        bitmap = icon,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp)
                    )
                } else {
                    Surface(
                        modifier = Modifier.size(32.dp),
                        shape = MaterialTheme.shapes.small,
                        color = scheme.surfaceContainerHigh
                    ) {}
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            ExitCapsule(state = state, onClick = onCycle)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExitCapsule(state: AppExitState, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val (label, container, content) = when (state) {
        AppExitState.DIRECT -> Triple("直连", scheme.primaryContainer, scheme.onPrimaryContainer)
        AppExitState.WARP -> Triple("WARP", scheme.tertiaryContainer, scheme.onTertiaryContainer)
        AppExitState.FOLLOW -> Triple("默认", scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
    }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = container,
        modifier = Modifier.padding(start = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = content,
            modifier = Modifier
                .combinedClickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}

