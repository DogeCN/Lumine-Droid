package com.moi.lumine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import mobile.Mobile
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class LearnedRow(
    val key: String,
    val level: Int,
    val failStreak: Int,
    val succStreak: Int,
    val modeShift: Boolean,
    val uses: Int,
    val updatedAt: Long
)

/**
 * Live view of the learned-egress table (direct -> NAT64 -> WARP).
 * Anomalies (escalated entries) sort first so mislearned WARP
 * upgrades are visible at a glance. Auto-refreshes every 2s.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LearnMonitorScreen(navController: NavController) {
    var rows by remember { mutableStateOf<List<LearnedRow>>(emptyList()) }

    LaunchedEffect(Unit) {
        while (true) {
            val text = withContext(Dispatchers.IO) {
                runCatching { Mobile.getLearnedEntries() }.getOrDefault("[]")
            }
            rows = runCatching {
                val arr = JSONArray(text)
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    LearnedRow(
                        key = o.optString("key"),
                        level = o.optInt("level", 0),
                        failStreak = o.optInt("fail_streak", 0),
                        succStreak = o.optInt("succ_streak", 0),
                        modeShift = o.optBoolean("mode_shift", false),
                        uses = o.optInt("uses", 0),
                        updatedAt = o.optLong("updated_at", 0L)
                    )
                }
            }.getOrDefault(emptyList())
            delay(2000)
        }
    }

    val sorted = remember(rows) {
        rows.sortedWith(
            compareByDescending<LearnedRow> { it.level }.thenByDescending { it.updatedAt }
        )
    }
    val counts = remember(rows) {
        IntArray(3).also { c ->
            rows.forEach { if (it.level in 0..2) c[it.level]++ }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("学习机制监视") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "共 ${rows.size} 条学习条目  直连 ${counts[0]}  NAT64 ${counts[1]}  WARP ${counts[2]}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "仅记录发生过失败并升级过的目标，直连成功不留条目",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(modifier = Modifier.height(4.dp))
            if (sorted.isEmpty()) {
                Text(
                    text = "暂无学习条目",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(sorted, key = { it.key }) { row ->
                        LearnedRowCard(row)
                    }
                }
            }
        }
    }
}

@Composable
private fun LearnedRowCard(row: LearnedRow) {
    val scheme = MaterialTheme.colorScheme
    val (label, container, content) = when (row.level) {
        2 -> Triple("WARP", scheme.tertiaryContainer, scheme.onTertiaryContainer)
        1 -> Triple("NAT64", scheme.secondaryContainer, scheme.onSecondaryContainer)
        else -> Triple("直连", scheme.primaryContainer, scheme.onPrimaryContainer)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(
                    text = row.key,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = container
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = content,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "失败连击 ${row.failStreak}，成功连击 ${row.succStreak}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
            Text(
                text = "累计使用 ${row.uses} 次",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
            val extra = buildList {
                if (row.modeShift) add("干扰模式切换中")
                if (row.updatedAt > 0) {
                    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                    add("更新 ${fmt.format(Date(row.updatedAt * 1000L))}")
                }
            }
            if (extra.isNotEmpty()) {
                Text(
                    text = extra.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}
