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
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.Policy
import com.moi.lumine.model.desyncOf
import com.moi.lumine.model.egressOf
import com.moi.lumine.model.encodeEgressDesync
import com.moi.lumine.ui.ConfigViewModel



// Two orthogonal dimensions, stored as the (mode, nat64) pair — see
// egressOf/encodeEgressDesync in the model. Each dimension can
// independently follow the default policy; an explicit choice is
// honored as-is and runtime learning applies below it.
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

    var enabled by remember(ruleKey, initialPolicy) {
        mutableStateOf(initialPolicy.enabled != false)
    }
    var egress by remember(ruleKey, initialPolicy) {
        mutableStateOf(egressOf(initialPolicy.mode, initialPolicy.nat64))
    }
    var desync by remember(ruleKey, initialPolicy) {
        mutableStateOf(desyncOf(initialPolicy.mode))
    }
    var editableRuleKey by remember(ruleKey) { mutableStateOf(ruleKey) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    fun save() {
        val newKey = editableRuleKey.trim()
        if (newKey.isEmpty()) return
        val (mode, nat64) = encodeEgressDesync(egress, desync)
        val updatedPolicy = Policy(
            mode = mode,
            nat64 = nat64,
            enabled = if (enabled) null else false
        )
        viewModel.saveRule(type, ruleKey, newKey, updatedPolicy)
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
                        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                        Text(
                            text = "出口",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OptionChips(
                            options = EGRESS_OPTIONS,
                            selected = egress,
                            onSelect = { id ->
                                egress = id
                                // An explicit non-WARP/block egress needs a
                                // concrete interference strategy; the
                                // single mode field cannot inherit it.
                                if ((id == "direct" || id == "nat64") && desync.isEmpty()) {
                                    desync = "raw"
                                }
                            }
                        )
                        Text(
                            text = "干扰策略",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OptionChips(
                            options = DESYNC_OPTIONS,
                            selected = desync,
                            onSelect = { desync = it },
                            optionEnabled = { egress != "warp" && egress != "block" }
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
