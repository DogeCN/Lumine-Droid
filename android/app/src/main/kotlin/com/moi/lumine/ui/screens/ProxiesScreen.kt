package com.moi.lumine.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Switch
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
import com.moi.lumine.model.Nat64Node
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.ui.ConfigViewModel
import mobile.Mobile
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.clip
import com.moi.lumine.ui.components.SelectAllAction
import com.moi.lumine.ui.components.isAllSelected
import com.moi.lumine.ui.components.toggleSelectAll
import sh.calvin.reorderable.rememberReorderableLazyListState
import sh.calvin.reorderable.ReorderableItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class Nat64Profile(val id: String, val name: String, val prefix: String)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProxiesScreen(navController: NavController, viewModel: ConfigViewModel) {
    val config by viewModel.currentConfig.collectAsState()
    val netStatus by NetworkMonitor.status.collectAsState()
    val ipv6Ok = netStatus.ipv6Available == true

    var profiles by remember(config.nat64Nodes) {
        mutableStateOf(config.nat64Nodes.map { Nat64Profile(it.prefix, it.name, it.prefix) })
    }
    var editing by remember { mutableStateOf<Nat64Profile?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>?>(null) }
    var showDeleteSelected by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var testResults by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var testingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val scope = rememberCoroutineScope()

    fun save(list: List<Nat64Profile>) {
        profiles = list
        viewModel.updateConfig(config.copy(
            nat64Nodes = list.map { Nat64Node(name = it.name, prefix = it.prefix) }
        ))
        viewModel.saveConfig()
        notice = "已保存"
    }

    fun setFailover(on: Boolean) {
        viewModel.updateConfig(config.copy(dns = config.dns.copy(nat64Enabled = on)))
        viewModel.saveConfig()
    }

    fun setLoadBalance(on: Boolean) {
        viewModel.updateConfig(config.copy(dns = config.dns.copy(nat64LoadBalance = on)))
        viewModel.saveConfig()
    }

    Scaffold(
        topBar = {
            val sel = selectedIds
            TopAppBar(
                title = { Text(if (sel != null) "已选 ${sel.size} 项" else "NAT64 设置") },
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
                        val allIds = profiles.map { it.id }
                        SelectAllAction(
                            allSelected = isAllSelected(sel, allIds),
                            onClick = { selectedIds = toggleSelectAll(sel, allIds) }
                        )
                        IconButton(onClick = { showDeleteSelected = true }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "删除选中",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    } else {
                    if (testingIds.isNotEmpty()) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                    } else {
                        IconButton(
                            onClick = {
                                testingIds = profiles.map { it.id }.toSet()
                                scope.launch {
                                    val out = coroutineScope {
                                        profiles.map { p ->
                                            async {
                                                p.id to nat64ProbeLabel(p.prefix)
                                            }
                                        }.awaitAll().toMap()
                                    }
                                    testResults = testResults + out
                                    testingIds = emptySet()
                                }
                            },
                            enabled = profiles.isNotEmpty() && ipv6Ok
                        ) {
                            Icon(Icons.Default.Speed, contentDescription = "全部测试")
                        }
                    }
                    IconButton(onClick = { showAdd = true }, enabled = ipv6Ok) {
                        Icon(Icons.Default.Add, contentDescription = "添加")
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
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "故障转移",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = config.dns.nat64Enabled != false,
                            onCheckedChange = { setFailover(it) }
                        )
                    }
                    Row(
                        modifier = Modifier.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "负载均衡",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = config.dns.nat64LoadBalance == true,
                            onCheckedChange = { setLoadBalance(it) }
                        )
                    }
                }
            }

            if (profiles.isEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    shape = MaterialTheme.shapes.extraLarge,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Text(
                        text = "暂无",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                val lazyListState = rememberLazyListState()
                val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                    val list = profiles.toMutableList()
                    val v = list.removeAt(from.index)
                    list.add(to.index, v)
                    profiles = list
                }
                fun toggleSelected(id: String) {
                    val sel = selectedIds
                    if (sel == null) {
                        selectedIds = setOf(id)
                        return
                    }
                    val next = if (id in sel) sel - id else sel + id
                    selectedIds = next.takeIf { it.isNotEmpty() }
                }
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier
                        .weight(1f)
                        .padding(top = 12.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(profiles, key = { it.id }) { profile ->
                        ReorderableItem(reorderableState, key = profile.id) {
                            Nat64ProfileCard(
                                profile = profile,
                                resultLabel = testResults[profile.id],
                                testing = profile.id in testingIds,
                                dragHandleModifier = Modifier.draggableHandle(
                                    onDragStopped = { save(profiles) }
                                ),
                                selected = selectedIds?.contains(profile.id) == true,
                                onClick = {
                                    if (selectedIds != null) toggleSelected(profile.id)
                                    else if (ipv6Ok) editing = profile
                                },
                                onLongClick = { toggleSelected(profile.id) }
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
            Spacer(modifier = Modifier.height(4.dp))
        }
    }

    if (showAdd) {
        ProfileDialog(
            initial = null,
            onDismiss = { showAdd = false },
            onConfirm = { name, prefix ->
                save(profiles + Nat64Profile(prefix, name, prefix))
                showAdd = false
            }
        )
    }
    editing?.let { p ->
        ProfileDialog(
            initial = p,
            onDismiss = { editing = null },
            onConfirm = { name, prefix ->
                save(profiles.map { if (it.id == p.id) it.copy(name = name, prefix = prefix) else it })
                editing = null
            }
        )
    }
    if (showDeleteSelected) {
        val sel = selectedIds ?: emptySet()
        AlertDialog(
            shape = MaterialTheme.shapes.extraLarge,
            onDismissRequest = { showDeleteSelected = false },
            title = { Text("删除配置") },
            text = { Text("删除选中的 ${sel.size} 个配置？") },
            confirmButton = {
                TextButton(onClick = {
                    save(profiles.filter { it.id !in sel })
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
internal fun Nat64ProfileCard(
    profile: Nat64Profile,
    resultLabel: String?,
    testing: Boolean,
    dragHandleModifier: Modifier,
    selected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {}
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraLarge)
            .then(
                if (selected) {
                    Modifier.border(1.5.dp, scheme.primary, MaterialTheme.shapes.extraLarge)
                } else {
                    Modifier
                }
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = scheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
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
                    profile.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    profile.prefix,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!testing && resultLabel != null) {
                    Text(
                        resultLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (resultLabel.contains("失败")) scheme.error else scheme.onSurfaceVariant,
                        maxLines = 2,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileDialog(
    initial: Nat64Profile?,
    onDismiss: () -> Unit,
    onConfirm: (name: String, prefix: String) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var prefix by remember { mutableStateOf(initial?.prefix ?: "") }
    AlertDialog(
        shape = MaterialTheme.shapes.extraLarge,
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加" else "编辑") },
        text = {
            Column {
                OutlinedTextField(
                    shape = MaterialTheme.shapes.extraLarge,
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("配置名称") },
                    placeholder = { Text("例如：特定黑名单绕过") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    shape = MaterialTheme.shapes.extraLarge,
                    value = prefix,
                    onValueChange = { prefix = it },
                    label = { Text("NAT64 前缀") },
                    placeholder = { Text("例如：64:ff9b::") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    supportingText = { Text("裸前缀或 /96") }
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank() && prefix.isNotBlank()) onConfirm(name.trim(), prefix.trim()) },
                enabled = name.isNotBlank() && prefix.isNotBlank()
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

private suspend fun nat64ProbeLabel(prefix: String): String = withContext(Dispatchers.IO) {
    nat64ProbeLabelOf(runCatching { Mobile.testNAT64Node(prefix) }.getOrNull())
}

/**
 * Chip label for a NAT64 probe result. ok/rtt_ms/error are the result under
 * the current fragmentation policy; hint `sni_filtered` means only the
 * reference probe without SNI got through.
 */
internal fun nat64ProbeLabelOf(raw: String?): String {
    if (raw.isNullOrBlank()) return "连接失败"
    val result = runCatching { JSONObject(raw) }.getOrNull() ?: return "连接失败"
    if (result.optBoolean("ok")) {
        val rtt = result.optLong("rtt_ms", -1)
        return if (rtt >= 0) "${rtt}ms" else "已连接"
    }
    if (result.optString("hint") == "sni_filtered") return "仅无SNI可达"
    val error = result.optString("error", "连接失败")
    val lower = error.lowercase()
    return when {
        "unreachable" in lower -> "无IPv6路由"
        "timeout" in lower || "timed out" in lower -> "超时"
        "certificate" in lower || "pkix" in lower -> "证书失败"
        "reset" in lower -> "连接重置"
        else -> error
    }
}
