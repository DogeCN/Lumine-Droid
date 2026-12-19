package com.moi.lumine.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.Policy
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import com.moi.lumine.ui.components.RadioOptionRow
import com.moi.lumine.ui.components.SectionHeader

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleListScreen(navController: NavController, viewModel: ConfigViewModel) {
    val config by viewModel.currentConfig.collectAsState()
    val selectedConfig by viewModel.selectedConfigDisplayName.collectAsState()
    val disabledRules by viewModel.disabledRuleKeys.collectAsState()
    val ruleList by viewModel.ruleListState.collectAsState()
    var searchText by remember { mutableStateOf("") }
    var showCreateDialog by remember { mutableStateOf(false) }

    val domainRules = ruleList.domainRules
    val ipRules = ruleList.ipRules

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("网站规则")
                        Text(
                            text = selectedConfig,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showCreateDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = "New Rule")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            TextField(
                value = searchText,
                onValueChange = {
                    searchText = it
                    viewModel.setRuleSearchQuery(it)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text("搜索规则、分类或域名...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = MaterialTheme.shapes.large
            )

            LazyColumn(modifier = Modifier.weight(1f)) {
                if (domainRules.isEmpty() && ipRules.isEmpty()) {
                    item(key = "empty-results") {
                        Text(
                            text = "未找到结果",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
                item(key = "domain-section") {
                    SectionHeader(
                        text = "域名规则 (${domainRules.size})",
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)
                    )
                }
                items(items = domainRules, key = { "domain:$it" }) { key ->
                    RuleItem(
                        key = key,
                        type = "domain",
                        policy = config.domainPolicies[key] ?: Policy(),
                        defaultPolicy = config.defaultPolicy,
                        globalBlockUdp443 = config.blockUdp443,
                        enabled = key !in disabledRules,
                        onToggle = { enabled -> viewModel.setRuleEnabled(key, enabled) },
                        onClick = {
                            viewModel.setEditingRule(key)
                            navController.navigate(Screen.RuleDetail.createRoute("domain"))
                        }
                    )
                }

                item(key = "ip-section") {
                    SectionHeader(
                        text = "IP 规则 (${ipRules.size})",
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                    )
                }
                items(items = ipRules, key = { "ip:$it" }) { key ->
                    RuleItem(
                        key = key,
                        type = "ip",
                        policy = config.ipPolicies[key] ?: Policy(),
                        defaultPolicy = config.defaultPolicy,
                        globalBlockUdp443 = config.blockUdp443,
                        enabled = key !in disabledRules,
                        onToggle = { enabled -> viewModel.setRuleEnabled(key, enabled) },
                        onClick = {
                            viewModel.setEditingRule(key)
                            navController.navigate(Screen.RuleDetail.createRoute("ip"))
                        }
                    )
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateRuleDialog(
            onDismiss = { showCreateDialog = false },
            onConfirm = { type, key ->
                viewModel.setEditingRule(key)
                showCreateDialog = false
                navController.navigate(Screen.RuleDetail.createRoute(type))
            }
        )
    }
}

@Composable
private fun CreateRuleDialog(
    onDismiss: () -> Unit,
    onConfirm: (type: String, key: String) -> Unit
) {
    var selectedType by remember { mutableStateOf("domain") }
    var ruleKey by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建规则") },
        text = {
            Column {
                RadioOptionRow(
                    label = "域名规则",
                    selected = selectedType == "domain",
                    onClick = { selectedType = "domain" },
                    description = "按域名匹配，例如 *.bing.com"
                )
                RadioOptionRow(
                    label = "IP 规则",
                    selected = selectedType == "ip",
                    onClick = { selectedType = "ip" },
                    description = "按 IP/CIDR 匹配，例如 1.2.3.0/24"
                )
                TextField(
                    value = ruleKey,
                    onValueChange = { ruleKey = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    label = { Text(if (selectedType == "domain") "域名匹配" else "IP/CIDR") },
                    placeholder = { Text(if (selectedType == "domain") "例如 *.bing.com" else "例如 1.2.3.0/24") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(selectedType, ruleKey.trim()) },
                enabled = ruleKey.isNotBlank()
            ) {
                Text("继续")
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
private fun PolicyBadge(label: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.tertiaryContainer
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            maxLines = 1
        )
    }
}

@Composable
fun RuleItem(
    key: String,
    type: String,
    policy: Policy,
    defaultPolicy: Policy,
    globalBlockUdp443: Boolean?,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit
) {
    val isDomain = type == "domain"
    ListItem(
        headlineContent = {
            Text(
                text = key,
                maxLines = 1,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        supportingContent = {
            Column {
                Text(
                    text = if (isDomain) "域名规则" else "IP/CIDR",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                val effectiveNat64 = policy.nat64Prefix ?: defaultPolicy.nat64Prefix
                val effectiveMode = policy.mode ?: defaultPolicy.mode
                val effectiveBlockUdp443 = policy.blockUdp443
                    ?: defaultPolicy.blockUdp443
                    ?: globalBlockUdp443
                if (!effectiveNat64.isNullOrBlank() || effectiveMode == "tls-rf" || effectiveBlockUdp443 == true) {
                    Row(
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!effectiveNat64.isNullOrBlank()) PolicyBadge("NAT64")
                        if (effectiveMode == "tls-rf") PolicyBadge("TLS-RF")
                        if (effectiveBlockUdp443 == true) PolicyBadge("Block UDP 443")
                    }
                }
            }
        },
        leadingContent = {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isDomain) Icons.Default.Language else Icons.Default.Dns,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        },
        trailingContent = {
            Switch(
                checked = enabled,
                onCheckedChange = onToggle
            )
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    )
    HorizontalDivider(
        modifier = Modifier.padding(start = 72.dp, end = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}
