package com.moi.lumine.ui.screens

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Language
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
import androidx.compose.material3.Surface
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.ui.ConfigViewModel
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import com.moi.lumine.ui.components.BrushController
import com.moi.lumine.ui.components.selectionBrush
import sh.calvin.reorderable.rememberReorderableLazyListState
import sh.calvin.reorderable.ReorderableItem
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private const val PREFS_NAME = "lumine_profiles"
private const val KEY_NAT64 = "nat64_profiles"

internal data class Nat64Profile(val id: String, val name: String, val prefix: String)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProxiesScreen(navController: NavController, viewModel: ConfigViewModel) {
    val context = LocalContext.current
    val config by viewModel.currentConfig.collectAsState()
    val netStatus by NetworkMonitor.status.collectAsState()
    val ipv6Ok = netStatus.ipv6Available == true

    var profiles by remember { mutableStateOf(loadProfiles(context)) }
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
        storeProfiles(context, list)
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
                val currentProfiles by rememberUpdatedState(profiles)
                val currentSelectedIds by rememberUpdatedState(selectedIds)
                val brush = remember {
                    BrushController<String>(
                        rects = {
                            val info = lazyListState.layoutInfo
                            val width = info.viewportSize.width.toFloat()
                            info.visibleItemsInfo.mapNotNull { vi ->
                                currentProfiles.getOrNull(vi.index)?.let { profile ->
                                    profile.id to Rect(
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
                save(profiles + Nat64Profile(java.util.UUID.randomUUID().toString(), name, prefix))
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
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加" else "编辑") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("配置名称") },
                    placeholder = { Text("例如：特定黑名单绕过") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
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

private fun loadProfiles(context: Context): List<Nat64Profile> {
    val existing = runCatching {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_NAT64, null) ?: return@runCatching null
        val arr = JSONObject(raw).optJSONArray("items") ?: return@runCatching null
        buildList<Nat64Profile> {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(Nat64Profile(o.getString("id"), o.getString("name"), o.getString("prefix")))
            }
        }
    }.getOrNull()
    if (existing != null) return existing
    val seeded = listOf(
        Nat64Profile("level66", "level66", "2001:67c:2960:6464::"),
        Nat64Profile("nat64.net", "nat64.net", "2a01:4f9:c010:3f02:64::"),
        Nat64Profile("ztvi", "ZTVI.org", "2602:fc59:11:64::")
    )
    storeProfiles(context, seeded)
    return seeded
}

private fun storeProfiles(context: Context, list: List<Nat64Profile>) {
    val arr = org.json.JSONArray()
    list.forEach {
        arr.put(JSONObject().put("id", it.id).put("name", it.name).put("prefix", it.prefix))
    }
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        .putString(KEY_NAT64, JSONObject().put("items", arr).toString()).apply()
}

private fun mapNat64ForTest(ip: String, prefix: String): String {
    val trimmed = prefix.trim()
    if (trimmed.isEmpty()) return ip
    val v4 = runCatching { InetAddress.getByName(ip) }.getOrNull()
        ?.address?.takeIf { it.size == 4 } ?: return ip
    val base = if (trimmed.contains("/")) {
        runCatching { InetAddress.getByName(trimmed.substringBefore("/")) }.getOrNull()
    } else {
        runCatching { InetAddress.getByName(trimmed) }.getOrNull()
    }
    val b = base?.address
    if (b == null || b.size != 16) return ip
    val out = ByteArray(16)
    System.arraycopy(b, 0, out, 0, 12)
    System.arraycopy(v4, 0, out, 12, 4)
    val mapped: String? = InetAddress.getByAddress(out).hostAddress
    return mapped ?: ip
}

private suspend fun nat64ProbeLabel(prefix: String): String {
    // Staged test, so a failure says where the translated path
    // dies: TCP connect to the synthesized address vs TLS
    // handshake over it, with and without SNI. Device evidence:
    // connect succeeds, the SNI-bearing handshake is reset, and
    // curl to the same synthesized address with an IP-literal
    // URL (no SNI) completes a full TLS session — so the
    // synthesized leg is being reset on SNI detection.
    return withContext(Dispatchers.IO) {
        val targets = listOf(
            Triple("1.1.1.1", 443, "one.one.one.one"),
            Triple("8.8.8.8", 443, "dns.google"),
            Triple("9.9.9.9", 443, "dns.quad9.net")
        )
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        var connectOK = 0
        var tlsWithSni = 0
        var tlsAny = 0
        var bestWith: Long? = null
        var bestAny: Long? = null
        var hsCause: String? = null
        var sawUnreachable = false

        fun handshake(mapped: String, port: Int, sni: String?): Throwable? {
            return runCatching {
                Socket().use { raw ->
                    raw.connect(InetSocketAddress(mapped, port), 3000)
                    val ssl = factory.createSocket(raw, mapped, port, true) as SSLSocket
                    ssl.soTimeout = 3000
                    ssl.sslParameters = ssl.sslParameters.apply {
                        serverNames = if (sni == null) emptyList() else listOf(SNIHostName(sni))
                    }
                    ssl.startHandshake()
                    ssl.close()
                }
                true
            }.exceptionOrNull()
        }

        fun noteBest(ms: Long, withSni: Boolean) {
            val curAny = bestAny
            if (curAny == null || ms < curAny) bestAny = ms
            if (withSni) {
                val curWith = bestWith
                if (curWith == null || ms < curWith) bestWith = ms
            }
        }

        for ((ip, port, sni) in targets) {
            val mapped = mapNat64ForTest(ip, prefix)
            if (!mapped.contains(':')) continue
            val start = System.nanoTime()
            val connectError = runCatching {
                Socket().use { s -> s.connect(InetSocketAddress(mapped, port), 3000) }
                true
            }.exceptionOrNull()
            if (connectError != null) {
                if (connectError.message.orEmpty().contains("unreachable", ignoreCase = true)) {
                    sawUnreachable = true
                }
                continue
            }
            connectOK++
            val err1 = handshake(mapped, port, sni)
            if (err1 == null) {
                tlsWithSni++
                tlsAny++
                noteBest((System.nanoTime() - start) / 1_000_000, withSni = true)
                continue
            }
            if (hsCause == null) {
                val m = err1.message.orEmpty().lowercase()
                hsCause = when {
                    "timed out" in m || "timeout" in m -> "超时"
                    "reset" in m || "broken pipe" in m -> "重置"
                    "certificate" in m || "pkix" in m -> "证书"
                    else -> "其他"
                }
            }
            if (handshake(mapped, port, null) == null) {
                tlsAny++
                noteBest((System.nanoTime() - start) / 1_000_000, withSni = false)
            }
        }
        when {
            tlsWithSni >= 2 -> "${bestWith}ms"
            tlsAny >= 2 -> "${bestAny}ms·无SNI"
            connectOK > 0 -> "握手失败·${hsCause ?: "未知"}"
            sawUnreachable -> "无IPv6路由"
            else -> "连接失败"
        }
    }
}
