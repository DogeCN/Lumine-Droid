package com.moi.lumine.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.model.Policy
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import com.moi.lumine.ui.components.RadioOptionRow

@Composable
fun RuleListContent(
    navController: NavController,
    viewModel: ConfigViewModel,
    modifier: Modifier = Modifier,
    nat64Only: Boolean = false,
    onNat64FilterChange: ((Boolean) -> Unit)? = null
) {
    val config by viewModel.currentConfig.collectAsState()
    val disabledRules by viewModel.disabledRuleKeys.collectAsState()
    val ruleList by viewModel.ruleListState.collectAsState()
    val searchText by viewModel.ruleSearchQuery.collectAsState()
    var showCreateDialog by remember { mutableStateOf(false) }
    fun hasNat64(policy: Policy?): Boolean {
        val rulePrefix = policy?.nat64Prefix
        if (rulePrefix.equals("off", ignoreCase = true) || rulePrefix.equals("none", ignoreCase = true)) return false
        val defaultPrefix = config.defaultPolicy.nat64Prefix
        return !rulePrefix.isNullOrBlank() || (!defaultPrefix.isNullOrBlank() && !defaultPrefix.equals("off", true) && !defaultPrefix.equals("none", true))
    }
    val domainRules = ruleList.domainRules.filter { key -> !nat64Only || hasNat64(config.domainPolicies[key]) }
    val ipRules = ruleList.ipRules.filter { key -> !nat64Only || hasNat64(config.ipPolicies[key]) }

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextField(
                value = searchText,
                onValueChange = viewModel::setRuleSearchQuery,
                modifier = Modifier.weight(1f),
                placeholder = { Text("搜索规则或域名") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(22.dp)
            )
            IconButton(onClick = { showCreateDialog = true }) {
                Icon(Icons.Default.Add, contentDescription = "新建规则", tint = MaterialTheme.colorScheme.primary)
            }
        }
        if (nat64Only) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("仅看 NAT64 规则", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                TextButton(onClick = { onNat64FilterChange?.invoke(false) }) { Text("清除筛选") }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (domainRules.isEmpty() && ipRules.isEmpty()) {
                item { Text(if (nat64Only) "未找到 NAT64 规则" else "未找到规则", modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (domainRules.isNotEmpty()) item { RuleGroupHeader("域名规则", domainRules.size) }
            items(domainRules, key = { "domain:$it" }) { key ->
                RuleCard(
                    key = key,
                    type = "domain",
                    policy = config.domainPolicies[key] ?: Policy(),
                    defaultPolicy = config.defaultPolicy,
                    enabled = key !in disabledRules,
                    onToggle = { viewModel.setRuleEnabled(key, it) },
                    onClick = {
                        viewModel.setEditingRule(key)
                        navController.navigate(Screen.RuleDetail.createRoute("domain"))
                    }
                )
            }
            if (ipRules.isNotEmpty()) item { RuleGroupHeader("IP 规则", ipRules.size) }
            items(ipRules, key = { "ip:$it" }) { key ->
                RuleCard(
                    key = key,
                    type = "ip",
                    policy = config.ipPolicies[key] ?: Policy(),
                    defaultPolicy = config.defaultPolicy,
                    enabled = key !in disabledRules,
                    onToggle = { viewModel.setRuleEnabled(key, it) },
                    onClick = {
                        viewModel.setEditingRule(key)
                        navController.navigate(Screen.RuleDetail.createRoute("ip"))
                    }
                )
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
private fun RuleGroupHeader(title: String, count: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        Text("  $count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RuleCard(
    key: String,
    type: String,
    policy: Policy,
    defaultPolicy: Policy,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit
) {
    val isDomain = type == "domain"
    val domains = remember(key) { key.split(Regex("[;,\\s]+" )).filter(String::isNotBlank) }
    val title = if (isDomain && domains.isNotEmpty()) domains.first().removePrefix("+.").removePrefix("*.") else key
    val displayTitle = if (isDomain && domains.size > 1) "$title 等 ${domains.size} 个域名" else title
    val ruleNat64Off = policy.nat64Prefix.equals("off", ignoreCase = true) || policy.nat64Prefix.equals("none", ignoreCase = true)
    val effectiveNat64 = when {
        ruleNat64Off -> null
        !policy.nat64Prefix.isNullOrBlank() -> policy.nat64Prefix
        else -> defaultPolicy.nat64Prefix?.takeUnless { it.equals("off", true) || it.equals("none", true) }
    }
    val mode = policy.mode ?: defaultPolicy.mode
    val action = when {
        !effectiveNat64.isNullOrBlank() -> "NAT64"
        mode.equals("tls-rf", ignoreCase = true) -> "TLS-RF"
        mode.equals("direct", ignoreCase = true) || mode.isNullOrBlank() -> "直连"
        else -> mode.uppercase()
    }
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(Modifier.size(38.dp), shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                Icon(
                    if (isDomain) Icons.Default.Language else Icons.Default.Dns,
                    contentDescription = null,
                    modifier = Modifier.padding(9.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(displayTitle, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (action == "NAT64") MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            action,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (action == "NAT64") MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    Text(if (isDomain) "域名" else "IP/CIDR", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Switch(checked = enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun CreateRuleDialog(onDismiss: () -> Unit, onConfirm: (type: String, key: String) -> Unit) {
    var selectedType by remember { mutableStateOf("domain") }
    var ruleKey by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建规则") },
        text = {
            Column {
                RadioOptionRow("域名规则", selectedType == "domain", { selectedType = "domain" }, description = "按域名匹配，例如 *.example.com")
                RadioOptionRow("IP 规则", selectedType == "ip", { selectedType = "ip" }, description = "按 IP/CIDR 匹配，例如 1.2.3.0/24")
                TextField(
                    value = ruleKey,
                    onValueChange = { ruleKey = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    label = { Text(if (selectedType == "domain") "域名匹配" else "IP/CIDR") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selectedType, ruleKey.trim()) }, enabled = ruleKey.isNotBlank()) { Text("继续") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
