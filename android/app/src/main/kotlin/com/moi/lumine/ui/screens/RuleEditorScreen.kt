package com.moi.lumine.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.Policy
import com.moi.lumine.model.desyncOf
import com.moi.lumine.model.egressOf
import com.moi.lumine.model.encodeEgressDesync
import com.moi.lumine.ui.ConfigViewModel
import kotlinx.coroutines.delay

// Two orthogonal routing dimensions, stored as the (mode, nat64)
// pair — see egressOf/encodeEgressDesync in the model. Each can
// independently follow the default policy.
private val EGRESS_OPTIONS = listOf(
    "" to "跟随默认",
    "direct" to "直连",
    "warp" to "WARP",
    "nat64" to "NAT64",
    "block" to "阻断"
)

private val DESYNC_OPTIONS = listOf(
    "" to "跟随默认",
    "tls-rf" to "TLS-RF",
    "raw" to "RAW",
    "ttl-d" to "TTL-D"
)

private val DNS_OPTIONS = listOf(
    "" to "默认",
    "prefer_ipv4" to "IPv4优先",
    "ipv4_only" to "仅IPv4",
    "prefer_ipv6" to "IPv6优先",
    "ipv6_only" to "仅IPv6"
)

private val SNIFF_OPTIONS = listOf(
    "" to "跟随默认",
    "always" to "总是",
    "policy_exists" to "策略存在时",
    "route_only" to "仅路由",
    "off" to "关闭"
)

private fun sanitizeHost(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    val hasSingleColon = t.count { it == ':' } == 1
    return if (hasSingleColon) t.substringBefore(':').trim() else t
}

private class TextEditRequest(
    val title: String,
    val initial: String,
    val hint: String,
    val numeric: Boolean = false,
    val allowZero: Boolean = false,
    val onConfirm: (String) -> Unit
)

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

    // Instant save: every control mutates the local policy copy and
    // the debounced effect below persists it (preserving all other
    // fields). A brand-new rule is created by the first save; an
    // existing rule skips the priming save.
    var policy by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy) }
    var matchKey by remember(ruleKey) { mutableStateOf(ruleKey) }
    var persistedKey by remember(ruleKey) {
        mutableStateOf<String?>(if (isNewRule) null else ruleKey)
    }
    var skipFirstSave by remember(ruleKey) { mutableStateOf(!isNewRule) }
    var textEdit by remember { mutableStateOf<TextEditRequest?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var ruleDeleted by remember(ruleKey) { mutableStateOf(false) }

    fun apply(p: Policy) {
        policy = p
    }

    LaunchedEffect(policy, matchKey) {
        if (ruleDeleted) return@LaunchedEffect
        if (skipFirstSave) {
            skipFirstSave = false
            return@LaunchedEffect
        }
        delay(120)
        // The delete flow removes the rule from the config, which
        // recomposes this editor with a default policy and would
        // otherwise re-save (resurrect) the just-deleted rule.
        if (ruleDeleted) return@LaunchedEffect
        val newKey = matchKey.trim()
        if (newKey.isEmpty()) return@LaunchedEffect
        viewModel.saveRule(type, persistedKey ?: newKey, newKey, policy)
        persistedKey = newKey
    }

    fun openText(request: TextEditRequest) {
        textEdit = request
    }

    fun numRow(
        title: String,
        value: Int?,
        allowZero: Boolean = false,
        onValue: (Int?) -> Unit
    ) {
        openText(
            TextEditRequest(
                title = title,
                initial = value?.toString() ?: "",
                hint = "留空表示跟随默认",
                numeric = true,
                allowZero = allowZero,
                onConfirm = { raw ->
                    val parsed = raw.toIntOrNull()?.takeIf { if (allowZero) it >= 0 else it > 0 }
                    onValue(parsed)
                }
            )
        )
    }

    fun textRow(title: String, value: String?, hint: String, onValue: (String?) -> Unit) {
        openText(
            TextEditRequest(
                title = title,
                initial = value ?: "",
                hint = hint,
                onConfirm = { raw -> onValue(raw.trim().ifEmpty { null }) }
            )
        )
    }

    val egress = egressOf(policy.mode, policy.nat64)
    val desync = desyncOf(policy.mode)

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
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (persistedKey != null) {
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Delete",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                SettingsCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        ValueRow(label = "匹配", value = matchKey) {
                            openText(
                                TextEditRequest(
                                    title = "匹配",
                                    initial = matchKey,
                                    hint = if (type == "domain") "例如 *.bing.com" else "例如 1.2.3.0/24",
                                    onConfirm = { raw ->
                                        val trimmed = raw.trim()
                                        if (trimmed.isNotEmpty()) matchKey = trimmed
                                    }
                                )
                            )
                        }
                        SwitchRow(
                            title = "启用规则",
                            checked = policy.enabled != false,
                            onCheckedChange = { checked ->
                                apply(policy.copy(enabled = if (checked) null else false))
                            }
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                        SectionCaption("出口策略")
                        OptionChips(
                            options = EGRESS_OPTIONS,
                            selected = egress,
                            onSelect = { id ->
                                var d = desync
                                // An explicit non-WARP/block egress needs a
                                // concrete interference strategy; the
                                // single mode field cannot inherit it.
                                if ((id == "direct" || id == "nat64") && d.isEmpty()) d = "raw"
                                val (mode, nat64) = encodeEgressDesync(id, d)
                                apply(policy.copy(mode = mode, nat64 = nat64))
                            }
                        )
                        SectionCaption("干扰策略")
                        OptionChips(
                            options = DESYNC_OPTIONS,
                            selected = desync,
                            onSelect = { id ->
                                val (mode, nat64) = encodeEgressDesync(egress, id)
                                apply(policy.copy(mode = mode, nat64 = nat64))
                            },
                            optionEnabled = { egress != "warp" && egress != "block" }
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                        SectionCaption("解析")
                        OptionChips(
                            options = DNS_OPTIONS,
                            selected = policy.dnsMode ?: "",
                            onSelect = { id ->
                                apply(policy.copy(dnsMode = id.ifEmpty { null }))
                            },
                            mono = false
                        )
                        SwitchRow(
                            title = "仅限 TLS 1.3",
                            checked = policy.tls13Only == true,
                            onCheckedChange = { apply(policy.copy(tls13Only = it)) }
                        )
                        SectionCaption("UDP 443")
                        OptionChips(
                            options = listOf(
                                "follow" to "跟随默认",
                                "block" to "封锁",
                                "allow" to "放行"
                            ),
                            selected = when (policy.blockUdp443) {
                                true -> "block"
                                false -> "allow"
                                else -> "follow"
                            },
                            onSelect = { id ->
                                apply(
                                    policy.copy(
                                        blockUdp443 = when (id) {
                                            "block" -> true
                                            "allow" -> false
                                            else -> null
                                        }
                                    )
                                )
                            },
                            mono = false
                        )
                        SectionCaption("嗅探覆盖")
                        OptionChips(
                            options = SNIFF_OPTIONS,
                            selected = policy.sniffOverride ?: "",
                            onSelect = { id ->
                                apply(policy.copy(sniffOverride = id.ifEmpty { null }))
                            },
                            mono = false
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                        SectionCaption("钉与映射")
                        ValueRow(label = "钉住主机", value = policy.host) {
                            textRow("钉住主机", policy.host, "例如 cdn.example.com；多个中继用逗号分隔，依次尝试") { v ->
                                apply(policy.copy(host = v?.let { sanitizeHost(it).ifEmpty { null } }))
                            }
                        }
                        ValueRow(label = "映射目标", value = policy.mapTo) {
                            textRow("映射目标", policy.mapTo, "例如 203.0.113.1") { v ->
                                apply(policy.copy(mapTo = v))
                            }
                        }
                        ValueRow(label = "端口", value = policy.port?.toString()) {
                            numRow("端口", policy.port) { v -> apply(policy.copy(port = v)) }
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                        SectionCaption("分片")
                        ValueRow(label = "记录数", value = policy.numRecords?.toString()) {
                            numRow("记录数", policy.numRecords) { v ->
                                apply(policy.copy(numRecords = v))
                            }
                        }
                        ValueRow(label = "分段数", value = policy.numSegs?.toString()) {
                            numRow("分段数", policy.numSegs) { v ->
                                apply(policy.copy(numSegs = v))
                            }
                        }
                        SwitchRow(
                            title = "OOB 分片",
                            checked = policy.oob == true,
                            onCheckedChange = { apply(policy.copy(oob = it)) }
                        )
                        SwitchRow(
                            title = "OOB 扩展",
                            checked = policy.oobEx == true,
                            onCheckedChange = { apply(policy.copy(oobEx = it)) }
                        )
                        SwitchRow(
                            title = "等待 ACK",
                            checked = policy.waitForAck == true,
                            onCheckedChange = { apply(policy.copy(waitForAck = it)) }
                        )
                        SwitchRow(
                            title = "Reply-First",
                            checked = policy.replyFirst == true,
                            onCheckedChange = { apply(policy.copy(replyFirst = it)) }
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                        SectionCaption("高级参数")
                        ValueRow(label = "最小版本", value = policy.minorVer?.toString()) {
                            numRow("最小版本", policy.minorVer, allowZero = true) { v ->
                                apply(policy.copy(minorVer = v))
                            }
                        }
                        ValueRow(label = "发送间隔", value = policy.sendInterval) {
                            textRow("发送间隔", policy.sendInterval, "例如 10ms，留空跟随默认") { v ->
                                apply(policy.copy(sendInterval = v))
                            }
                        }
                        ValueRow(label = "假 TTL", value = policy.fakeTtl?.toString()) {
                            numRow("假 TTL", policy.fakeTtl, allowZero = true) { v ->
                                apply(policy.copy(fakeTtl = v))
                            }
                        }
                        ValueRow(label = "假包休眠", value = policy.fakeSleep) {
                            textRow("假包休眠", policy.fakeSleep, "例如 50ms，留空跟随默认") { v ->
                                apply(policy.copy(fakeSleep = v))
                            }
                        }
                        ValueRow(label = "最大 TTL", value = policy.maxTtl?.toString()) {
                            numRow("最大 TTL", policy.maxTtl, allowZero = true) { v ->
                                apply(policy.copy(maxTtl = v))
                            }
                        }
                        ValueRow(label = "尝试次数", value = policy.attempts?.toString()) {
                            numRow("尝试次数", policy.attempts) { v ->
                                apply(policy.copy(attempts = v))
                            }
                        }
                        ValueRow(label = "单次超时", value = policy.singleTimeout) {
                            textRow("单次超时", policy.singleTimeout, "例如 3s，留空跟随默认") { v ->
                                apply(policy.copy(singleTimeout = v))
                            }
                        }
                        ValueRow(label = "连接超时", value = policy.connectTimeout) {
                            textRow("连接超时", policy.connectTimeout, "例如 10s，留空跟随默认") { v ->
                                apply(policy.copy(connectTimeout = v))
                            }
                        }
                        ValueRow(label = "DNS 缓存", value = policy.dnsCacheTtl) {
                            textRow("DNS 缓存", policy.dnsCacheTtl, "例如 5m，留空跟随默认") { v ->
                                apply(policy.copy(dnsCacheTtl = v))
                            }
                        }
                        ValueRow(label = "TTL 缓存", value = policy.ttlCacheTtl) {
                            textRow("TTL 缓存", policy.ttlCacheTtl, "例如 5m，留空跟随默认") { v ->
                                apply(policy.copy(ttlCacheTtl = v))
                            }
                        }
                        ValueRow(label = "HTTP 状态码", value = policy.httpStatus?.toString()) {
                            numRow("HTTP 状态码", policy.httpStatus) { v ->
                                apply(policy.copy(httpStatus = v))
                            }
                        }
                    }
                }
            }
        }
    }

    textEdit?.let { request ->
        TextEditDialog(
            request = request,
            onDismiss = { textEdit = null },
            onConfirm = { value ->
                request.onConfirm(value)
                textEdit = null
            }
        )
    }

    if (showDeleteDialog) {
        val deleteKey = persistedKey ?: ruleKey
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("删除规则") },
            text = { Text("确定删除 \"$deleteKey\" 吗？该操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    ruleDeleted = true
                    showDeleteDialog = false
                    viewModel.deleteRule(deleteKey)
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

@Composable
internal fun SectionCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
    )
}

@Composable
internal fun ValueRow(label: String, value: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable { onClick() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = value?.takeIf { it.isNotEmpty() } ?: "—",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier
                .weight(1f)
                .padding(start = 12.dp)
        )
    }
}

@Composable
private fun TextEditDialog(
    request: TextEditRequest,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var value by remember(request) { mutableStateOf(request.initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(request.title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { raw ->
                    value = if (request.numeric) raw.filter(Char::isDigit) else raw
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(request.hint) },
                singleLine = request.numeric,
                minLines = if (request.numeric) 1 else 4,
                maxLines = if (request.numeric) 1 else 8,
                shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (request.numeric) KeyboardType.Number else KeyboardType.Text
                )
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@Composable
internal fun SettingsCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        content()
    }
}

@Composable
internal fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun OptionChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    optionEnabled: (String) -> Boolean = { true },
    mono: Boolean = true
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (id, label) ->
            FilterChip(
                selected = selected == id,
                enabled = optionEnabled(id),
                onClick = { onSelect(id) },
                label = {
                    Text(
                        label,
                        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default
                    )
                }
            )
        }
    }
}
