package com.moi.lumine.ui.screens

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import com.moi.lumine.ui.components.BrushController
import com.moi.lumine.ui.components.selectionBrush
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.withFrameNanos

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun RuleListScreen(navController: NavController, viewModel: ConfigViewModel) {
    val config by viewModel.currentConfig.collectAsState()
    val ruleList by viewModel.ruleListState.collectAsState()
    val searchText by viewModel.ruleSearchQuery.collectAsState()
    var showCreateDialog by remember { mutableStateOf(false) }
    var showDeleteSelected by remember { mutableStateOf(false) }
    val pagerState = rememberPagerState(initialPage = viewModel.ruleListPage, pageCount = { 2 })
    LaunchedEffect(pagerState.currentPage) { viewModel.ruleListPage = pagerState.currentPage }
    val tab = if (pagerState.currentPage == 0) "domain" else "ip"
    var selected by remember { mutableStateOf<Set<String>?>(null) }
    // Defer the pager's first composition by one frame after the
    // rule lists are ready so the heavy staggered-grid measure
    // does not land on the navigation transition frame.
    var pagerReady by remember { mutableStateOf(false) }
    LaunchedEffect(ruleList.ready) {
        if (ruleList.ready) {
            withFrameNanos { }
            pagerReady = true
        }
    }

    val domainRules = ruleList.domainRules
    val ipRules = ruleList.ipRules

    Scaffold(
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
                        IconButton(onClick = {
                            viewModel.setRulesEnabled(keys, true)
                            selected = null
                        }) {
                            Icon(Icons.Default.CheckCircle, contentDescription = "启用选中")
                        }
                        IconButton(onClick = {
                            viewModel.setRulesEnabled(keys, false)
                            selected = null
                        }) {
                            Icon(Icons.Default.Block, contentDescription = "禁用选中")
                        }
                        IconButton(onClick = {
                            viewModel.setRulesMode(keys, "warp")
                            selected = null
                        }) {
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
                placeholder = { Text("搜索规则") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = MaterialTheme.shapes.large
            )

            RulePageTabs(
                pagerState = pagerState,
                domainCount = domainRules.size,
                ipCount = ipRules.size
            )

            if (!ruleList.ready || !pagerReady) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp
                    )
                }
            } else HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f),
                beyondViewportPageCount = 0,
                userScrollEnabled = selected == null,
                flingBehavior = PagerDefaults.flingBehavior(
                    state = pagerState,
                    snapPositionalThreshold = 0.5f
                )
            ) { page ->
                if (page == 0) {
                    RulePage(
                        tab = "domain",
                        rules = domainRules,
                        searchActive = searchText.isNotBlank(),
                        selected = selected,
                        onSelectedChange = { selected = it },
                        onOpenRule = { key ->
                            viewModel.setEditingRule(key)
                            navController.navigate(Screen.RuleDetail.createRoute("domain"))
                        },
                        rulePolicyOf = { key -> config.domainPolicies[key] }
                    )
                } else {
                    RulePage(
                        tab = "ip",
                        rules = ipRules,
                        searchActive = searchText.isNotBlank(),
                        selected = selected,
                        onSelectedChange = { selected = it },
                        onOpenRule = { key ->
                            viewModel.setEditingRule(key)
                            navController.navigate(Screen.RuleDetail.createRoute("ip"))
                        },
                        rulePolicyOf = { key -> config.ipPolicies[key] }
                    )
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
                singleLine = false,
                minLines = 4,
                maxLines = 8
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RuleCard(
    ruleKey: String,
    enabled: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = modifier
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
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = ruleKey,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = 0.6f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RulePageTabs(
    pagerState: PagerState,
    domainCount: Int,
    ipCount: Int
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
    val onSecondaryContainer = MaterialTheme.colorScheme.onSecondaryContainer
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val scope = rememberCoroutineScope()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val pages = listOf("域名规则 ($domainCount)", "IP 规则 ($ipCount)")
        pages.forEachIndexed { index, title ->
            val isCurrent = pagerState.currentPage == index
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(MaterialTheme.shapes.large)
                    .background(if (isCurrent) secondaryContainer else surfaceVariant)
                    .then(
                        if (isCurrent) {
                            Modifier.border(1.dp, primary, MaterialTheme.shapes.large)
                        } else {
                            Modifier
                        }
                    )
                    .clickable { scope.launch { pagerState.animateScrollToPage(index) } }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isCurrent) onSecondaryContainer else onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RulePage(
    tab: String,
    rules: List<String>,
    searchActive: Boolean,
    selected: Set<String>?,
    onSelectedChange: (Set<String>?) -> Unit,
    onOpenRule: (String) -> Unit,
    rulePolicyOf: (String) -> com.moi.lumine.model.Policy?
) {
    if (rules.isEmpty()) {
        Text(
            text = if (searchActive) "未找到结果" else "暂无规则",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp)
        )
        return
    }

    val currentRules by rememberUpdatedState(rules)
    val currentSelected by rememberUpdatedState(selected)
    val currentOnSelectedChange by rememberUpdatedState(onSelectedChange)
    val currentOnOpenRule by rememberUpdatedState(onOpenRule)
    val gridState = rememberLazyStaggeredGridState()
    val brush = remember {
        BrushController<String>(
            rects = {
                gridState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                    currentRules.getOrNull(info.index)?.let { rule ->
                        "$tab:$rule" to Rect(
                            (info.offset.x - 4).toFloat(),
                            (info.offset.y - 4).toFloat(),
                            (info.offset.x + info.size.width + 4).toFloat(),
                            (info.offset.y + info.size.height + 4).toFloat()
                        )
                    }
                }
            },
            selected = { currentSelected },
            onChange = { currentOnSelectedChange(it) }
        )
    }

    LazyVerticalStaggeredGrid(
        state = gridState,
        columns = StaggeredGridCells.Fixed(2),
        modifier = Modifier
            .fillMaxSize()
            .selectionBrush(brush),
        userScrollEnabled = selected == null,
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalItemSpacing = 8.dp
    ) {
        items(rules, key = { "$tab:$it" }) { key ->
            val composite = "$tab:$key"
            // Stable per-key callbacks: fresh lambdas every recompose
            // would defeat RuleCard skipping and re-measure the whole
            // page on each search keystroke / selection change.
            val onRuleClick = remember(composite) {
                {
                    val cur = currentSelected
                    if (cur != null) {
                        val next = if (composite in cur) cur - composite else cur + composite
                        currentOnSelectedChange(next.takeIf { it.isNotEmpty() })
                    } else {
                        currentOnOpenRule(key)
                    }
                }
            }
            val onRuleLongClick = remember(composite) {
                { currentOnSelectedChange(setOf(composite)) }
            }
            RuleCard(
                ruleKey = key,
                enabled = rulePolicyOf(key)?.enabled != false,
                selected = currentSelected?.contains(composite) == true,
                onClick = onRuleClick,
                onLongClick = onRuleLongClick
            )
        }
    }
}
