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

    private fun captureAfterGesture(
        name: String,
        content: @Composable () -> Unit,
        gesture: (Float, Float) -> androidx.compose.ui.test.TouchInjectionScope.() -> Unit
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
        val nodeBounds = composeRule.onNodeWithTag("brushList").fetchSemanticsNode()!!.boundsInRoot
        composeRule.onNodeWithTag("brushList").performTouchInput(
            gesture(nodeBounds.width, nodeBounds.height)
        )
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
            "brush_paint_in",
            content = { BrushHarness(initial = null) },
            gesture = { w, h ->
                {
                    down(Offset(w / 2f, h * 0.06f))
                    advanceEventTime(700)
                    moveTo(Offset(w / 2f, h * 0.30f))
                    moveTo(Offset(w / 2f, h * 0.55f))
                    up()
                }
            }
        )
    }

    @Test
    fun captureBrushPaintOut() {
        captureAfterGesture(
            "brush_paint_out",
            content = { BrushHarness(initial = setOf(0, 1, 2, 3)) },
            gesture = { w, h ->
                {
                    down(Offset(w / 2f, h * 0.06f))
                    advanceEventTime(700)
                    moveTo(Offset(w / 2f, h * 0.30f))
                    up()
                }
            }
        )
    }
}
