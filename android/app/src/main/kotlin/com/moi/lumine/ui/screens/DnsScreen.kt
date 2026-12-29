package com.moi.lumine.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.DnsUpstream
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.ReorderableLazyColumn
import com.moi.lumine.ui.components.SelectionBar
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
    var showDeleteSelected by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Set<Int>?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(config.dns) {
        entries = config.dns.effectiveUpstreams().mapIndexed { i, u -> NodeEntry(i, u) }
        nextId = entries.size
        results = emptyMap()
        selected = null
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
            TopAppBar(
                title = { Text("安全 DNS") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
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
            )
        }
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 16.dp)
        ) {
            val sel = selected
            if (sel != null) {
                SelectionBar(
                    count = sel.size,
                    onExit = { selected = null },
                    onDelete = { showDeleteSelected = true },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                )
            }
            if (entries.isEmpty()) {
                Text(
                    "暂无",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp, vertical = 8.dp)
                )
            } else {
                ReorderableLazyColumn(
                    items = entries,
                    key = { it.id },
                    onMove = { from, to ->
                        val list = entries.toMutableList()
                        val v = list.removeAt(from)
                        list.add(to, v)
                        entries = list
                        results = emptyMap()
                    },
                    onDragEnd = { persist(entries.map { it.upstream }) },
                    modifier = Modifier.weight(1f).padding(top = 12.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) { entry, index, handleModifier ->
                    val upstream = entry.upstream
                    val isSel = sel?.contains(index) == true
                    DnsNodeCard(
                        index = index,
                        upstream = upstream,
                        typeLabel = DNS_TYPE_OPTIONS.firstOrNull { it.first == upstream.type }?.second ?: upstream.type,
                        result = results[index],
                        selected = isSel,
                        selectionActive = sel != null,
                        dragHandleModifier = handleModifier,
                        onClick = {
                            val cur = selected
                            if (cur != null) {
                                val next = if (index in cur) cur - index else cur + index
                                selected = next.takeIf { it.isNotEmpty() }
                            } else {
                                editingIdx = index
                            }
                        },
                        onLongClick = { selected = setOf(index) }
                    )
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
        val sel = selected ?: emptySet()
        AlertDialog(
            onDismissRequest = { showDeleteSelected = false },
            title = { Text("删除 DNS 节点") },
            text = { Text("删除选中的 ${sel.size} 个节点？") },
            confirmButton = {
                TextButton(onClick = {
                    val list = entries.filterIndexed { i, _ -> i !in sel }
                    if (list.isEmpty()) {
                        notice = "至少需要保留一个 DNS 节点"
                    } else {
                        entries = list
                        persist(list.map { it.upstream })
                        selected = null
                    }
                    showDeleteSelected = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showDeleteSelected = false }) { Text("取消") } }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DnsNodeCard(
    index: Int,
    upstream: DnsUpstream,
    typeLabel: String,
    result: String?,
    selected: Boolean,
    selectionActive: Boolean,
    dragHandleModifier: Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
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
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (index == 0) "主节点" else "备用 $index",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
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
                Text(
                    upstream.addr,
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (result != null) {
                    Spacer(modifier = Modifier.padding(top = 6.dp))
                    Text(
                        result,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (result.startsWith("失败")) scheme.error else scheme.onSurfaceVariant,
                        maxLines = 2
                    )
                }
            }
            if (!selectionActive) {
                Box(
                    modifier = Modifier.size(40.dp).then(dragHandleModifier),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.DragHandle,
                        contentDescription = "拖动排序",
                        tint = scheme.onSurfaceVariant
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
