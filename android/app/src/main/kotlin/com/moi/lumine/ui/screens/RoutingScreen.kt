package com.moi.lumine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.components.RadioOptionRow

private data class StrategyChoice(val id: String, val title: String, val subtitle: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutingScreen(navController: NavController, viewModel: ConfigViewModel, embedded: Boolean = false) {
    val config by viewModel.currentConfig.collectAsState()
    var mode by remember { mutableStateOf(config.defaultPolicy.mode ?: "direct") }
    LaunchedEffect(config.defaultPolicy.mode) { mode = config.defaultPolicy.mode ?: "direct" }

    val choices = listOf(
        StrategyChoice("tls-rf", "TLS 分片", "适合 TLS 流量，降低 SNI 干扰。"),
        StrategyChoice("direct", "直连", "按系统网络直接连接，不做额外处理。"),
        StrategyChoice("raw", "原始直连", "保留原始数据路径，不启用分片处理。"),
        StrategyChoice("ttl-d", "TTL 探测", "通过 TTL 探测尝试绕过干扰。"),
        StrategyChoice("block", "阻断", "丢弃匹配到的流量。")
    )

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { if (!embedded) TopAppBar(title = { Text("自动策略") }) }
    ) { inner ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inner),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Text("默认出口策略", style = MaterialTheme.typography.titleMedium) }
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(Modifier.padding(vertical = 6.dp)) {
                        choices.forEach { choice ->
                            RadioOptionRow(
                                label = choice.title,
                                description = choice.subtitle,
                                selected = mode == choice.id,
                                onClick = { mode = choice.id },
                                modifier = Modifier.padding(vertical = 2.dp)
                            )
                        }
                    }
                }
            }
            item {
                Button(
                    onClick = {
                        viewModel.updateConfig(config.copy(defaultPolicy = config.defaultPolicy.copy(mode = mode)))
                        viewModel.saveConfig()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("应用并保存") }
            }
        }
    }
}
