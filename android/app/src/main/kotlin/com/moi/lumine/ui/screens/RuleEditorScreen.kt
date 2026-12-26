package com.moi.lumine.ui.screens

import android.content.Context
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.Policy
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.RadioOptionRow
import com.moi.lumine.ui.components.SectionHeader
import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress

private const val DEFAULT_NAT64_PREFIX = "2001:67c:2960:6464::/96"
private const val NAT64_RULE_INHERIT = "inherit"
private const val NAT64_RULE_OFF = "off"
private const val NAT64_RULE_CUSTOM = "custom"
private data class RuleNat64Profile(val name: String, val prefix: String)

private fun normalizeRuleNat64Prefix(raw: String?): String? {
    val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val parts = value.split('/')
    if (parts.size > 2 || (parts.size == 2 && parts[1] != "96") || !parts[0].contains(':')) return null
    return runCatching {
        val address = InetAddress.getByName(parts[0]) as? Inet6Address ?: return null
        val bytes = address.address
        if (bytes.size != 16 || bytes.takeLast(4).any { it.toInt() != 0 }) return null
        "${Inet6Address.getByAddress(null, bytes, -1).hostAddress.substringBefore('%')}/96"
    }.getOrNull()
}

private fun loadRuleNat64Profiles(context: Context): List<RuleNat64Profile> = runCatching {
    val raw = context.getSharedPreferences("lumine_profiles", Context.MODE_PRIVATE)
        .getString("nat64_profiles", null) ?: return@runCatching emptyList()
    val items = JSONObject(raw).optJSONArray("items") ?: return@runCatching emptyList()
    buildList {
        for (i in 0 until items.length()) {
            val entry = items.getJSONObject(i)
            val prefix = normalizeRuleNat64Prefix(entry.optString("prefix")) ?: continue
            add(RuleNat64Profile(entry.optString("name", prefix), prefix))
        }
    }
}.getOrDefault(emptyList())

private fun sanitizeHost(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    val hasSingleColon = t.count { it == ':' } == 1
    return if (hasSingleColon) t.substringBefore(':').trim() else t
}

private data class ModeOpt(val id: String, val label: String, val desc: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleEditorScreen(navController: NavController, viewModel: ConfigViewModel, type: String) {
    val config by viewModel.currentConfig.collectAsState()
    val key by viewModel.editingRuleKey.collectAsState()
    val ruleKey = key

    DisposableEffect(Unit) {
        onDispose {
            viewModel.setEditingRule(null)
        }
    }

    if (ruleKey == null) {
        LaunchedEffect(Unit) {
            navController.popBackStack()
        }
        return
    }

    val existingPolicy = if (type == "domain") {
        config.domainPolicies[ruleKey]
    } else {
        config.ipPolicies[ruleKey]
    }
    val isNewRule = existingPolicy == null
    val initialPolicy = existingPolicy ?: Policy()
    val networkStatus by NetworkMonitor.status.collectAsState()
    val ipv6Available = networkStatus.ipv6Available != false
    val globalNat64Mode = config.nat64Mode ?: when {
        config.defaultPolicy.nat64Prefix.isNullOrBlank() || config.defaultPolicy.nat64Prefix.equals("off", true) || config.defaultPolicy.nat64Prefix.equals("none", true) -> "off"
        config.defaultPolicy.nat64Prefix == "64:ff9b::/96" -> "public"
        else -> "custom"
    }
    val inheritedNat64Description = when (globalNat64Mode) {
        "auto" -> normalizeRuleNat64Prefix(networkStatus.nat64Prefix)?.let { "当前：自动探测 · $it" }
            ?: "当前：自动探测 · 未检测到有效前缀"
        "public" -> "当前：公共前缀"
        "custom" -> "当前：自定义前缀 · ${config.defaultPolicy.nat64Prefix.orEmpty()}"
        else -> "当前：已关闭"
    }

    var mode by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.mode ?: "tls-rf") }
    var host by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.host ?: "") }
    var mapTo by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.mapTo ?: "") }
    var tls13Only by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.tls13Only ?: false) }
    val context = LocalContext.current
    val nat64Profiles = remember(context) { loadRuleNat64Profiles(context) }
    var nat64RuleMode by remember(ruleKey, initialPolicy) {
        mutableStateOf(
            when {
                initialPolicy.nat64Prefix.equals("off", ignoreCase = true) || initialPolicy.nat64Prefix.equals("none", ignoreCase = true) -> NAT64_RULE_OFF
                !initialPolicy.nat64Prefix.isNullOrBlank() -> NAT64_RULE_CUSTOM
                else -> NAT64_RULE_INHERIT
            }
        )
    }
    var nat64Prefix by remember(ruleKey, initialPolicy) {
        mutableStateOf(initialPolicy.nat64Prefix?.takeUnless { it.equals("off", true) || it.equals("none", true) } ?: DEFAULT_NAT64_PREFIX)
    }
    var nat64ProfileMenuExpanded by remember(ruleKey) { mutableStateOf(false) }
    var dnsMode by remember(ruleKey, initialPolicy) {
        mutableStateOf(initialPolicy.dnsMode ?: "")
    }
    var dnsModeMenuExpanded by remember(ruleKey) { mutableStateOf(false) }
    var numRecordsText by remember(ruleKey, initialPolicy) {
        mutableStateOf(initialPolicy.numRecords?.toString() ?: "")
    }
    var numSegsText by remember(ruleKey, initialPolicy) {
        mutableStateOf(initialPolicy.numSegs?.toString() ?: "")
    }
    var oob by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.oob ?: false) }
    var waitForAck by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.waitForAck ?: false) }
    var editableRuleKey by remember(ruleKey) { mutableStateOf(ruleKey) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (isNewRule) "新建规则" else "编辑规则",
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        navController.popBackStack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (!isNewRule) {
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(Icons.Default.Delete, contentDescription = "删除规则", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                    IconButton(
                        enabled = nat64RuleMode != NAT64_RULE_CUSTOM || normalizeRuleNat64Prefix(nat64Prefix) != null,
                        onClick = {
                        val newKey = editableRuleKey.trim()
                        if (newKey.isEmpty()) return@IconButton
                        val updatedPolicy = initialPolicy.copy(
                            mode = mode,
                            host = sanitizeHost(host).ifEmpty { null },
                            mapTo = mapTo.ifEmpty { null },
                            dnsMode = dnsMode.ifEmpty { null },
                            tls13Only = tls13Only,
                            nat64Prefix = when (nat64RuleMode) {
                                NAT64_RULE_OFF -> "off"
                                NAT64_RULE_CUSTOM -> normalizeRuleNat64Prefix(nat64Prefix)
                                else -> null
                            },
                            numRecords = numRecordsText.toIntOrNull()?.takeIf { it > 0 },
                            numSegs = numSegsText.toIntOrNull()?.takeIf { it > 0 },
                            oob = oob,
                            waitForAck = waitForAck
                        )
                        viewModel.saveRule(type, ruleKey, newKey, updatedPolicy)
                        navController.popBackStack()
                    }) {
                        Icon(Icons.Default.Save, contentDescription = "保存规则")
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        OutlinedTextField(
                            value = editableRuleKey,
                            onValueChange = { editableRuleKey = it },
                            label = { Text("规则路径") },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                Text(
                                    if (type == "domain") "例如 *.bing.com" else "例如 1.2.3.0/24"
                                )
                            },
                            singleLine = true
                        )
                    }
                }
            }

            item {
                SectionHeader(
                    text = "代理模式",
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                )
            }

            val modeOptions = listOf(
                ModeOpt("tls-rf", "TLS 分片", "TLS 分片与记录重排"),
                ModeOpt("transparent", "透传", "不修改 TLS 数据"),
                ModeOpt("raw", "原始直连", "原样建立连接"),
                ModeOpt("ttl-d", "TTL 探测", "使用 TTL 探测策略"),
                ModeOpt("block", "阻断", "匹配后拒绝连接")
            )
            val modeValue = if (mode == "direct") "transparent" else mode
            items(modeOptions.size, key = { modeOptions[it].id }) { index ->
                val (id, label, desc) = modeOptions[index]
                val selected = modeValue == id
                RadioOptionRow(
                    label = label,
                    selected = selected,
                    onClick = { mode = if (id == "transparent") "direct" else id },
                    description = desc,
                    modifier = Modifier
                )
            }

            item {
                Spacer(modifier = Modifier.height(8.dp))
                SectionHeader(text = "上游服务器")
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("上游服务器") },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("留空直连，或填写 IP / 域名（如 1.2.3.4）") },
                    supportingText = { Text("仅接受单个 IP 或域名；填写 ip:port 时仅取 IP 部分。") }
                )
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = mapTo,
                    onValueChange = { mapTo = it },
                    label = { Text("重定向目标") },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("例如 127.0.0.1:8080") }
                )
                Spacer(modifier = Modifier.height(8.dp))
                SectionHeader(text = "DNS 解析策略")
                Spacer(modifier = Modifier.height(4.dp))
                val dnsOptions = listOf(
                    "" to "默认",
                    "prefer_ipv4" to "IPv4 优先 (prefer_ipv4)",
                    "ipv4_only" to "仅 IPv4 (ipv4_only)",
                    "prefer_ipv6" to "IPv6 优先 (prefer_ipv6)",
                    "ipv6_only" to "仅 IPv6 (ipv6_only)"
                )
                val selectedDnsLabel = dnsOptions.firstOrNull { it.first == dnsMode }?.second
                    ?: "自定义：$dnsMode"
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { dnsModeMenuExpanded = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "DNS 解析模式：$selectedDnsLabel",
                            modifier = Modifier.weight(1f),
                            maxLines = 1
                        )
                        Icon(Icons.Default.ArrowDropDown, contentDescription = "选择 DNS 解析模式")
                    }
                    DropdownMenu(
                        expanded = dnsModeMenuExpanded,
                        onDismissRequest = { dnsModeMenuExpanded = false }
                    ) {
                        dnsOptions.forEach { (id, label) ->
                            val requiresIpv6 = id == "prefer_ipv6" || id == "ipv6_only"
                            DropdownMenuItem(
                                text = { Text(label) },
                                enabled = !requiresIpv6 || ipv6Available,
                                onClick = {
                                    dnsMode = id
                                    dnsModeMenuExpanded = false
                                }
                            )
                        }
                    }
                }
                Text(
                    text = if (
                        (nat64RuleMode == NAT64_RULE_CUSTOM && normalizeRuleNat64Prefix(nat64Prefix) != null) ||
                        (nat64RuleMode == NAT64_RULE_INHERIT && !config.defaultPolicy.nat64Prefix.isNullOrBlank() && !config.defaultPolicy.nat64Prefix.equals("off", true) && !config.defaultPolicy.nat64Prefix.equals("none", true))
                    ) {
                        "NAT64 生效时仅查询 IPv4，并合成 IPv6 目标。"
                    } else if (!ipv6Available) {
                        "当前网络不可用 IPv6；IPv6 模式暂不可用。"
                    } else {
                        "选择此规则的 DNS 地址族策略。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { tls13Only = !tls13Only }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = tls13Only, onCheckedChange = null)
                    Text(
                        text = "仅限 TLS 1.3",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                SectionHeader(text = "NAT64 前缀")
                RadioOptionRow(
                    label = "继承默认",
                    selected = nat64RuleMode == NAT64_RULE_INHERIT,
                    onClick = { nat64RuleMode = NAT64_RULE_INHERIT },
                    description = inheritedNat64Description
                )
                RadioOptionRow(
                    label = "强制关闭",
                    selected = nat64RuleMode == NAT64_RULE_OFF,
                    onClick = { nat64RuleMode = NAT64_RULE_OFF },
                    description = "此规则不执行 NAT64 合成"
                )
                RadioOptionRow(
                    label = "自定义覆盖",
                    selected = nat64RuleMode == NAT64_RULE_CUSTOM,
                    onClick = { nat64RuleMode = NAT64_RULE_CUSTOM },
                    description = "为此规则指定独立的 IPv6 /96 前缀"
                )
                if (nat64RuleMode == NAT64_RULE_CUSTOM) {
                    if (nat64Profiles.isNotEmpty()) {
                        Box {
                            OutlinedButton(
                                onClick = { nat64ProfileMenuExpanded = true },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("选择已保存的前缀（可选）")
                            }
                            DropdownMenu(
                                expanded = nat64ProfileMenuExpanded,
                                onDismissRequest = { nat64ProfileMenuExpanded = false }
                            ) {
                                nat64Profiles.forEach { profile ->
                                    DropdownMenuItem(
                                        text = { Text("${profile.name} · ${profile.prefix}") },
                                        onClick = {
                                            nat64Prefix = profile.prefix
                                            nat64ProfileMenuExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = nat64Prefix,
                        onValueChange = { nat64Prefix = it },
                        label = { Text("IPv6 /96 前缀") },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(DEFAULT_NAT64_PREFIX) },
                        supportingText = {
                            Text(if (normalizeRuleNat64Prefix(nat64Prefix) == null) "请输入规范的 IPv6 /96 前缀。" else "将此规则目标映射到该 IPv6 前缀。")
                        },
                        isError = normalizeRuleNat64Prefix(nat64Prefix) == null,
                        singleLine = true
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))
                SectionHeader(text = "高级参数（可选）")
                Spacer(modifier = Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = numRecordsText,
                        onValueChange = { numRecordsText = it.filter(Char::isDigit) },
                        label = { Text("记录数") },
                        modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                        ),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = numSegsText,
                        onValueChange = { numSegsText = it.filter(Char::isDigit) },
                        label = { Text("分段数") },
                        modifier = Modifier.weight(1f),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                        ),
                        singleLine = true
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { oob = !oob }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = oob, onCheckedChange = null)
                    Text(
                        text = "OOB 分片（首包带外发送）",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { waitForAck = !waitForAck }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = waitForAck, onCheckedChange = null)
                    Text(
                        text = "等待对端 ACK 后再发后续分片",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("删除规则") },
            text = { Text("确定删除 \"$ruleKey\" 吗？该操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    viewModel.deleteRule(ruleKey)
                    navController.popBackStack()
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}
