package com.moi.lumine.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.RadioButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.DnsUpstream
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.SectionHeader
import com.moi.lumine.core.bridge.LumineCoreGateway
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.net.Inet6Address
import java.net.InetAddress

private const val NAT64_MODE_OFF = "off"
private const val NAT64_MODE_AUTO = "auto"
private const val NAT64_MODE_PUBLIC = "public"
private const val NAT64_MODE_CUSTOM = "custom"
private const val NAT64_PUBLIC_PREFIX = "64:ff9b::/96"

private fun normalizeNat64Prefix(raw: String?): String? {
    val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val parts = value.split('/')
    if (parts.size > 2 || (parts.size == 2 && parts[1] != "96")) return null
    val address = parts[0]
    if (!address.contains(':')) return null
    return runCatching {
        val parsed = InetAddress.getByName(address) as? Inet6Address ?: return null
        val bytes = parsed.address
        if (bytes.size != 16 || bytes.takeLast(4).any { it.toInt() != 0 }) return null
        val normalized = Inet6Address.getByAddress(null, bytes, -1).hostAddress.substringBefore('%')
        "$normalized/96"
    }.getOrNull()
}

private data class NodeTestResult(val ok: Boolean, val latencyMillis: Long?, val detail: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DnsScreen(
    navController: NavController,
    viewModel: ConfigViewModel,
    embedded: Boolean = false,
    onViewNat64Rules: (() -> Unit)? = null
) {
    val config by viewModel.currentConfig.collectAsState()
    val networkStatus by NetworkMonitor.status.collectAsState()
    val darkTheme = isSystemInDarkTheme()
    val nat64RuleCount = remember(config.domainPolicies, config.ipPolicies) {
        (config.domainPolicies.values + config.ipPolicies.values)
            .count { !it.nat64Prefix.isNullOrBlank() }
    }
    var nat64Mode by remember(config.nat64Mode, config.defaultPolicy.nat64Prefix) {
        mutableStateOf(config.nat64Mode ?: when {
            config.defaultPolicy.nat64Prefix.isNullOrBlank() || config.defaultPolicy.nat64Prefix.equals("off", true) || config.defaultPolicy.nat64Prefix.equals("none", true) -> NAT64_MODE_OFF
            config.defaultPolicy.nat64Prefix == NAT64_PUBLIC_PREFIX -> NAT64_MODE_PUBLIC
            else -> NAT64_MODE_CUSTOM
        })
    }
    val detectedPrefix = normalizeNat64Prefix(networkStatus.nat64Prefix)
    val context = LocalContext.current
    val core = remember(context) { LumineCoreGateway.get(context) }

    val typeOptions = listOf(
        "https" to "DoH (HTTPS)",
        "quic" to "DoQ (QUIC)",
        "tls" to "DoT (TLS)",
        "tcp" to "TCP",
        "udp" to "UDP"
    )
    var nodes by remember { mutableStateOf(config.dns.effectiveUpstreams()) }
    var editingIdx by remember { mutableStateOf<Int?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var deletingIdx by remember { mutableStateOf<Int?>(null) }
    var testing by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<Map<Int, NodeTestResult>>(emptyMap()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var customPrefix by remember { mutableStateOf(config.defaultPolicy.nat64Prefix.orEmpty()) }

    LaunchedEffect(config.defaultPolicy.nat64Prefix) {
        customPrefix = config.defaultPolicy.nat64Prefix.orEmpty()
    }
    val scope = rememberCoroutineScope()

    LaunchedEffect(config.dns) {
        nodes = config.dns.effectiveUpstreams()
        results = emptyMap()
    }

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
                            val result = JSONObject(core.testDnsWithBootstrap(
                                upstream.type,
                                upstream.addr,
                                upstream.bootstrapIp.orEmpty()
                            ))
                            if (result.optBoolean("ok")) {
                                val answers = result.optJSONArray("answers")
                                val answerText = if (answers == null || answers.length() == 0) "解析成功" else "解析成功 · ${answers.optString(0)}"
                                NodeTestResult(true, result.optLong("rtt_ms"), answerText)
                            } else {
                                NodeTestResult(false, null, result.optString("error", "无响应").take(120))
                            }
                        }.getOrElse { NodeTestResult(false, null, it.message ?: "探测失败") }
                    }
                }.awaitAll().toMap()
            }
            if (nodes == list) results = out
            testing = false
        }
    }

    fun saveDefaultNat64(mode: String, prefix: String? = null) {
        val normalizedPrefix = when (mode) {
            NAT64_MODE_PUBLIC -> NAT64_PUBLIC_PREFIX
            NAT64_MODE_CUSTOM -> normalizeNat64Prefix(prefix)
            NAT64_MODE_AUTO -> detectedPrefix
            else -> null
        }
        if (mode == NAT64_MODE_CUSTOM && normalizedPrefix == null) {
            notice = "请输入有效的 IPv6 /96 前缀"
            return
        }
        customPrefix = normalizedPrefix.orEmpty()
        nat64Mode = mode
        results = emptyMap()
        viewModel.updateConfig(
            config.copy(
                defaultPolicy = config.defaultPolicy.copy(nat64Prefix = normalizedPrefix),
                nat64Mode = mode
            )
        )
        viewModel.saveConfig()
        notice = if (mode == NAT64_MODE_AUTO && normalizedPrefix == null) {
            "已启用自动探测，当前未检测到有效前缀"
        } else {
            "默认 NAT64 设置已保存"
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (!embedded) {
                TopAppBar(
                    title = { Text("安全 DNS") },
                    navigationIcon = {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    }
                )
            }
        }
    ) { inner ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inner),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Card(
                    shape = MaterialTheme.shapes.extraLarge,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("NAT64 默认前缀", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "选择规则继承的默认前缀。规则级 NAT64 设置 $nat64RuleCount 条。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val nat64Choices = listOf(
                            NAT64_MODE_OFF to "关闭",
                            NAT64_MODE_AUTO to "自动探测",
                            NAT64_MODE_PUBLIC to "公共前缀 (64:ff9b::/96)",
                            NAT64_MODE_CUSTOM to "自定义前缀"
                        )
                        nat64Choices.forEach { (value, label) ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    if (value == NAT64_MODE_CUSTOM) {
                                        nat64Mode = value
                                    } else {
                                        saveDefaultNat64(value)
                                    }
                                },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = nat64Mode == value, onClick = null)
                                Text(label, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        val activePrefixLabel = when (nat64Mode) {
                            NAT64_MODE_AUTO -> detectedPrefix ?: "未检测到有效前缀"
                            NAT64_MODE_PUBLIC -> NAT64_PUBLIC_PREFIX
                            NAT64_MODE_CUSTOM -> normalizeNat64Prefix(customPrefix) ?: "请设置有效前缀"
                            else -> "关闭"
                        }
                        Text("当前生效前缀：$activePrefixLabel", style = MaterialTheme.typography.bodySmall)
                        Text(
                            detectedPrefix?.let { "网络探测：已探测 $it" } ?: "网络探测：未检测到有效前缀",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (nat64Mode == NAT64_MODE_AUTO) {
                            TextButton(onClick = { NetworkMonitor.refresh(context) }) { Text("重新探测") }
                        }
                        if (nat64Mode == NAT64_MODE_CUSTOM) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = customPrefix,
                                    onValueChange = { customPrefix = it.take(64) },
                                    modifier = Modifier.weight(1f),
                                    label = { Text("IPv6 /96 前缀") },
                                    placeholder = { Text("64:ff9b::/96") },
                                    singleLine = true
                                )
                                TextButton(
                                    onClick = { saveDefaultNat64(NAT64_MODE_CUSTOM, customPrefix) },
                                    enabled = normalizeNat64Prefix(customPrefix) != null
                                ) { Text("应用") }
                            }
                        }
                        TextButton(
                            onClick = { onViewNat64Rules?.invoke() },
                            enabled = onViewNat64Rules != null
                        ) { Text("查看 NAT64 规则") }
                    }
                }
            }
            item { SectionHeader(text = "DNS 节点（协议 · 地址 · 引导 IP）") }
            if (nodes.isEmpty()) {
                item {
                    Text("暂无 DNS 节点", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp))
                }
            }
            items(nodes.size) { i ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { editingIdx = i },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        modifier = Modifier.size(40.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Icon(Icons.Default.Dns, contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(8.dp))
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "${if (i == 0) "主节点" else "备用 $i"} · ${typeOptions.firstOrNull { it.first == nodes[i].type }?.second ?: nodes[i].type}",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1
                            )
                            results[i]?.let { result ->
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = if (result.ok) MaterialTheme.colorScheme.tertiaryContainer
                                    else if (darkTheme) Color(0xFF5A4300) else Color(0xFFFFF1C2)
                                ) {
                                    Text(
                                        if (result.ok) "${result.latencyMillis ?: 0} ms" else "失败",
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (result.ok) MaterialTheme.colorScheme.onTertiaryContainer
                                        else if (darkTheme) Color(0xFFFFE082) else Color(0xFF5A4300)
                                    )
                                }
                            }
                        }
                        Text(
                            nodes[i].addr,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                        nodes[i].bootstrapIp?.takeIf(String::isNotBlank)?.let { ip ->
                            Text("DoH 引导 IP · $ip", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        results[i]?.let { result ->
                            Text(result.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                    if (i > 0) {
                        IconButton(onClick = {
                            val list = nodes.toMutableList()
                            val v = list.removeAt(i)
                            list.add(i - 1, v)
                            nodes = list
                            persist(list)
                        }) {
                            Icon(Icons.Default.KeyboardArrowUp, contentDescription = "上移")
                        }
                    }
                    if (i < nodes.lastIndex) {
                        IconButton(onClick = {
                            val list = nodes.toMutableList()
                            val v = list.removeAt(i)
                            list.add(i + 1, v)
                            nodes = list
                            persist(list)
                        }) {
                            Icon(Icons.Default.KeyboardArrowDown, contentDescription = "下移")
                        }
                    }
                    IconButton(onClick = { editingIdx = i }) {
                        Icon(Icons.Default.Edit, contentDescription = "编辑", tint = MaterialTheme.colorScheme.primary)
                    }
                    IconButton(onClick = { deletingIdx = i }) {
                        Icon(Icons.Default.Delete, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { showAdd = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("添加节点")
                    }
                    OutlinedButton(
                        onClick = { testAll(nodes) },
                        enabled = nodes.isNotEmpty() && !testing,
                        modifier = Modifier.weight(1f)
                    ) { Text(if (testing) "测试中..." else "全部测试") }
                }
            }
            item {
                Text(notice ?: "", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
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
                val list = nodes + v
                nodes = list
                persist(list)
                showAdd = false
            }
        )
    }
    editingIdx?.let { idx ->
        NodeDialog(
            title = "编辑 DNS 节点",
            initial = nodes.getOrElse(idx) { DnsUpstream("https", "") },
            presets = DNS_PRESETS,
            onDismiss = { editingIdx = null },
            onConfirm = { v ->
                val list = nodes.toMutableList()
                if (idx < list.size) list[idx] = v
                nodes = list
                persist(list)
                editingIdx = null
            }
        )
    }
    deletingIdx?.let { idx ->
        AlertDialog(
            onDismissRequest = { deletingIdx = null },
            title = { Text("删除 DNS 节点") },
            text = { Text("移除后将不再使用该节点进行 DNS 解析。") },
            confirmButton = {
                TextButton(onClick = {
                    val list = nodes.toMutableList()
                    if (idx < list.size) {
                        list.removeAt(idx)
                        if (list.isNotEmpty()) {
                            nodes = list
                            persist(list)
                        } else {
                            notice = "至少需要保留一个 DNS 节点"
                        }
                    }
                    deletingIdx = null
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { deletingIdx = null }) { Text("取消") } }
        )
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
    var bootstrapIp by remember { mutableStateOf(initial.bootstrapIp.orEmpty()) }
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
                if (type == "https") {
                    OutlinedTextField(
                        value = bootstrapIp,
                        onValueChange = { bootstrapIp = it },
                        label = { Text("连接引导 IP（可选）") },
                        placeholder = { Text("例如 8.8.8.8 或 2001:4860:4860::8888") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Text(
                    text = when (type) {
                        "https" -> "填写完整 HTTPS URL；引导 IP 仅用于连接，主机名仍按 URL 校验。"
                        "tls", "quic" -> "默认端口 853。"
                        else -> "请填写 IP:端口。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp)
                )
                Text(
                    text = "常用服务商（选择后会自动设置传输类型）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 10.dp)
                )
                presets.forEach { preset ->
                    Text(
                        text = "· ${preset.label}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                type = preset.upstream.type
                                value = preset.upstream.addr
                                bootstrapIp = preset.upstream.bootstrapIp.orEmpty()
                            }
                            .padding(vertical = 3.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(DnsUpstream(type, value.trim(), bootstrapIp.trim().takeIf { type == "https" && it.isNotEmpty() }))
                },
                enabled = value.isNotBlank()
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

private data class DnsPreset(val label: String, val upstream: DnsUpstream)

private val DNS_PRESETS = listOf(
    DnsPreset("Cloudflare Gateway（默认）", DnsUpstream("https", "https://xwfpeb16ii.cloudflare-gateway.com/dns-query")),
    DnsPreset("Google DNS64（IPv6）", DnsUpstream("https", "https://[2001:4860:4860::64]/dns-query")),
    DnsPreset("Google DNS64（引导 IP）", DnsUpstream("https", "https://dns64.dns.google/dns-query", "2001:4860:4860::6464")),
    DnsPreset("Google DNS（IPv6 引导）", DnsUpstream("https", "https://dns.google/dns-query", "2001:4860:4860::8888")),
    DnsPreset("Cloudflare DNS（IPv6 引导）", DnsUpstream("https", "https://cloudflare-dns.com/dns-query", "2606:4700:4700::1111")),
    DnsPreset("Quad9 DNS（IPv6 引导）", DnsUpstream("https", "https://dns.quad9.net/dns-query", "2620:fe::fe")),
    DnsPreset("IIJ DNS（HTTPS）", DnsUpstream("https", "https://public.dns.iij.jp/dns-query")),
    DnsPreset("IIJ DNS（TLS）", DnsUpstream("tls", "public.dns.iij.jp:853"))
)
