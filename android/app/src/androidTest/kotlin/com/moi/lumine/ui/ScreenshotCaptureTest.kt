package com.moi.lumine.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.moi.lumine.ui.components.BrushController
import com.moi.lumine.ui.components.selectionBrush
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.moi.lumine.model.DnsUpstream
import com.moi.lumine.ui.screens.DnsNodeCard
import com.moi.lumine.ui.screens.Nat64Profile
import com.moi.lumine.ui.screens.Nat64ProfileCard
import com.moi.lumine.ui.screens.OptionChips
import com.moi.lumine.ui.screens.RuleCard
import com.moi.lumine.ui.screens.StatusCard
import com.moi.lumine.ui.screens.SectionCaption
import com.moi.lumine.ui.screens.SettingsCard
import com.moi.lumine.ui.screens.SwitchRow
import com.moi.lumine.ui.screens.ValueRow
import com.moi.lumine.ui.theme.LumineTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Visual tuning loop: renders representative components on the
 * emulator and writes PNGs to the app's external files dir. The
 * instrumentation workflow pulls them via adb into the
 * android-instrumentation-results artifact for human/agent review.
 * These are not golden-image assertions — capture failures are the
 * only way this test goes red.
 *
 * One scene per @Test: the compose rule allows a single setContent
 * per activity instance, so captures cannot share one test method.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotCaptureTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun capture(name: String, dark: Boolean = false, content: @Composable () -> Unit) {
        val activity = composeRule.activity
        composeRule.setContent {
            LumineTheme(darkTheme = dark, dynamicColor = false) {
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
        val decor = activity.window.decorView
        val width = decor.width
        val height = decor.height
        check(width > 0 && height > 0) { "decorView has no size" }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            decor.draw(Canvas(bitmap))
            // Internal files dir is the reliable channel (pullable via
            // run-as on debuggable builds regardless of sdcard path
            // quirks); mirror to external files dir best-effort.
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
            RuleCard(
                ruleKey = "*.example.com",
                enabled = true,
                selected = false,
                onClick = {},
                onLongClick = {}
            )
        }
    }

    @Test
    fun captureRuleCardDisabledSelected() {
        capture("rule_card_disabled_selected") {
            RuleCard(
                ruleKey = "very.long.domain.name.that.keeps.going.example.com",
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
                onClick = {},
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
                onClick = {},
            )
        }
    }

    @Test
    fun captureNat64Card() {
        capture("nat64_card") {
            Nat64ProfileCard(
                profile = Nat64Profile("1", "主网关", "64:ff9b:1::/48"),
                resultLabel = "8 ms · 出口 2a09:bac5::1",
                testing = false,
                dragHandleModifier = Modifier,
                onClick = {},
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
            StatusCard(
                isConnected = true,
                statusMessage = "代理运行中",
                isBusy = false,
                onClick = {}
            )
        }
    }

    @Test
    fun captureStatusCardIdle() {
        capture("status_card_idle") {
            StatusCard(
                isConnected = false,
                statusMessage = "点此启动服务",
                isBusy = false,
                onClick = {}
            )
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
                onClick = {},
            )
        }
    }

    @Test
    fun captureDnsCardFullWidth() {
        capture("dns_card_full_width") {
            Column(modifier = Modifier.fillMaxWidth()) {
                DnsNodeCard(
                    upstream = DnsUpstream("https", "one.one.one.one"),
                    typeLabel = "Cloudflare DoH",
                    result = null,
                    dragHandleModifier = Modifier,
                    onClick = {},
                )
            }
        }
    }
    // Gesture harness replicating the DNS screen structure exactly
    // (LazyColumn + ReorderableItem + DnsNodeCard + container brush)
    // so selection painting regressions become visible in the
    // screenshot-lab captures instead of only on a physical device.
    @Composable
    private fun BrushHarness(initial: Set<Int>?) {
        var selectedIds by remember { mutableStateOf(initial) }
        val entries = remember {
            (0 until 8).map { it to DnsUpstream("https", "https://dns$it.example.com/dns-query") }
        }
        val lazyListState = rememberLazyListState()
        val reorderableState = rememberReorderableLazyListState(lazyListState) { _, _ -> }
        fun toggle(id: Int) {
            val sel = selectedIds
            if (sel == null) {
                selectedIds = setOf(id)
                return
            }
            val next = if (id in sel) sel - id else sel + id
            selectedIds = next.takeIf { it.isNotEmpty() }
        }
        val brush = remember {
            BrushController<Int>(
                rects = {
                    val info = lazyListState.layoutInfo
                    val width = info.viewportSize.width.toFloat()
                    info.visibleItemsInfo.mapNotNull { vi ->
                        entries.getOrNull(vi.index)?.let { entry ->
                            entry.first to Rect(
                                0f,
                                vi.offset.toFloat(),
                                width,
                                (vi.offset + vi.size).toFloat()
                            )
                        }
                    }
                },
                selected = { selectedIds },
                onChange = { selectedIds = it }
            )
        }
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .testTag("brushList")
                .selectionBrush(brush),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(entries, key = { _, e -> e.first }) { _, entry ->
                ReorderableItem(reorderableState, key = entry.first) {
                    DnsNodeCard(
                        upstream = entry.second,
                        typeLabel = "https",
                        result = null,
                        dragHandleModifier = Modifier.draggableHandle(onDragStopped = {}),
                        selected = selectedIds?.contains(entry.first) == true,
                        onClick = { if (selectedIds != null) toggle(entry.first) },
                        onLongClick = { toggle(entry.first) }
                    )
                }
            }
        }
    }

    // Replica of the app-routing screen structure (two-column grid,
    // cards with a clickable exit capsule child, container brush):
    // the app page historically ignored brush gestures while the
    // list screens worked, so the grid path gets its own capture.
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun BrushGridHarness(initial: Set<String>?) {
        var selected by remember { mutableStateOf(initial) }
        val apps = remember { (0 until 10).map { "com.example.app$it" to "应用 $it" } }
        val currentApps by rememberUpdatedState(apps)
        val gridState = rememberLazyGridState()
        val brush = remember {
            BrushController<String>(
                rects = {
                    gridState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                        currentApps.getOrNull(info.index)?.let { app ->
                            app.first to Rect(
                                info.offset.x.toFloat(),
                                info.offset.y.toFloat(),
                                (info.offset.x + info.size.width).toFloat(),
                                (info.offset.y + info.size.height).toFloat()
                            )
                        }
                    }
                },
                selected = { selected },
                onChange = { selected = it }
            )
        }
        fun toggle(pkg: String) {
            val sel = selected
            if (sel == null) {
                selected = setOf(pkg)
                return
            }
            val next = if (pkg in sel) sel - pkg else sel + pkg
            selected = next.takeIf { it.isNotEmpty() }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .testTag("brushGrid")
                .selectionBrush(brush),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(16.dp)
        ) {
            items(items = apps, key = { it.first }) { app ->
                val isSelected = selected?.contains(app.first) == true
                val scheme = MaterialTheme.colorScheme
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (isSelected) {
                                Modifier.border(1.5.dp, scheme.primary, MaterialTheme.shapes.extraLarge)
                            } else {
                                Modifier
                            }
                        )
                        .clip(MaterialTheme.shapes.extraLarge)
                        .combinedClickable(
                            onClick = { if (selected != null) toggle(app.first) },
                            onLongClick = { selected = setOf(app.first) }
                        ),
                    shape = MaterialTheme.shapes.extraLarge,
                    colors = CardDefaults.cardColors(
                        containerColor = if (isSelected) scheme.primaryContainer else scheme.surfaceContainer
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(app.second, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                        Text(app.first, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        Spacer(modifier = Modifier.height(10.dp))
                        Surface(
                            onClick = {},
                            shape = MaterialTheme.shapes.extraLarge,
                            color = scheme.surfaceContainerHigh
                        ) {
                            Text(
                                "跟随",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            }
        }
    }

    // Two-phase touch injection with the test clock held still
    // between phases: phase 1 presses, the clock advances past the
    // long-press timeout (detectors' withTimeoutOrNull timers run
    // on the test clock), phase 2 drags and releases. A single
    // performTouchInput block cannot express this reliably.
    private fun captureAfterGesture(
        name: String,
        tag: String,
        downPhase: (Float, Float) -> androidx.compose.ui.test.TouchInjectionScope.() -> Unit,
        dragPhase: (Float, Float) -> androidx.compose.ui.test.TouchInjectionScope.() -> Unit,
        content: @Composable () -> Unit
    ) {
        val activity = composeRule.activity
        composeRule.setContent {
            LumineTheme(darkTheme = false, dynamicColor = false) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    content()
                }
            }
        }
        composeRule.waitForIdle()
        val bounds = composeRule.onNodeWithTag(tag).fetchSemanticsNode()!!.boundsInRoot
        val w = bounds.width
        val h = bounds.height
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag(tag).performTouchInput(downPhase(w, h))
            composeRule.mainClock.advanceTimeBy(700)
            composeRule.onNodeWithTag(tag).performTouchInput(dragPhase(w, h))
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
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
    fun captureBrushPaintIn() {
        captureAfterGesture(
            name = "brush_paint_in",
            tag = "brushList",
            downPhase = { w, h -> { down(Offset(w / 2f, h * 0.06f)) } },
            dragPhase = { w, h ->
                {
                    moveTo(Offset(w / 2f, h * 0.30f))
                    moveTo(Offset(w / 2f, h * 0.55f))
                    up()
                }
            },
            content = { BrushHarness(initial = null) }
        )
    }

    @Test
    fun captureBrushPaintOut() {
        captureAfterGesture(
            name = "brush_paint_out",
            tag = "brushList",
            downPhase = { w, h -> { down(Offset(w / 2f, h * 0.06f)) } },
            dragPhase = { w, h ->
                {
                    moveTo(Offset(w / 2f, h * 0.30f))
                    up()
                }
            },
            content = { BrushHarness(initial = setOf(0, 1, 2, 3)) }
        )
    }

    @Test
    fun captureBrushGridPaint() {
        captureAfterGesture(
            name = "brush_grid_paint",
            tag = "brushGrid",
            downPhase = { w, h -> { down(Offset(w * 0.25f, h * 0.10f)) } },
            dragPhase = { w, h ->
                {
                    moveTo(Offset(w * 0.75f, h * 0.30f))
                    moveTo(Offset(w * 0.75f, h * 0.50f))
                    up()
                }
            },
            content = { BrushGridHarness(initial = null) }
        )
    }
}
