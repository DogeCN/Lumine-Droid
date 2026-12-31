package com.moi.lumine.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.BrushController
import com.moi.lumine.ui.components.selectionBrush
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class RoutingAppInfo(val label: String, val packageName: String)

private enum class AppExitState { DIRECT, FOLLOW, NAT64, WARP }

/** One storage dict for all routing states, keyed by package name;
 * the UI presents exactly one tri-state per app derived from it. */
private fun exitStateOf(pkg: String, routing: Map<String, String>): AppExitState =
    when (routing[pkg]) {
        "warp" -> AppExitState.WARP
        "direct" -> AppExitState.DIRECT
        "nat64" -> AppExitState.NAT64
        else -> AppExitState.FOLLOW
    }

private fun nextState(state: AppExitState): AppExitState = when (state) {
    AppExitState.FOLLOW -> AppExitState.DIRECT
    AppExitState.DIRECT -> AppExitState.NAT64
    AppExitState.NAT64 -> AppExitState.WARP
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

    var routing by remember { mutableStateOf(config.appRouting) }
    LaunchedEffect(config.appRouting) { routing = config.appRouting }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>?>(null) }
    var detailApp by remember { mutableStateOf<RoutingAppInfo?>(null) }
    var brushDebug by remember { mutableStateOf("") }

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
    fun commit(nextRouting: Map<String, String>) {
        routing = nextRouting
        viewModel.updateConfig(config.copy(appRouting = nextRouting))
        viewModel.saveConfig()
    }

    fun setExitStates(pkgs: Collection<String>, state: AppExitState) {
        var m = routing
        pkgs.forEach { pkg ->
            m = when (state) {
                AppExitState.FOLLOW -> m - pkg
                AppExitState.DIRECT -> m + (pkg to "direct")
                AppExitState.NAT64 -> m + (pkg to "nat64")
                AppExitState.WARP -> m + (pkg to "warp")
            }
        }
        commit(m)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (selected != null) "已选 ${selected?.size ?: 0} 项" else "分应用路由") },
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
                        IconButton(onClick = {
                            setExitStates(sel, AppExitState.NAT64)
                            selected = null
                        }) {
                            Icon(Icons.Default.Language, contentDescription = "批量 NAT64 出口")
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
                placeholder = { Text("搜索应用") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = MaterialTheme.shapes.large
            )

            if (brushDebug.isNotEmpty()) {
                Text(
                    text = "框选诊断：$brushDebug",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            val sel = selected

            if (loading) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            } else {
                // Two-column grid. Long-press-and-drag brushes a
                // batch selection (see Modifier.selectionBrush);
                // tapping a card opens the app detail dialog, the
                // capsule cycles the exit state.
                val currentFiltered by rememberUpdatedState(filtered)
                val gridState = rememberLazyGridState()
                // Item bounds are tracked in window coordinates and
                // re-based onto the brush container on every read.
                // LazyGridItemInfo.offset is in content coordinates
                // (it does not subtract the scroll position), so
                // offset-derived rects drift by the scroll delta
                // and the brush never hits once the grid scrolled.
                val itemBounds = remember { mutableStateMapOf<String, Rect>() }
                var containerOrigin by remember { mutableStateOf(Offset.Zero) }
                val brush = remember {
                    BrushController<String>(
                        rects = {
                            gridState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                                val app = currentFiltered.getOrNull(info.index)
                                    ?: return@mapNotNull null
                                val bounds = itemBounds[app.packageName]
                                    ?: return@mapNotNull null
                                app.packageName to Rect(
                                    bounds.left - containerOrigin.x,
                                    bounds.top - containerOrigin.y,
                                    bounds.right - containerOrigin.x,
                                    bounds.bottom - containerOrigin.y
                                )
                            }
                        },
                        selected = { selected },
                        onChange = { selected = it }
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .selectionBrush(brush, onDebug = { brushDebug = it })
                        .onGloballyPositioned { containerOrigin = it.positionInWindow() }
                ) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        state = gridState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 10.dp),
                        userScrollEnabled = selected == null,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 16.dp)
                    ) {
                        items(items = filtered, key = { it.packageName }) { app ->
                            RoutingAppCard(
                                app = app,
                                modifier = Modifier.onGloballyPositioned { coords ->
                                    val o = coords.positionInWindow()
                                    itemBounds[app.packageName] = Rect(
                                        o.x,
                                        o.y,
                                        o.x + coords.size.width.toFloat(),
                                        o.y + coords.size.height.toFloat()
                                    )
                                },
                            state = exitStateOf(app.packageName, routing),
                            selected = sel?.contains(app.packageName) == true,
                            onCycle = {
                                setExitStates(
                                    listOf(app.packageName),
                                    nextState(exitStateOf(app.packageName, routing))
                                )
                            },
                            onClick = {
                                val cur = selected
                                if (cur != null) {
                                    val next = if (app.packageName in cur) cur - app.packageName else cur + app.packageName
                                    selected = next.takeIf { it.isNotEmpty() }
                                } else {
                                    detailApp = app
                                }
                            },
                            onLongClick = { selected = setOf(app.packageName) }
                        )
                    }
                }
                }
            }
        }
    }

    detailApp?.let { app ->
        AppDetailDialog(
            app = app,
            state = exitStateOf(app.packageName, routing),
            onDismiss = { detailApp = null }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoutingAppCard(
    modifier: Modifier = Modifier,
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
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (selected) {
                    Modifier.border(1.5.dp, scheme.primary, MaterialTheme.shapes.extraLarge)
                } else {
                    Modifier
                }
            )
            .clip(MaterialTheme.shapes.extraLarge)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) scheme.primaryContainer else scheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
        ) {
            Box(
                modifier = Modifier.size(40.dp),
                contentAlignment = Alignment.Center
            ) {
                val icon = iconState.value
                if (icon != null) {
                    Image(
                        bitmap = icon,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp)
                    )
                } else {
                    Surface(
                        modifier = Modifier.size(36.dp),
                        shape = MaterialTheme.shapes.small,
                        color = scheme.surfaceContainerHigh
                    ) {}
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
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
            Spacer(modifier = Modifier.height(10.dp))
            ExitCapsule(state = state, onClick = onCycle)
        }
    }
}

@Composable
private fun ExitCapsule(state: AppExitState, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val (label, container, content) = when (state) {
        AppExitState.DIRECT -> Triple("直连", scheme.primaryContainer, scheme.onPrimaryContainer)
        AppExitState.NAT64 -> Triple("NAT64", scheme.secondaryContainer, scheme.onSecondaryContainer)
        AppExitState.WARP -> Triple("WARP", scheme.tertiaryContainer, scheme.onTertiaryContainer)
        AppExitState.FOLLOW -> Triple("默认", scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
    }
    // Surface's own onClick clips the ripple to the capsule shape
    // exactly (a manual clip+clickable chain left the ripple a
    // ring smaller than the capsule body).
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.extraLarge,
        color = container
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = content,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppDetailDialog(
    app: RoutingAppInfo,
    state: AppExitState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val pm = context.packageManager
    val scheme = MaterialTheme.colorScheme
    val iconState = produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, app.packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val drawable = pm.getApplicationIcon(app.packageName)
                if (drawable is BitmapDrawable) drawable.bitmap.asImageBitmap() else drawable.toBitmap().asImageBitmap()
            }.getOrNull()
        }
    }
    val versionName = remember(app.packageName) {
        runCatching { pm.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
    }
    val stateLabel = when (state) {
        AppExitState.DIRECT -> "直连"
        AppExitState.NAT64 -> "NAT64 出口"
        AppExitState.WARP -> "WARP 出口"
        AppExitState.FOLLOW -> "跟随默认"
    }
    fun toast(msg: String) {
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val icon = iconState.value
                if (icon != null) {
                    Image(
                        bitmap = icon,
                        contentDescription = null,
                        modifier = Modifier.size(40.dp)
                    )
                } else {
                    Surface(
                        modifier = Modifier.size(40.dp),
                        shape = MaterialTheme.shapes.small,
                        color = scheme.surfaceContainerHigh
                    ) {}
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = app.label,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        text = {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "当前出口",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                    Text(stateLabel, style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "版本",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                    Text(versionName ?: "—", style = MaterialTheme.typography.bodyMedium)
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                DetailActionRow(Icons.Default.OpenInNew, "打开应用") {
                    val intent = pm.getLaunchIntentForPackage(app.packageName)
                    if (intent != null) {
                        runCatching { context.startActivity(intent) }
                            .onFailure { toast("打开失败") }
                    } else {
                        toast("无法打开该应用")
                    }
                }
                DetailActionRow(Icons.Default.Info, "应用信息") {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + app.packageName)
                    )
                    runCatching { context.startActivity(intent) }
                }
                DetailActionRow(Icons.Default.ContentCopy, "复制包名") {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("package", app.packageName))
                    toast("已复制包名")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun DetailActionRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
