package com.moi.lumine.ui.screens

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.Policy
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.SectionHeader


private fun sanitizeHost(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    val hasSingleColon = t.count { it == ':' } == 1
    return if (hasSingleColon) t.substringBefore(':').trim() else t
}

private val MODE_OPTIONS = listOf(
    "tls-rf" to "TLS 分片",
    "direct" to "透传",
    "warp" to "WARP 出口",
    "raw" to "原始直连",
    "ttl-d" to "TTL 探测",
    "block" to "阻断"
)

private val DNS_OPTIONS = listOf(
    "" to "默认",
    "prefer_ipv4" to "IPv4 优先",
    "ipv4_only" to "仅 IPv4",
    "prefer_ipv6" to "IPv6 优先",
    "ipv6_only" to "仅 IPv6"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleEditorScreen(navController: NavController, viewModel: ConfigViewModel, type: String) {
    val config by viewModel.currentConfig.collectAsState()
    val disabledRules by viewModel.disabledRuleKeys.collectAsState()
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

    var enabled by remember(ruleKey) { mutableStateOf(ruleKey !in disabledRules) }
    var mode by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.mode ?: "tls-rf") }
    var host by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.host ?: "") }
    var mapTo by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.mapTo ?: "") }
    var tls13Only by remember(ruleKey, initialPolicy) { mutableStateOf(initialPolicy.tls13Only ?: false) }
    var nat64Enabled by remember(ruleKey, initialPolicy) {
        // The switch shows the effective value: this rule's own choice
        // if set, otherwise default_policy's, otherwise off.
        mutableStateOf(initialPolicy.nat64 ?: config.defaultPolicy.nat64 ?: false)
    }
    var dnsMode by remember(ruleKey, initialPolicy) {
        mutableStateOf(initialPolicy.dnsMode ?: "")
    }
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

    fun save() {
        val newKey = editableRuleKey.trim()
        if (newKey.isEmpty()) return
        val updatedPolicy = initialPolicy.copy(
            mode = mode,
            host = sanitizeHost(host).ifEmpty { null },
            mapTo = mapTo.ifEmpty { null },
            dnsMode = dnsMode.ifEmpty { null },
            tls13Only = tls13Only,
            nat64 = nat64Enabled,
            numRecords = numRecordsText.toIntOrNull()?.takeIf { it > 0 },
            numSegs = numSegsText.toIntOrNull()?.takeIf { it > 0 },
            oob = oob,
            waitForAck = waitForAck
        )
        viewModel.saveRule(type, ruleKey, newKey, updatedPolicy)
        viewModel.setRuleEnabled(newKey, enabled)
    }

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
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (!isNewRule) {
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                    IconButton(onClick = {
                        save()
                        navController.popBackStack()
                    }) {
                        Icon(Icons.Default.Save, contentDescription = "Save")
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
                        OutlinedTextField(
                            value = editableRuleKey,
                            onValueChange = { editableRuleKey = it },
                            label = { Text("匹配") },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                Text(
                                    if (type == "domain") "例如 *.bing.com" else "例如 1.2.3.0/24"
                                )
                            },
                            singleLine = true
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        SwitchRow(
                            title = "启用规则",
                            checked = enabled,
                            onCheckedChange = { enabled = it }
                        )
                    }
                }
            }

            item {
                SectionHeader(text = "代理模式")
            }
            item {
                SettingsCard {
                    OptionChips(
                        options = MODE_OPTIONS,
                        selected = if (mode == "transparent") "direct" else mode,
                        onSelect = { mode = it }
                    )
                }
            }

            item {
                SectionHeader(text = "上游")
            }
            item {
                SettingsCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            label = { Text("上游") },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("留空直连，或 IP / 域名") },
                            singleLine = true
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedTextField(
                            value = mapTo,
                            onValueChange = { mapTo = it },
                            label = { Text("映射") },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("例如 127.0.0.1:8080") },
                            singleLine = true
                        )
                    }
                }
            }

            item {
                SectionHeader(text = "解析")
            }
            item {
                SettingsCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        OptionChips(
                            options = DNS_OPTIONS,
                            selected = dnsMode,
                            onSelect = { dnsMode = it },
                            optionEnabled = { id ->
                                val needsV6 = id == "prefer_ipv6" || id == "ipv6_only"
                                !needsV6 || ipv6Available
                            },
                            mono = false
                        )
                        SwitchRow(
                            title = "NAT64",
                            checked = nat64Enabled,
                            onCheckedChange = { nat64Enabled = it }
                        )
                        SwitchRow(
                            title = "仅限 TLS 1.3",
                            checked = tls13Only,
                            onCheckedChange = { tls13Only = it }
                        )
                    }
                }
            }

            item {
                SectionHeader(text = "高级参数")
            }
            item {
                SettingsCard {
                    Column(modifier = Modifier.padding(16.dp)) {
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
                        SwitchRow(
                            title = "OOB 分片",
                            checked = oob,
                            onCheckedChange = { oob = it }
                        )
                        SwitchRow(
                            title = "等待 ACK",
                            checked = waitForAck,
                            onCheckedChange = { waitForAck = it }
                        )
                    }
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

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        content()
    }
}

@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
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
private fun OptionChips(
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
