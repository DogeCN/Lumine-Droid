package com.moi.lumine.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TopAppBar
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun RuleListScreen(navController: NavController, viewModel: ConfigViewModel) {
    val config by viewModel.currentConfig.collectAsState()
    val disabledRules by viewModel.disabledRuleKeys.collectAsState()
    val ruleList by viewModel.ruleListState.collectAsState()
    val searchText by viewModel.ruleSearchQuery.collectAsState()
    var showCreateDialog by remember { mutableStateOf(false) }
    var showDeleteSelected by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf("domain") }
    var selected by remember { mutableStateOf<Set<String>?>(null) }

    val domainRules = ruleList.domainRules
    val ipRules = ruleList.ipRules
    val currentRules = if (tab == "domain") domainRules else ipRules

    Scaffold(
        bottomBar = {
            TabRow(selectedTabIndex = if (tab == "domain") 0 else 1) {
                Tab(
                    selected = tab == "domain",
                    onClick = { tab = "domain" },
                    text = { Text("域名规则 (${domainRules.size})") }
                )
                Tab(
                    selected = tab == "ip",
                    onClick = { tab = "ip" },
                    text = { Text("IP 规则 (${ipRules.size})") }
                )
            }
        },
        topBar = {
            TopAppBar(
                title = { Text("分流规则") },
                navigationIcon = {
                    if (selected != null) {
                        IconButton(onClick = { selected = null }) {
                            Icon(Icons.Default.Close, contentDescription = "退出选择")
                        }
                    } else {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    val sel = selected
                    if (sel != null) {
                        val keys = sel.map { it.substringAfter(':') }
                        IconButton(onClick = { viewModel.setRulesEnabled(keys, true) }) {
                            Icon(Icons.Default.CheckCircle, contentDescription = "启用选中")
                        }
                        IconButton(onClick = { viewModel.setRulesEnabled(keys, false) }) {
                            Icon(Icons.Default.Block, contentDescription = "禁用选中")
                        }
                        IconButton(onClick = { viewModel.setRulesMode(keys, "warp") }) {
                            Icon(Icons.Default.Cloud, contentDescription = "设为 WARP 出口")
                        }
                        IconButton(onClick = { showDeleteSelected = true }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "删除选中",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    } else {
                        IconButton(onClick = { showCreateDialog = true }) {
                            Icon(Icons.Default.Add, contentDescription = "新建规则")
                        }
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
            OutlinedTextField(
                value = searchText,
                onValueChange = viewModel::setRuleSearchQuery,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text("搜索规则、分类或域名...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = MaterialTheme.shapes.large
            )

            val sel = selected

            if (currentRules.isEmpty()) {
                Text(
                    text = if (searchText.isNotBlank()) "未找到结果" else "暂无规则",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            } else {
                LazyVerticalStaggeredGrid(
                    columns = StaggeredGridCells.Fixed(2),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalItemSpacing = 8.dp
                ) {
                    items(currentRules, key = { "$tab:$it" }) { key ->
                        val policy = if (tab == "domain") {
                            config.domainPolicies[key] ?: Policy()
                        } else {
                            config.ipPolicies[key] ?: Policy()
                        }
                        val composite = "$tab:$key"
                        val isSel = sel?.contains(composite) == true
                        RuleCard(
                            ruleKey = key,
                            policy = policy,
                            defaultPolicy = config.defaultPolicy,
                            enabled = key !in disabledRules,
                            selected = isSel,
                            onClick = {
                                val cur = selected
                                if (cur != null) {
                                    val next = if (composite in cur) cur - composite else cur + composite
                                    selected = next.takeIf { it.isNotEmpty() }
                                } else {
                                    viewModel.setEditingRule(key)
                                    navController.navigate(Screen.RuleDetail.createRoute(tab))
                                }
                            },
                            onLongClick = { selected = setOf(composite) }
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateRuleDialog(
            type = tab,
            onDismiss = { showCreateDialog = false },
            onConfirm = { key ->
                viewModel.setEditingRule(key)
                showCreateDialog = false
                navController.navigate(Screen.RuleDetail.createRoute(tab))
            }
        )
    }

    if (showDeleteSelected) {
        val sel = selected ?: emptySet()
        AlertDialog(
            onDismissRequest = { showDeleteSelected = false },
            title = { Text("删除规则") },
            text = { Text("删除选中的 ${sel.size} 条规则？") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteRules(sel.map { it.substringAfter(':') })
                    selected = null
                    showDeleteSelected = false
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteSelected = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun CreateRuleDialog(
    type: String,
    onDismiss: () -> Unit,
    onConfirm: (key: String) -> Unit
) {
    var ruleKey by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建规则") },
        text = {
            OutlinedTextField(
                value = ruleKey,
                onValueChange = { ruleKey = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(if (type == "domain") "域名匹配" else "IP/CIDR") },
                placeholder = { Text(if (type == "domain") "例如 *.bing.com" else "例如 1.2.3.0/24") },
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(ruleKey.trim()) },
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
private fun PolicyBadge(label: String, accent: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (accent) scheme.primaryContainer else scheme.tertiaryContainer
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (accent) scheme.onPrimaryContainer else scheme.onTertiaryContainer,
            maxLines = 1
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RuleCard(
    ruleKey: String,
    policy: Policy,
    defaultPolicy: Policy,
    enabled: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val effectiveNat64 = policy.nat64 ?: defaultPolicy.nat64 ?: false
    val effectiveMode = policy.mode ?: defaultPolicy.mode
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selected) {
                    Modifier.border(2.dp, scheme.primary, MaterialTheme.shapes.extraLarge)
                } else {
                    Modifier
                }
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (enabled) scheme.primaryContainer else scheme.surfaceContainerHigh
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = ruleKey,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) scheme.onPrimaryContainer else scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (effectiveNat64 || effectiveMode == "tls-rf" || effectiveMode == "warp") {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (effectiveNat64) PolicyBadge("NAT64")
                    if (effectiveMode == "tls-rf") PolicyBadge("TLS-RF")
                    if (effectiveMode == "warp") PolicyBadge("WARP", accent = true)
                }
            }
        }
    }
}
