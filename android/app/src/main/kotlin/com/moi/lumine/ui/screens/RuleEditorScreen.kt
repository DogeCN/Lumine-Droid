package com.moi.lumine.ui.screens

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.Policy
import com.moi.lumine.model.desyncOf
import com.moi.lumine.model.egressOf
import com.moi.lumine.model.encodeEgressDesync
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.CollapsibleSection
import com.moi.lumine.ui.components.LumineFilterChip
import com.moi.lumine.ui.components.LumineSegmentedControl
import kotlinx.coroutines.delay

// Two orthogonal routing dimensions, stored as the (mode, nat64)
// pair: see egressOf/encodeEgressDesync in the model. Each can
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
    "" to "跟随默认",
    "ipv4_only" to "仅 IPv4",
    "ipv6_only" to "仅 IPv6",
    "prefer_ipv4" to "IPv4 优先",
    "prefer_ipv6" to "IPv6 优先"
)

private val UDP443_OPTIONS = listOf(
    "follow" to "跟随全局",
    "block" to "阻断",
    "allow" to "放行"
)

// tls13_only is a tri-state: unset follows the default, false states TLS 1.2
// as the floor explicitly, true requires a TLS 1.3 ClientHello.
private val TLS_MIN_OPTIONS = listOf(
    "" to "不限",
    "tls12" to "TLS 1.2",
    "tls13" to "TLS 1.3"
)

internal val SNIFF_OPTIONS = listOf(
    "off" to "关闭",
    "policy_exists" to "仅命中规则时覆盖",
    "route_only" to "仅路由匹配",
    "always" to "始终覆盖"
)

private val PORT_PRESETS = listOf(443, 80)
private val HTTP_STATUS_PRESETS = listOf(200, 204, 302)

private fun sanitizeHost(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    val hasSingleColon = t.count { it == ':' } == 1
    return if (hasSingleColon) t.substringBefore(':').trim() else t
}

internal class TextEditRequest(
    val title: String,
    val initial: String,
    val hint: String,
    val numeric: Boolean = false,
    val allowZero: Boolean = false,
    val onConfirm: (String) -> Unit
)

private fun numberEdit(
    title: String,
    value: Int?,
    allowZero: Boolean = false,
    onValue: (Int?) -> Unit
) = TextEditRequest(
    title = title,
    initial = value?.toString() ?: "",
    hint = "留空跟随默认",
    numeric = true,
    allowZero = allowZero,
    onConfirm = { raw ->
        val parsed = raw.toIntOrNull()?.takeIf { if (allowZero) it >= 0 else it > 0 }
        onValue(parsed)
    }
)

private fun textEdit(
    title: String,
    value: String?,
    hint: String,
    onValue: (String?) -> Unit
) = TextEditRequest(
    title = title,
    initial = value ?: "",
    hint = hint,
    onConfirm = { raw -> onValue(raw.trim().ifEmpty { null }) }
)

/**
 * Which editor fields can still matter for a rule, given where its traffic
 * leaves. Everything that cannot matter stays visible but greyed and inert.
 *
 * - Block: nothing is dialed, so DNS, TLS, fragmentation, timeouts, retries
 *   and caches are moot.
 * - WARP: the tunnel resolves and dials itself, so pinning and mapping are
 *   ignored and there is no ClientHello to fragment.
 * - Fragment details only apply while the ClientHello is record-fragmented:
 *   tls-rf, and always on NAT64 legs (they are fragmented whatever the mode).
 */
internal class RuleGates(
    val egress: String,
    val dns: Boolean,
    val tls: Boolean,
    val network: Boolean,
    val fragmentMode: Boolean,
    val fragmentDetails: Boolean,
    val mapping: Boolean
) {
    val blocked: Boolean get() = egress == "block"
    val warp: Boolean get() = egress == "warp"
}

/**
 * [defaultEgress] and [defaultDesync] are what the default policy resolves
 * to; a rule that follows the default inherits them.
 */
internal fun ruleGates(policy: Policy, defaultEgress: String, defaultDesync: String): RuleGates {
    val egress = egressOf(policy.mode, policy.nat64)
        .ifEmpty { defaultEgress }
        .ifEmpty { "direct" }
    val desync = desyncOf(policy.mode).ifEmpty { defaultDesync }
    val blocked = egress == "block"
    val warp = egress == "warp"
    val fragmentMode = !blocked && !warp
    val fragmenting = fragmentMode && (egress == "nat64" || desync == "tls-rf")
    return RuleGates(
        egress = egress,
        dns = !blocked,
        tls = !blocked,
        network = !blocked,
        fragmentMode = fragmentMode,
        fragmentDetails = fragmenting,
        mapping = !warp
    )
}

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
    var textEditRequest by remember { mutableStateOf<TextEditRequest?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var ruleDeleted by remember(ruleKey) { mutableStateOf(false) }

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

    val defaultEgress = egressOf(config.defaultPolicy.mode, config.defaultPolicy.nat64)
    val defaultDesync = desyncOf(config.defaultPolicy.mode).ifEmpty { "tls-rf" }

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
        RuleEditorContent(
            type = type,
            matchKey = matchKey,
            policy = policy,
            defaultEgress = defaultEgress,
            defaultDesync = defaultDesync,
            onMatchKeyChange = { matchKey = it },
            onPolicyChange = { policy = it },
            onEdit = { textEditRequest = it },
            modifier = Modifier
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        )
    }

    textEditRequest?.let { request ->
        TextEditDialog(
            request = request,
            onDismiss = { textEditRequest = null },
            onConfirm = { value ->
                request.onConfirm(value)
                textEditRequest = null
            }
        )
    }

    if (showDeleteDialog) {
        val deleteKey = persistedKey ?: ruleKey
        AlertDialog(
            shape = MaterialTheme.shapes.extraLarge,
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

/**
 * The editor body without navigation or persistence, so the screenshot tests
 * can render every state. The first card holds only what most rules need:
 * match, on/off, exit, UDP 443 and DNS. Everything else sits in the folded
 * "高级网络参数" card.
 */
@Composable
internal fun RuleEditorContent(
    type: String,
    matchKey: String,
    policy: Policy,
    defaultEgress: String,
    defaultDesync: String,
    onMatchKeyChange: (String) -> Unit,
    onPolicyChange: (Policy) -> Unit,
    onEdit: (TextEditRequest) -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    initiallyExpanded: Boolean = false
) {
    val egress = egressOf(policy.mode, policy.nat64)
    val desync = desyncOf(policy.mode)
    val gates = ruleGates(policy, defaultEgress, defaultDesync)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsCard {
            Column(modifier = Modifier.padding(16.dp)) {
                ValueRow(label = "匹配", value = matchKey) {
                    onEdit(
                        TextEditRequest(
                            title = "匹配",
                            initial = matchKey,
                            hint = if (type == "domain") "例如 *.bing.com" else "例如 1.2.3.0/24",
                            onConfirm = { raw ->
                                val trimmed = raw.trim()
                                if (trimmed.isNotEmpty()) onMatchKeyChange(trimmed)
                            }
                        )
                    )
                }
                SwitchRow(
                    title = "启用规则",
                    checked = policy.enabled != false,
                    onCheckedChange = { checked ->
                        onPolicyChange(policy.copy(enabled = if (checked) null else false))
                    }
                )

                CardDivider()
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
                        onPolicyChange(policy.copy(mode = mode, nat64 = nat64))
                    }
                )

                SectionCaption("UDP 443")
                LumineSegmentedControl(
                    options = UDP443_OPTIONS,
                    selected = when (policy.blockUdp443) {
                        true -> "block"
                        false -> "allow"
                        else -> "follow"
                    },
                    onSelect = { id ->
                        onPolicyChange(
                            policy.copy(
                                blockUdp443 = when (id) {
                                    "block" -> true
                                    "allow" -> false
                                    else -> null
                                }
                            )
                        )
                    }
                )

                SectionCaption("解析")
                OptionChips(
                    options = DNS_OPTIONS,
                    selected = policy.dnsMode ?: "",
                    onSelect = { id -> onPolicyChange(policy.copy(dnsMode = id.ifEmpty { null })) },
                    mono = false,
                    enabled = gates.dns
                )
            }
        }

        SettingsCard {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                CollapsibleSection(title = "高级网络参数", initiallyExpanded = initiallyExpanded) {
                    AdvancedParameters(
                        policy = policy,
                        egress = egress,
                        desync = desync,
                        gates = gates,
                        onPolicyChange = onPolicyChange,
                        onEdit = onEdit
                    )
                }
            }
        }
    }
}

@Composable
private fun AdvancedParameters(
    policy: Policy,
    egress: String,
    desync: String,
    gates: RuleGates,
    onPolicyChange: (Policy) -> Unit,
    onEdit: (TextEditRequest) -> Unit
) {
    Column(modifier = Modifier.padding(bottom = 12.dp)) {
        SectionCaption("嗅探覆盖")
        OptionChips(
            options = listOf("" to "跟随默认") + SNIFF_OPTIONS,
            selected = policy.sniffOverride ?: "",
            onSelect = { id -> onPolicyChange(policy.copy(sniffOverride = id.ifEmpty { null })) },
            mono = false
        )

        CardDivider()
        SectionCaption("钉住与映射")
        ValueRow(label = "钉住主机", value = policy.host, enabled = gates.mapping) {
            onEdit(
                textEdit("钉住主机", policy.host, "例如 cdn.example.com，多个中继用逗号分隔") { v ->
                    onPolicyChange(policy.copy(host = v?.let { sanitizeHost(it).ifEmpty { null } }))
                }
            )
        }
        ValueRow(label = "映射目标", value = policy.mapTo, enabled = gates.mapping) {
            onEdit(
                textEdit("映射目标", policy.mapTo, "例如 203.0.113.1") { v ->
                    onPolicyChange(policy.copy(mapTo = v))
                }
            )
        }
        if (gates.warp) {
            Row(
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "WARP 忽略自定义映射",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        SectionCaption("端口")
        PortChips(
            port = policy.port?.takeIf { it > 0 },
            onPort = { onPolicyChange(policy.copy(port = it)) },
            onEdit = onEdit
        )

        CardDivider()
        SectionCaption("TLS 最低版本")
        LumineSegmentedControl(
            options = TLS_MIN_OPTIONS,
            selected = when (policy.tls13Only) {
                true -> "tls13"
                false -> "tls12"
                else -> ""
            },
            onSelect = { id ->
                onPolicyChange(
                    policy.copy(
                        tls13Only = when (id) {
                            "tls13" -> true
                            "tls12" -> false
                            else -> null
                        }
                    )
                )
            },
            enabled = gates.tls
        )
        SectionCaption("HTTP 状态码")
        HttpStatusChips(
            status = policy.httpStatus?.takeIf { it > 0 },
            onStatus = { onPolicyChange(policy.copy(httpStatus = it)) }
        )

        CardDivider()
        SectionCaption("分片模式")
        OptionChips(
            options = DESYNC_OPTIONS,
            selected = desync,
            onSelect = { id ->
                val (mode, nat64) = encodeEgressDesync(egress, id)
                onPolicyChange(policy.copy(mode = mode, nat64 = nat64))
            },
            enabled = gates.fragmentMode
        )
        ValueRow(label = "记录数", value = policy.numRecords?.toString(), enabled = gates.fragmentDetails) {
            onEdit(numberEdit("记录数", policy.numRecords) { v -> onPolicyChange(policy.copy(numRecords = v)) })
        }
        ValueRow(label = "分段数", value = policy.numSegs?.toString(), enabled = gates.fragmentDetails) {
            onEdit(numberEdit("分段数", policy.numSegs) { v -> onPolicyChange(policy.copy(numSegs = v)) })
        }
        ValueRow(label = "发送间隔", value = policy.sendInterval, enabled = gates.fragmentDetails) {
            onEdit(
                textEdit("发送间隔", policy.sendInterval, "例如 10ms，留空跟随默认") { v ->
                    onPolicyChange(policy.copy(sendInterval = v))
                }
            )
        }
        ValueRow(label = "记录版本", value = policy.minorVer?.toString(), enabled = gates.fragmentDetails) {
            onEdit(
                numberEdit("记录版本", policy.minorVer, allowZero = true) { v ->
                    onPolicyChange(policy.copy(minorVer = v))
                }
            )
        }
        SwitchRow(
            title = "OOB 分片",
            checked = policy.oob == true,
            onCheckedChange = { onPolicyChange(policy.copy(oob = it)) },
            enabled = gates.fragmentDetails
        )
        SwitchRow(
            title = "OOB 扩展",
            checked = policy.oobEx == true,
            onCheckedChange = { onPolicyChange(policy.copy(oobEx = it)) },
            enabled = gates.fragmentDetails
        )
        SwitchRow(
            title = "等待 ACK",
            checked = policy.waitForAck == true,
            onCheckedChange = { onPolicyChange(policy.copy(waitForAck = it)) },
            enabled = gates.fragmentDetails
        )

        CardDivider()
        SectionCaption("假包")
        ValueRow(label = "假 TTL", value = policy.fakeTtl?.toString(), enabled = gates.network) {
            onEdit(numberEdit("假 TTL", policy.fakeTtl, allowZero = true) { v -> onPolicyChange(policy.copy(fakeTtl = v)) })
        }
        ValueRow(label = "假包休眠", value = policy.fakeSleep, enabled = gates.network) {
            onEdit(
                textEdit("假包休眠", policy.fakeSleep, "例如 50ms，留空跟随默认") { v ->
                    onPolicyChange(policy.copy(fakeSleep = v))
                }
            )
        }
        ValueRow(label = "最大 TTL", value = policy.maxTtl?.toString(), enabled = gates.network) {
            onEdit(numberEdit("最大 TTL", policy.maxTtl, allowZero = true) { v -> onPolicyChange(policy.copy(maxTtl = v)) })
        }

        CardDivider()
        SectionCaption("超时与重试")
        ValueRow(label = "连接超时", value = policy.connectTimeout, enabled = gates.network) {
            onEdit(
                textEdit("连接超时", policy.connectTimeout, "例如 10s，留空跟随默认") { v ->
                    onPolicyChange(policy.copy(connectTimeout = v))
                }
            )
        }
        ValueRow(label = "单次超时", value = policy.singleTimeout, enabled = gates.network) {
            onEdit(
                textEdit("单次超时", policy.singleTimeout, "例如 3s，留空跟随默认") { v ->
                    onPolicyChange(policy.copy(singleTimeout = v))
                }
            )
        }
        ValueRow(label = "尝试次数", value = policy.attempts?.toString(), enabled = gates.network) {
            onEdit(numberEdit("尝试次数", policy.attempts) { v -> onPolicyChange(policy.copy(attempts = v)) })
        }

        CardDivider()
        SectionCaption("缓存")
        ValueRow(label = "DNS 缓存", value = policy.dnsCacheTtl, enabled = gates.dns) {
            onEdit(
                textEdit("DNS 缓存", policy.dnsCacheTtl, "例如 5m，留空跟随默认") { v ->
                    onPolicyChange(policy.copy(dnsCacheTtl = v))
                }
            )
        }
        ValueRow(label = "TTL 缓存", value = policy.ttlCacheTtl, enabled = gates.network) {
            onEdit(
                textEdit("TTL 缓存", policy.ttlCacheTtl, "例如 5m，留空跟随默认") { v ->
                    onPolicyChange(policy.copy(ttlCacheTtl = v))
                }
            )
        }
        SwitchRow(
            title = "Reply-First",
            checked = policy.replyFirst == true,
            onCheckedChange = { onPolicyChange(policy.copy(replyFirst = it)) },
            enabled = gates.network
        )
    }
}

/** 443 / 80 / 全部 presets plus a custom number; 全部 is no override. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PortChips(port: Int?, onPort: (Int?) -> Unit, onEdit: (TextEditRequest) -> Unit) {
    val custom = port != null && port !in PORT_PRESETS
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PORT_PRESETS.forEach { preset ->
            LumineFilterChip(
                selected = port == preset,
                onClick = { onPort(preset) },
                label = preset.toString(),
                mono = true
            )
        }
        LumineFilterChip(
            selected = port == null,
            onClick = { onPort(null) },
            label = "全部"
        )
        LumineFilterChip(
            selected = custom,
            onClick = {
                onEdit(
                    TextEditRequest(
                        title = "端口",
                        initial = port?.toString() ?: "",
                        hint = "1 到 65535",
                        numeric = true,
                        onConfirm = { raw ->
                            val typed = raw.trim()
                            if (typed.isEmpty()) {
                                onPort(null)
                            } else {
                                typed.toIntOrNull()?.takeIf { it in 1..65535 }?.let(onPort)
                            }
                        }
                    )
                )
            },
            label = if (custom) port.toString() else "自定义",
            mono = custom
        )
    }
}

/** 200 / 204 / 302 presets; tapping the selected one clears it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HttpStatusChips(status: Int?, onStatus: (Int?) -> Unit) {
    val codes = if (status != null && status !in HTTP_STATUS_PRESETS) {
        HTTP_STATUS_PRESETS + status
    } else {
        HTTP_STATUS_PRESETS
    }
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        codes.forEach { code ->
            LumineFilterChip(
                selected = status == code,
                onClick = { onStatus(if (status == code) null else code) },
                label = code.toString(),
                mono = true
            )
        }
    }
}

@Composable
private fun CardDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 10.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    )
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
internal fun ValueRow(
    label: String,
    value: String?,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val dim = if (enabled) 1f else 0.38f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = dim)
        )
        Text(
            text = value?.takeIf { it.isNotEmpty() } ?: "—",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = dim),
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
internal fun TextEditDialog(
    request: TextEditRequest,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var value by remember(request) { mutableStateOf(request.initial) }
    AlertDialog(
        shape = MaterialTheme.shapes.extraLarge,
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
                shape = MaterialTheme.shapes.extraLarge,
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
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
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
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun OptionChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    optionEnabled: (String) -> Boolean = { true },
    mono: Boolean = true,
    enabled: Boolean = true
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (id, label) ->
            LumineFilterChip(
                selected = selected == id,
                enabled = enabled && optionEnabled(id),
                onClick = { onSelect(id) },
                label = label,
                mono = mono
            )
        }
    }
}
