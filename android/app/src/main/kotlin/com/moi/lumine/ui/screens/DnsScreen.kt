package com.moi.lumine.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.DnsUpstream
import com.moi.lumine.ui.ConfigViewModel
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import com.moi.lumine.ui.components.BrushController
import com.moi.lumine.ui.components.selectionBrush
import sh.calvin.reorderable.rememberReorderableLazyListState
import sh.calvin.reorderable.ReorderableItem
import mobile.Mobile
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private val DNS_TYPE_OPTIONS = listOf(
    "https" to "DoH",
    "quic" to "DoQ",
    "tls" to "DoT",
    "tcp" to "TCP",
    "udp" to "UDP"
)

private data class NodeEntry(val id: Int, val upstream: DnsUpstream)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DnsScreen(navController: NavController, viewModel: ConfigViewModel) {
    val config by viewModel.currentConfig.collectAsState()

    var entries by remember {
        mutableStateOf(
            config.dns.effectiveUpstreams().mapIndexed { i, u -> NodeEntry(i, u) }
        )
    }
    var nextId by remember { mutableStateOf(entries.size) }
    var editingIdx by remember { mutableStateOf<Int?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Int>?>(null) }
    var showDeleteSelected by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(config.dns) {
        entries = config.dns.effectiveUpstreams().mapIndexed { i, u -> NodeEntry(i, u) }
        nextId = entries.size
        results = emptyMap()
    }

    val nodes = entries.map { it.upstream }

    fun persist(list: List<DnsUpstream>) {
        if (list.isEmpty()) return
        results = emptyMap()
        viewModel.updateConfig(config.copy(dns = config.dns.withUpstreams(list)))
        viewModel.saveConfig()
        notice = "DNS 节点已更新"
    }

    fun testAll(list: List<DnsUpstream>) {
        testing = true
        scope.launch {
            val out = coroutineScope {
                list.mapIndexed { i, upstream ->
                    async(Dispatchers.IO) {
                        i to runCatching {
                            val result = JSONObject(
                                if (upstream.viaWarp == true) {
                                    Mobile.testDNSUpstreamViaWarp(
                                        upstream.type,
                                        upstream.addr,
                                        ""
                                    )
                                } else {
                                    Mobile.testDNSUpstream(
                                        upstream.type,
                                        upstream.addr
                                    )
                                }
                            )
                            if (result.optBoolean("ok")) {
                                val answers = result.optJSONArray("answers")
                                val answerText = if (answers == null || answers.length() == 0) "" else "  A=${answers.optString(0)}"
                                val adText = if (result.optBoolean("dnssec_ad")) "AD" else "无 AD"
                                "$adText$answerText  ${result.optLong("rtt_ms")}ms"
                            } else {
                                "失败：${result.optString("error", "无响应")}".take(180)
                            }
                        }.getOrElse { "失败：${it.message ?: "探测错误"}".take(180) }
                    }
                }.awaitAll().toMap()
            }
            if (entries.map { it.upstream } == list) results = out
            testing = false
        }
    }

    Scaffold(
        topBar = {
            val sel = selectedIds
            TopAppBar(
                title = { Text(if (sel != null) "已选 ${sel.size} 项" else "DNS 设置") },
                navigationIcon = {
                    if (sel != null) {
                        IconButton(onClick = { selectedIds = null }) {
                            Icon(Icons.Default.Close, contentDescription = "退出选择")
                        }
                    } else {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    }
                },
                actions = {
                    if (sel != null) {
                        IconButton(onClick = { showDeleteSelected = true }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "删除选中",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    } else {
                        if (testing) {
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            }
                        } else {
                            IconButton(onClick = { testAll(nodes) }, enabled = nodes.isNotEmpty()) {
                                Icon(Icons.Default.Speed, contentDescription = "全部测试")
                            }
                        }
                        IconButton(onClick = { showAdd = true }) {
                            Icon(Icons.Default.Add, contentDescription = "添加节点")
                        }
                    }
                }
            )
        }
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 16.dp)
        ) {
            if (entries.isEmpty()) {
                Text(
                    "暂无",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp, bottom = 8.dp)
                )
            } else {
                val lazyListState = rememberLazyListState()
                val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                    val list = entries.toMutableList()
                    val v = list.removeAt(from.index)
                    list.add(to.index, v)
                    entries = list
                    results = emptyMap()
                }
                fun toggleSelected(id: Int) {
                    val sel = selectedIds
                    if (sel == null) {
                        selectedIds = setOf(id)
                        return
                    }
                    val next = if (id in sel) sel - id else sel + id
                    selectedIds = next.takeIf { it.isNotEmpty() }
                }
                val currentEntries by rememberUpdatedState(entries)
                val currentSelectedIds by rememberUpdatedState(selectedIds)
                val brush = remember {
                    BrushController<Int>(
                        rects = {
                            val info = lazyListState.layoutInfo
                            val width = info.viewportSize.width.toFloat()
                            info.visibleItemsInfo.mapNotNull { vi ->
                                currentEntries.getOrNull(vi.index)?.let { entry ->
                                    entry.id to Rect(
                                        0f,
                                        vi.offset.toFloat(),
                                        width,
                                        (vi.offset + vi.size).toFloat()
                                    )
                                }
                            }
                        },
                        selected = { currentSelectedIds },
                        onChange = { selectedIds = it }
                    )
                }
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier
                        .weight(1f)
                        .padding(top = 12.dp)
                        .selectionBrush(brush),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(entries, key = { _, e -> e.id }) { index, entry ->
                        ReorderableItem(reorderableState, key = entry.id) {
                            val upstream = entry.upstream
                            DnsNodeCard(
                                upstream = upstream,
                                typeLabel = DNS_TYPE_OPTIONS.firstOrNull { it.first == upstream.type }?.second ?: upstream.type,
                                result = results[index],
                                dragHandleModifier = Modifier.draggableHandle(
                                    onDragStopped = { persist(entries.map { it.upstream }) }
                                ),
                                selected = selectedIds?.contains(entry.id) == true,
                                onClick = {
                                    if (selectedIds != null) toggleSelected(entry.id) else editingIdx = index
                                },
                                onLongClick = { toggleSelected(entry.id) }
                            )
                        }
                    }
                }
            }
            if (notice != null) {
                Text(
                    notice ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
        }
    }

    if (showAdd) {
        NodeDialog(
            title = "添加 DNS 节点",
            initial = DnsUpstream("https", ""),
            presets = DNS_PRESETS,
            onDismiss = { showAdd = false },
            onConfirm = { v ->
                val entry = NodeEntry(nextId, v)
                nextId++
                val list = entries + entry
                entries = list
                persist(list.map { it.upstream })
                showAdd = false
            }
        )
    }
    editingIdx?.let { idx ->
        NodeDialog(
            title = "编辑 DNS 节点",
            initial = entries.getOrElse(idx) { NodeEntry(-1, DnsUpstream("https", "")) }.upstream,
            presets = DNS_PRESETS,
            onDismiss = { editingIdx = null },
            onConfirm = { v ->
                val list = entries.toMutableList()
                if (idx < list.size) list[idx] = list[idx].copy(upstream = v)
                entries = list
                persist(list.map { it.upstream })
                editingIdx = null
            }
        )
    }
    if (showDeleteSelected) {
        val sel = selectedIds ?: emptySet()
        AlertDialog(
            onDismissRequest = { showDeleteSelected = false },
            title = { Text("删除 DNS 节点") },
            text = { Text("删除选中的 ${sel.size} 个节点？") },
            confirmButton = {
                TextButton(onClick = {
                    val list = entries.filter { it.id !in sel }
                    if (list.isEmpty()) {
                        notice = "至少需要保留一个 DNS 节点"
                    } else {
                        entries = list
                        persist(list.map { it.upstream })
                    }
                    selectedIds = null
                    showDeleteSelected = false
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showDeleteSelected = false }) { Text("取消") } }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DnsNodeCard(
    upstream: DnsUpstream,
    typeLabel: String,
    result: String?,
    dragHandleModifier: Modifier,
    selected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {}
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier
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
        Row(
            modifier = Modifier.height(IntrinsicSize.Max),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(26.dp)
                    .fillMaxHeight()
                    .then(dragHandleModifier),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = com.moi.lumine.ui.components.VerticalGripIcon,
                    contentDescription = "拖动排序",
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.65f),
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)
            ) {
                Text(
                    upstream.addr,
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = scheme.surfaceContainerHigh
                    ) {
                        Text(
                            typeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    if (upstream.viaWarp == true) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "WARP",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.primary
                        )
                    }
                }
                if (result != null) {
                    Text(
                        result,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (result.contains("失败")) scheme.error else scheme.onSurfaceVariant,
                        maxLines = 2,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun NodeDialog(
    title: String,
    initial: DnsUpstream,
    presets: List<DnsPreset>,
    onDismiss: () -> Unit,
    onConfirm: (DnsUpstream) -> Unit
) {
    var value by remember { mutableStateOf(initial.addr) }
    var type by remember { mutableStateOf(initial.type) }
    var viaWarp by remember { mutableStateOf(initial.viaWarp == true) }
    var typeMenuExpanded by remember { mutableStateOf(false) }
    val typeOptions = listOf(
        "https" to "DoH (HTTPS)",
        "quic" to "DoQ (QUIC)",
        "tls" to "DoT (TLS)",
        "tcp" to "TCP",
        "udp" to "UDP"
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Box {
                    TextButton(onClick = { typeMenuExpanded = true }) {
                        Text("传输类型：${typeOptions.firstOrNull { it.first == type }?.second ?: type}")
                    }
                    DropdownMenu(
                        expanded = typeMenuExpanded,
                        onDismissRequest = { typeMenuExpanded = false }
                    ) {
                        typeOptions.forEach { (id, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    type = id
                                    if (id == "quic") viaWarp = false
                                    typeMenuExpanded = false
                                }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text("节点地址") },
                    placeholder = {
                        Text(when (type) {
                            "https" -> "https://dns.example/dns-query"
                            "quic" -> "dns.example:853"
                            "tls" -> "dns.example:853 或 1.1.1.1:853"
                            else -> "1.1.1.1:53"
                        })
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (type == "quic") "经 WARP 出口（QUIC 不支持）" else "经 WARP 出口",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = viaWarp && type != "quic",
                        onCheckedChange = { viaWarp = it },
                        enabled = type != "quic"
                    )
                }
                Text(
                    text = "常用服务商",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 10.dp)
                )
                presets.forEach { preset ->
                    Text(
                        text = preset.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .clickable {
                                type = preset.upstream.type
                                value = preset.upstream.addr
                                viaWarp = preset.upstream.viaWarp == true && preset.upstream.type != "quic"
                            }
                            .padding(vertical = 3.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(
                        DnsUpstream(
                            type,
                            value.trim(),
                            null,
                            viaWarp.takeIf { it && type != "quic" }
                        )
                    )
                },
                enabled = value.isNotBlank()
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

private data class DnsPreset(val label: String, val upstream: DnsUpstream)

private val DNS_PRESETS = listOf(
    DnsPreset("Cloudflare Gateway", DnsUpstream("https", "https://xwfpeb16ii.cloudflare-gateway.com/dns-query")),
    DnsPreset("Google DNS 64 IPv6", DnsUpstream("https", "https://[2001:4860:4860::64]/dns-query")),
    DnsPreset("Cloudflare DoH", DnsUpstream("https", "https://cloudflare-dns.com/dns-query")),
    DnsPreset("IIJ DoH", DnsUpstream("https", "https://public.dns.iij.jp/dns-query"))

)
