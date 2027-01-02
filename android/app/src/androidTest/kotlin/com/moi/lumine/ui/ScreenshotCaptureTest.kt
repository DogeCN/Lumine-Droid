package com.moi.lumine.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items as staggeredItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.moi.lumine.model.DnsUpstream
import com.moi.lumine.model.ConnAuditEntry
import com.moi.lumine.model.ConnFilter
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import com.moi.lumine.RuntimeLogEntry
import com.moi.lumine.RuntimeLogLevel
import com.moi.lumine.ui.screens.AppExitState
import com.moi.lumine.ui.screens.DnsNodeCard
import com.moi.lumine.ui.screens.HomeMenuGrid
import com.moi.lumine.ui.screens.LearnMonitorContent
import com.moi.lumine.ui.screens.LearnMonitorTopBar
import com.moi.lumine.ui.screens.LogContent
import com.moi.lumine.ui.screens.Nat64Profile
import com.moi.lumine.ui.screens.Nat64ProfileCard
import com.moi.lumine.ui.screens.OptionChips
import com.moi.lumine.ui.screens.RoutingAppGrid
import com.moi.lumine.ui.screens.RoutingAppCard
import com.moi.lumine.ui.screens.RoutingAppInfo
import com.moi.lumine.ui.screens.RuleCard
import com.moi.lumine.ui.screens.RuleEditorContent
import com.moi.lumine.ui.screens.RulePage
import com.moi.lumine.ui.screens.RuleSelectionTopBar
import com.moi.lumine.ui.screens.SectionCaption
import com.moi.lumine.ui.screens.SettingsCard
import com.moi.lumine.ui.screens.SettingsContent
import com.moi.lumine.ui.screens.StatusCard
import com.moi.lumine.ui.screens.SwitchRow
import com.moi.lumine.ui.screens.ValueRow
import com.moi.lumine.ui.components.LumineSegmentedControl
import com.moi.lumine.ui.screens.VIEW_CONN
import com.moi.lumine.ui.screens.VIEW_LOG
import com.moi.lumine.ui.theme.LumineTheme
import com.moi.lumine.ui.theme.ThemeMode
import com.moi.lumine.ui.theme.ThemeSettings
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import java.io.File
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator visual checks. Each test captures the real components into the
 * debug app's files directory; CI pulls those PNGs as an artifact. These are
 * visual review captures, not golden-image assertions.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotCaptureTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun capture(
        name: String,
        dark: Boolean = false,
        dynamicColor: Boolean = false,
        amoled: Boolean = false,
        content: @Composable () -> Unit
    ) {
        val activity = composeRule.activity
        composeRule.setContent {
            LumineTheme(darkTheme = dark, dynamicColor = dynamicColor, amoled = amoled) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                        content()
                    }
                }
            }
        }
        composeRule.waitForIdle()
        writeScreenshot(activity, name)
    }

    private fun writeScreenshot(activity: ComponentActivity, name: String) {
        val decor = activity.window.decorView
        val width = decor.width
        val height = decor.height
        check(width > 0 && height > 0) { "decorView has no size" }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            decor.draw(Canvas(bitmap))
            val dirs = listOfNotNull(
                activity.filesDir?.let { File(it, "screenshots") },
                activity.getExternalFilesDir(null)?.let { File(it, "screenshots") }
            )
            var wrote = false
            for (dir in dirs) {
                runCatching {
                    dir.mkdirs()
                    File(dir, "$name.png").outputStream().use { out ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                            "PNG compress failed"
                        }
                    }
                    wrote = true
                }
            }
            check(wrote) { "no writable screenshots dir" }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun captureRuleCardEnabled() {
        capture("rule_card_enabled") {
            RuleCard("*.example.com", enabled = true, selected = false, onClick = {}, onLongClick = {})
        }
    }

    @Test
    fun captureRuleCardDisabledSelected() {
        capture("rule_card_disabled_selected") {
            RuleCard(
                "very.long.domain.name.that.keeps.going.example.com",
                enabled = false,
                selected = true,
                onClick = {},
                onLongClick = {}
            )
        }
    }

    @Test
    fun captureDnsCardOk() {
        capture("dns_card_ok") {
            DnsNodeCard(
                upstream = DnsUpstream("https", "https://dns.example.com/dns-query"),
                typeLabel = "Cloudflare DoH",
                result = "12 ms",
                dragHandleModifier = Modifier,
                onClick = {}
            )
        }
    }

    @Test
    fun captureDnsCardFail() {
        capture("dns_card_fail") {
            DnsNodeCard(
                upstream = DnsUpstream("udp", "203.0.113.1:53"),
                typeLabel = "UDP",
                result = "连接失败：i/o timeout",
                dragHandleModifier = Modifier,
                onClick = {}
            )
        }
    }

    @Test
    fun captureNat64Card() {
        capture("nat64_card") {
            Nat64ProfileCard(
                profile = Nat64Profile("64:ff9b:1::/48", "主网关", "64:ff9b:1::/48"),
                resultLabel = "8 ms",
                testing = false,
                dragHandleModifier = Modifier,
                onClick = {}
            )
        }
    }

    @Test
    fun captureEditorSample() {
        capture("editor_sample") {
            SettingsCard {
                Column(modifier = Modifier.padding(16.dp)) {
                    ValueRow(label = "匹配", value = "*.bing.com") {}
                    SwitchRow(title = "启用规则", checked = true, onCheckedChange = {})
                    SectionCaption("出口策略")
                    OptionChips(
                        options = listOf(
                            "" to "跟随默认",
                            "direct" to "直连",
                            "warp" to "WARP",
                            "nat64" to "NAT64",
                            "block" to "阻断"
                        ),
                        selected = "warp",
                        onSelect = {}
                    )
                    ValueRow(label = "端口", value = null) {}
                }
            }
        }
    }

    @Test
    fun captureStatusCardConnected() {
        capture("status_card_connected") {
            StatusCard(true, "代理运行中", isBusy = false, onClick = {})
        }
    }

    @Test
    fun captureStatusCardIdle() {
        capture("status_card_idle") {
            StatusCard(false, "点此启动服务", isBusy = false, onClick = {})
        }
    }

    @Test
    fun captureDnsCardDark() {
        capture("dns_card_dark", dark = true) {
            DnsNodeCard(
                upstream = DnsUpstream("https", "https://dns.example.com/dns-query"),
                typeLabel = "Cloudflare DoH",
                result = "12 ms",
                dragHandleModifier = Modifier,
                onClick = {}
            )
        }
    }

    @Test
    fun captureDnsCardDynamicLight() {
        capture("dns_card_dynamic_light", dynamicColor = true) {
            DnsNodeCard(
                upstream = DnsUpstream("https", "https://dns.example.com/dns-query"),
                typeLabel = "Cloudflare DoH",
                result = "12 ms",
                dragHandleModifier = Modifier,
                onClick = {}
            )
        }
    }

    @Test
    fun captureDnsCardDynamicDark() {
        capture("dns_card_dynamic_dark", dark = true, dynamicColor = true) {
            DnsNodeCard(
                upstream = DnsUpstream("https", "https://dns.example.com/dns-query"),
                typeLabel = "Cloudflare DoH",
                result = "12 ms",
                dragHandleModifier = Modifier,
                onClick = {}
            )
        }
    }

    @Test
    fun captureDnsCardFullWidth() {
        capture("dns_card_full_width") {
            DnsNodeCard(
                upstream = DnsUpstream("https", "one.one.one.one"),
                typeLabel = "Cloudflare DoH",
                result = null,
                dragHandleModifier = Modifier,
                onClick = {}
            )
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun DnsListHarness(initial: Set<Int>?) {
        var selected by remember { mutableStateOf(initial) }
        val entries = remember {
            (0 until 6).map { it to DnsUpstream("https", "https://dns$it.example.com/dns-query") }
        }
        val listState = rememberLazyListState()
        val reorderableState = rememberReorderableLazyListState(listState) { _, _ -> }
        fun toggle(id: Int) {
            val current = selected
            val next = when {
                current == null -> setOf(id)
                id in current -> current - id
                else -> current + id
            }
            selected = next.takeIf { it.isNotEmpty() }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().height(560.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(entries, key = { _, entry -> entry.first }) { _, entry ->
                ReorderableItem(reorderableState, key = entry.first) {
                    DnsNodeCard(
                        upstream = entry.second,
                        typeLabel = "DoH",
                        result = if (entry.first == 0) "12 ms" else null,
                        dragHandleModifier = Modifier.draggableHandle(onDragStopped = {}),
                        selected = selected?.contains(entry.first) == true,
                        onClick = { if (selected != null) toggle(entry.first) },
                        onLongClick = { toggle(entry.first) }
                    )
                }
            }
        }
    }

    @Test
    fun captureDnsListSelected() {
        capture("dns_list_selected") { DnsListHarness(initial = setOf(0, 2)) }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun Nat64ListHarness(initial: Set<String>?) {
        var selected by remember { mutableStateOf(initial) }
        val profiles = remember {
            listOf(
                Nat64Profile("64:ff9b::/96", "主网关", "64:ff9b::/96"),
                Nat64Profile("64:ff9b:1::/48", "备网关", "64:ff9b:1::/48"),
                Nat64Profile("2001:db8::/96", "测试网关", "2001:db8::/96")
            )
        }
        val listState = rememberLazyListState()
        val reorderableState = rememberReorderableLazyListState(listState) { _, _ -> }
        fun toggle(id: String) {
            val current = selected
            val next = when {
                current == null -> setOf(id)
                id in current -> current - id
                else -> current + id
            }
            selected = next.takeIf { it.isNotEmpty() }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().height(560.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(profiles, key = { _, profile -> profile.id }) { _, profile ->
                ReorderableItem(reorderableState, key = profile.id) {
                    Nat64ProfileCard(
                        profile = profile,
                        resultLabel = if (profile.id == profiles.first().id) "18 ms" else null,
                        testing = false,
                        dragHandleModifier = Modifier.draggableHandle(onDragStopped = {}),
                        selected = selected?.contains(profile.id) == true,
                        onClick = { if (selected != null) toggle(profile.id) },
                        onLongClick = { toggle(profile.id) }
                    )
                }
            }
        }
    }

    @Test
    fun captureNat64ListSelected() {
        capture("nat64_list_selected") {
            Nat64ListHarness(initial = setOf("64:ff9b::/96"))
        }
    }

    @Composable
    private fun RoutingGridHarness(initial: Set<String>?) {
        var selected by remember { mutableStateOf(initial) }
        val apps = remember {
            (0 until 6).map { RoutingAppInfo("应用 $it", "com.example.app$it") }
        }
        val gridState = rememberLazyGridState()
        fun toggle(pkg: String) {
            val current = selected
            val next = when {
                current == null -> setOf(pkg)
                pkg in current -> current - pkg
                else -> current + pkg
            }
            selected = next.takeIf { it.isNotEmpty() }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = gridState,
            modifier = Modifier.fillMaxWidth().height(560.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            gridItems(apps, key = { it.packageName }) { app ->
                RoutingAppCard(
                    app = app,
                    state = if (app.packageName.endsWith("1")) AppExitState.WARP else AppExitState.FOLLOW,
                    selected = selected?.contains(app.packageName) == true,
                    onCycle = {},
                    onClick = { if (selected != null) toggle(app.packageName) },
                    onLongClick = { toggle(app.packageName) }
                )
            }
        }
    }

    @Test
    fun captureRoutingGridSelected() {
        capture("routing_grid_selected") {
            RoutingGridHarness(initial = setOf("com.example.app1"))
        }
    }

    @Test
    fun captureRoutingGridDynamicDark() {
        capture("routing_grid_dynamic_dark", dark = true, dynamicColor = true) {
            RoutingGridHarness(initial = setOf("com.example.app1"))
        }
    }

    @Composable
    private fun RuleListHarness() {
        val rules = listOf("*.example.com", "very.long.domain.name.that.keeps.going.example.com", "192.0.2.0/24")
        LazyVerticalStaggeredGrid(
            columns = StaggeredGridCells.Fixed(2),
            modifier = Modifier.fillMaxWidth().height(360.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalItemSpacing = 8.dp
        ) {
            staggeredItems(rules, key = { it }) { rule ->
                RuleCard(
                    ruleKey = rule,
                    enabled = rule != rules[1],
                    selected = rule == rules[0],
                    onClick = {},
                    onLongClick = {}
                )
            }
        }
    }

    @Test
    fun captureRuleListSelected() {
        capture("rule_list_selected") { RuleListHarness() }
    }

    @Test
    fun captureRuleListDynamicDark() {
        capture("rule_list_dynamic_dark", dark = true, dynamicColor = true) { RuleListHarness() }
    }

    // ---- rule editor: first screen, folded/unfolded, and the gating states ----

    @Composable
    private fun RuleEditorHarness(
        initial: Policy,
        expanded: Boolean,
        scrollPx: Int = 0,
        defaultEgress: String = "",
        defaultDesync: String = "tls-rf"
    ) {
        var policy by remember { mutableStateOf(initial) }
        RuleEditorContent(
            type = "domain",
            matchKey = "*.example.com",
            policy = policy,
            defaultEgress = defaultEgress,
            defaultDesync = defaultDesync,
            onMatchKeyChange = {},
            onPolicyChange = { policy = it },
            onEdit = {},
            scrollState = rememberScrollState(scrollPx),
            initiallyExpanded = expanded
        )
    }

    /** A rule that sets nearly every field, so nothing shows as an empty dash. */
    private val filledPolicy = Policy(
        mode = "tls-rf",
        nat64 = true,
        dnsMode = "prefer_ipv6",
        blockUdp443 = true,
        sniffOverride = "always",
        host = "cdn.example.com",
        mapTo = "203.0.113.1",
        port = 8443,
        tls13Only = true,
        httpStatus = 302,
        numRecords = 4,
        numSegs = 1,
        oob = true,
        sendInterval = "50ms",
        minorVer = 4,
        fakeTtl = 5,
        fakeSleep = "200ms",
        maxTtl = 64,
        connectTimeout = "10s",
        singleTimeout = "500ms",
        attempts = 2,
        dnsCacheTtl = "5m",
        ttlCacheTtl = "5m"
    )

    @Test
    fun captureRuleEditorCollapsed() {
        capture("rule_editor_collapsed") {
            RuleEditorHarness(Policy(mode = "direct", nat64 = false), expanded = false)
        }
    }

    @Test
    fun captureRuleEditorCollapsedBottom() {
        capture("rule_editor_collapsed_bottom") {
            RuleEditorHarness(
                Policy(mode = "direct", nat64 = false),
                expanded = false,
                scrollPx = 100_000
            )
        }
    }

    @Test
    fun captureRuleEditorExpandedTop() {
        capture("rule_editor_expanded_top") {
            RuleEditorHarness(filledPolicy, expanded = true, scrollPx = 450)
        }
    }

    @Test
    fun captureRuleEditorExpandedBottom() {
        capture("rule_editor_expanded_bottom") {
            RuleEditorHarness(filledPolicy, expanded = true, scrollPx = 100_000)
        }
    }

    @Test
    fun captureRuleEditorBlockGatedTop() {
        capture("rule_editor_block_gated_top") {
            RuleEditorHarness(filledPolicy.copy(mode = "block", nat64 = null), expanded = true)
        }
    }

    @Test
    fun captureRuleEditorBlockGatedBottom() {
        capture("rule_editor_block_gated_bottom") {
            RuleEditorHarness(
                filledPolicy.copy(mode = "block", nat64 = null),
                expanded = true,
                scrollPx = 100_000
            )
        }
    }

    @Test
    fun captureRuleEditorWarpGated() {
        capture("rule_editor_warp_gated") {
            RuleEditorHarness(
                filledPolicy.copy(mode = "warp", nat64 = null),
                expanded = true,
                scrollPx = 780
            )
        }
    }

    @Test
    fun captureRuleEditorNoFragmentGated() {
        capture("rule_editor_no_fragment_gated") {
            RuleEditorHarness(
                filledPolicy.copy(mode = "direct", nat64 = false),
                expanded = true,
                scrollPx = 1_380
            )
        }
    }

    @Test
    fun captureRuleEditorExpandedAmoled() {
        capture("rule_editor_expanded_amoled", dark = true, amoled = true) {
            RuleEditorHarness(
                filledPolicy.copy(mode = "direct", nat64 = false),
                expanded = true,
                scrollPx = 1_100
            )
        }
    }

    @Test
    fun captureRuleEditorBlockGatedDynamicDark() {
        capture("rule_editor_block_gated_dynamic_dark", dark = true, dynamicColor = true) {
            RuleEditorHarness(
                filledPolicy.copy(mode = "block", nat64 = null),
                expanded = true,
                scrollPx = 1_000
            )
        }
    }

    // ---- settings ----

    @Composable
    private fun SettingsHarness(
        theme: ThemeSettings,
        darkActive: Boolean,
        warpState: String,
        scrollPx: Int = 0,
        advanced: Boolean = false,
        initial: LumineConfig = LumineConfig()
    ) {
        var config by remember { mutableStateOf(initial) }
        var current by remember { mutableStateOf(theme) }
        SettingsContent(
            config = config,
            theme = current,
            darkActive = darkActive,
            materialYouAvailable = true,
            warpState = warpState,
            batteryExempt = true,
            onConfigChange = { config = it },
            onThemeChange = { current = it },
            onRetryWarp = {},
            onBatteryKeepAlive = {},
            scrollState = rememberScrollState(scrollPx),
            advancedInitiallyExpanded = advanced
        )
    }

    /** Shipped defaults: sniff override unset (policy_exists), tls-rf learning baseline. */
    private val shippedConfig = LumineConfig(
        defaultPolicy = Policy(
            mode = "tls-rf",
            dnsMode = "prefer_ipv4",
            connectTimeout = "10s",
            attempts = 2,
            sniffOverride = "policy_exists"
        )
    )

    @Test
    fun captureSettingsTop() {
        capture("settings_top") {
            SettingsHarness(
                theme = ThemeSettings(mode = ThemeMode.System, dynamicColor = true),
                darkActive = false,
                warpState = "on",
                initial = shippedConfig
            )
        }
    }

    @Test
    fun captureSettingsTopDark() {
        capture("settings_top_dark", dark = true) {
            SettingsHarness(
                theme = ThemeSettings(mode = ThemeMode.Dark, dynamicColor = false),
                darkActive = true,
                warpState = "failed",
                initial = shippedConfig.copy(
                    defaultPolicy = shippedConfig.defaultPolicy.copy(sniffOverride = "always")
                )
            )
        }
    }

    @Test
    fun captureSettingsTopAmoled() {
        capture("settings_top_amoled", dark = true, amoled = true) {
            SettingsHarness(
                theme = ThemeSettings(mode = ThemeMode.Dark, dynamicColor = false, amoled = true),
                darkActive = true,
                warpState = "starting",
                initial = shippedConfig
            )
        }
    }

    @Test
    fun captureSettingsMiddle() {
        capture("settings_middle") {
            SettingsHarness(
                theme = ThemeSettings(),
                darkActive = false,
                warpState = "on",
                scrollPx = 330,
                initial = shippedConfig
            )
        }
    }

    @Test
    fun captureSettingsBottomExpanded() {
        capture("settings_bottom_expanded") {
            SettingsHarness(
                theme = ThemeSettings(),
                darkActive = false,
                warpState = "on",
                scrollPx = 100_000,
                advanced = true,
                initial = shippedConfig
            )
        }
    }

    @Test
    fun captureSettingsWarpFailedDynamicDark() {
        capture("settings_warp_failed_dynamic_dark", dark = true, dynamicColor = true) {
            SettingsHarness(
                theme = ThemeSettings(mode = ThemeMode.Dark),
                darkActive = true,
                warpState = "failed",
                initial = shippedConfig.copy(logLevel = "INFO")
            )
        }
    }

    @Test
    fun captureSettingsWarpOff() {
        capture("settings_warp_off") {
            SettingsHarness(
                theme = ThemeSettings(),
                darkActive = false,
                warpState = "off",
                scrollPx = 300,
                initial = shippedConfig.copy(warpEnabled = false)
            )
        }
    }

    // ---- add-ons: shared empty state, select-all bar, monitor page, home cards ----

    /** A bordered list area, so the captures show the empty state centred in it. */
    @Composable
    private fun ListArea(content: @Composable () -> Unit) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(480.dp)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            content()
        }
    }

    @Composable
    private fun EmptyRulesHarness(searching: Boolean) {
        ListArea {
            RulePage(
                tab = "domain",
                rules = emptyList(),
                searchActive = searching,
                selected = null,
                onSelectedChange = {},
                onOpenRule = {},
                rulePolicyOf = { null }
            )
        }
    }

    @Test
    fun captureEmptyStateRules() {
        capture("empty_state_rules") { EmptyRulesHarness(searching = true) }
    }

    @Test
    fun captureEmptyStateRulesDynamicDark() {
        capture("empty_state_rules_dynamic_dark", dark = true, dynamicColor = true) {
            EmptyRulesHarness(searching = true)
        }
    }

    @Test
    fun captureEmptyStateRulesNoRules() {
        capture("empty_state_rules_none") { EmptyRulesHarness(searching = false) }
    }

    @Test
    fun captureEmptyStateRouting() {
        capture("empty_state_routing") {
            ListArea {
                RoutingAppGrid(
                    apps = emptyList(),
                    exitOf = { AppExitState.FOLLOW },
                    selected = null,
                    onCycle = {},
                    onClick = {},
                    onLongClick = {},
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    @Composable
    private fun SelectAllHarness(all: Boolean) {
        val rules = listOf("*.example.com", "very.long.domain.name.that.keeps.going.example.com", "*.github.com", "api.example.org")
        val composites = rules.map { "domain:$it" }.toSet()
        Column(modifier = Modifier.fillMaxWidth().height(520.dp)) {
            RuleSelectionTopBar(
                count = if (all) composites.size else 1,
                allSelected = all,
                onExit = {},
                onSelectAll = {},
                onEnable = {},
                onDisable = {},
                onDelete = {}
            )
            RulePage(
                tab = "domain",
                rules = rules,
                searchActive = false,
                selected = if (all) composites else setOf(composites.first()),
                onSelectedChange = {},
                onOpenRule = {},
                rulePolicyOf = { null }
            )
        }
    }

    @Test
    fun captureSelectBarOne() {
        capture("select_bar_one") { SelectAllHarness(all = false) }
    }

    @Test
    fun captureSelectBarAll() {
        capture("select_bar_all") { SelectAllHarness(all = true) }
    }

    @Test
    fun captureSelectBarAllDynamicDark() {
        capture("select_bar_all_dynamic_dark", dark = true, dynamicColor = true) {
            SelectAllHarness(all = true)
        }
    }

    private val appLabels = mapOf(
        "org.telegram.messenger" to "Telegram",
        "com.google.android.youtube" to "YouTube",
        "com.twitter.android" to "X",
        "com.example.news" to "新闻",
        "jp.pxv.android" to "pixiv"
    )

    private fun sampleAudit(): List<ConnAuditEntry> {
        val now = System.currentTimeMillis()
        return listOf(
            ConnAuditEntry(
                id = 7, ts = now - 1_000, proto = "tcp", app = "org.telegram.messenger",
                host = "api.telegram.org", port = 443, src = "rule", rule = "*.telegram.org",
                mode = "warp", egress = "warp", target = "149.154.167.220", state = "answered"
            ),
            ConnAuditEntry(
                id = 6, ts = now - 4_000, proto = "udp", app = "com.google.android.youtube",
                host = "rr3---sn-abc.googlevideo.com", port = 443, src = "rule",
                rule = "*.googlevideo.com", mode = "warp", egress = "warp", state = "ok"
            ),
            ConnAuditEntry(
                id = 5, ts = now - 9_000, proto = "tcp", app = "com.twitter.android",
                host = "abs.twimg.com", port = 443, src = "learned", egress = "nat64",
                target = "64:ff9b::6814:1", state = "answered"
            ),
            ConnAuditEntry(
                id = 4, ts = now - 15_000, proto = "tcp", app = "com.example.news",
                host = "cdn.example-news.com", port = 443, src = "default", leak = true,
                egress = "direct", state = "reset",
                err = "read tcp 10.0.0.2:41234: connection reset by peer", errKind = "reset"
            ),
            ConnAuditEntry(
                id = 3, ts = now - 21_000, proto = "tcp", app = "jp.pxv.android",
                host = "www.pixiv.net", port = 443, src = "rule", rule = "*.pixiv.net",
                mode = "warp", egress = "warp", state = "pending"
            ),
            ConnAuditEntry(
                id = 2, ts = now - 30_000, proto = "tcp", app = "com.example.news",
                host = "ads.tracker.example", port = 443, src = "block", rule = "*.tracker.example",
                state = "blocked"
            ),
            ConnAuditEntry(
                id = 1, ts = now - 41_000, proto = "udp", app = "com.google.android.youtube",
                host = "www.youtube.com", port = 443, src = "rule", rule = "*.youtube.com",
                state = "dropped", drops = 3
            )
        )
    }

    private val sampleRuntimeLogs = listOf(
        RuntimeLogEntry(
            id = 1,
            raw = "2026-12-31 10:00:00.000 INFO  [Lumine] started",
            timestamp = "2026-12-31 10:00:00.000",
            tag = "[Lumine]",
            level = RuntimeLogLevel.Info,
            message = "started"
        ),
        RuntimeLogEntry(
            id = 2,
            raw = "2026-12-31 10:00:01.000 WARN  [dial] connection timed out",
            timestamp = "2026-12-31 10:00:01.000",
            tag = "[dial]",
            level = RuntimeLogLevel.Warn,
            message = "connection timed out"
        ),
        RuntimeLogEntry(
            id = 3,
            raw = "2026-12-31 10:00:02.000 ERROR [dial] connection refused",
            timestamp = "2026-12-31 10:00:02.000",
            tag = "[dial]",
            level = RuntimeLogLevel.Error,
            message = "connection refused"
        )
    )

    @Composable
    private fun MonitorHarness(
        view: String = VIEW_CONN,
        query: String = "",
        filter: ConnFilter = ConnFilter.All,
        entries: List<ConnAuditEntry> = sampleAudit(),
        logs: List<RuntimeLogEntry> = sampleRuntimeLogs
    ) {
        var currentView by remember { mutableStateOf(view) }
        var currentQuery by remember { mutableStateOf(query) }
        var currentFilter by remember { mutableStateOf(filter) }
        Column(modifier = Modifier.fillMaxSize()) {
            LearnMonitorTopBar(
                title = "日志与诊断",
                canClear = currentView == VIEW_CONN,
                exporting = false,
                onBack = {},
                onClear = {},
                onExport = {},
                onClearLearned = {}
            )
            LumineSegmentedControl(
                options = listOf(VIEW_CONN to "连接追踪", VIEW_LOG to "运行日志"),
                selected = currentView,
                onSelect = { currentView = it }
            )
            if (currentView == VIEW_CONN) {
                LearnMonitorContent(
                    entries = entries,
                    query = currentQuery,
                    onQuery = { currentQuery = it },
                    filter = currentFilter,
                    onFilter = { currentFilter = it },
                    labelOf = { appLabels[it].orEmpty() },
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)
                )
            } else {
                LogContent(
                    entries = logs,
                    isRunning = true,
                    onClear = {},
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)
                )
            }
        }
    }

    @Test
    fun captureMonitorConnections() {
        capture("monitor_connections") { MonitorHarness() }
    }

    @Test
    fun captureMonitorConnectionsDynamicDark() {
        capture("monitor_connections_dynamic_dark", dark = true, dynamicColor = true) { MonitorHarness() }
    }

    @Test
    fun captureMonitorLeakFilter() {
        capture("monitor_leak_filter") { MonitorHarness(filter = ConnFilter.Leak) }
    }

    @Test
    fun captureMonitorNoMatch() {
        capture("monitor_no_match") { MonitorHarness(query = "no-such-host") }
    }

    @Test
    fun captureMonitorNoConnections() {
        capture("monitor_no_connections") { MonitorHarness(entries = emptyList()) }
    }

    @Test
    fun captureMonitorLogs() {
        capture("monitor_logs") { MonitorHarness(view = VIEW_LOG) }
    }

    @Test
    fun captureHomeMenuGrid() {
        capture("home_menu_grid") { HomeMenuGrid(onOpen = {}) }
    }

    @Test
    fun captureHomeMenuGridDynamicDark() {
        capture("home_menu_grid_dynamic_dark", dark = true, dynamicColor = true) {
            HomeMenuGrid(onOpen = {})
        }
    }

    /** Check the actual roles used by cards, not just the PNGs. */
    @Test
    fun colorSchemesMeetContrast() {
        var dark by mutableStateOf(false)
        var dynamic by mutableStateOf(false)
        var amoled by mutableStateOf(false)
        var scheme by mutableStateOf<ColorScheme?>(null)
        composeRule.setContent {
            LumineTheme(darkTheme = dark, dynamicColor = dynamic, amoled = amoled) {
                // MaterialTheme.colorScheme is a @Composable getter: read it
                // during composition, publish it from the (non-composable)
                // SideEffect lambda.
                val current = MaterialTheme.colorScheme
                SideEffect { scheme = current }
                Surface(modifier = Modifier.fillMaxSize()) {}
            }
        }
        // dark, dynamic, amoled
        val combinations = listOf(
            Triple(false, false, false),
            Triple(false, true, false),
            Triple(true, false, false),
            Triple(true, true, false),
            Triple(true, false, true),
            Triple(true, true, true)
        )
        for ((darkMode, dynamicMode, amoledMode) in combinations) {
            composeRule.runOnIdle {
                dark = darkMode
                dynamic = dynamicMode
                amoled = amoledMode
            }
            composeRule.waitForIdle()
            val current = scheme ?: error("color scheme was not published")
            val label = "dark=$darkMode dynamic=$dynamicMode amoled=$amoledMode"
            assertTrue("onSurface/background $label", contrast(current.onSurface, current.background) >= 4.5f)
            assertTrue("onSurface/surfaceContainer $label", contrast(current.onSurface, current.surfaceContainer) >= 4.5f)
            assertTrue("onSurfaceVariant/surfaceContainer $label", contrast(current.onSurfaceVariant, current.surfaceContainer) >= 4.5f)
            assertTrue("onSurfaceVariant/surfaceContainerHigh $label", contrast(current.onSurfaceVariant, current.surfaceContainerHigh) >= 4.5f)
            assertTrue("primary border/surfaceContainer $label", contrast(current.primary, current.surfaceContainer) >= 3.0f)
            if (!dynamicMode) {
                // Material You off selects the high-contrast baseline palette.
                assertTrue("HC onSurface/surfaceContainer $label", contrast(current.onSurface, current.surfaceContainer) >= 7.0f)
                assertTrue("HC onSurfaceVariant/surfaceContainer $label", contrast(current.onSurfaceVariant, current.surfaceContainer) >= 7.0f)
                assertTrue("HC primary/surfaceContainer $label", contrast(current.primary, current.surfaceContainer) >= 4.5f)
                assertTrue("HC outline/surfaceContainer $label", contrast(current.outline, current.surfaceContainer) >= 4.5f)
            }
            if (amoledMode) {
                assertTrue("AMOLED background is pure black $label", current.background == Color.Black)
                assertTrue("AMOLED surface is pure black $label", current.surface == Color.Black)
            }
        }
    }

    private fun contrast(first: Color, second: Color): Float {
        val a = luminance(first)
        val b = luminance(second)
        return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
    }

    private fun luminance(color: Color): Float {
        fun linear(value: Float): Float = if (value <= 0.04045f) {
            value / 12.92f
        } else {
            ((value + 0.055f) / 1.055f).pow(2.4f)
        }
        return 0.2126f * linear(color.red) + 0.7152f * linear(color.green) + 0.0722f * linear(color.blue)
    }
}
