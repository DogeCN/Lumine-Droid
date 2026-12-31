package com.moi.lumine.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.keepalive.KeepAliveSection
import com.moi.lumine.model.desyncOf
import com.moi.lumine.model.egressOf
import com.moi.lumine.model.encodeEgressDesync
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalSettingsScreen(navController: NavController, viewModel: ConfigViewModel) {
    val config by viewModel.currentConfig.collectAsState()

    var notice by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("系统设置") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            if (notice != null) {
                Text(
                    text = notice ?: "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            val defaultEgress =
                egressOf(config.defaultPolicy.mode, config.defaultPolicy.nat64).ifEmpty { "direct" }
            val defaultDesync = desyncOf(config.defaultPolicy.mode).ifEmpty { "tls-rf" }

            SettingsCard {
                Column {
                SettingRow(icon = Icons.Default.Security, title = "阻断 UDP 443") {
                    Switch(
                        checked = config.blockUdp443 == true,
                        onCheckedChange = { enabled ->
                            val updated = config.copy(blockUdp443 = enabled)
                            viewModel.updateConfig(updated)
                            viewModel.saveConfig()
                        }
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Text(
                    text = "出口策略",
                    modifier = Modifier.padding(start = 16.dp, top = 12.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OptionChips(
                    options = listOf("direct", "warp", "nat64", "block"),
                    selected = defaultEgress,
                    onSelect = { id ->
                        val (mode, nat64) = encodeEgressDesync(id, defaultDesync)
                        viewModel.updateConfig(
                            config.copy(
                                defaultPolicy = config.defaultPolicy.copy(mode = mode, nat64 = nat64)
                            )
                        )
                        viewModel.saveConfig()
                    },
                    mono = true
                )
                Text(
                    text = "干扰策略",
                    modifier = Modifier.padding(start = 16.dp, top = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OptionChips(
                    options = listOf("tls-rf", "raw", "ttl-d"),
                    selected = defaultDesync,
                    onSelect = { id ->
                        val (mode, nat64) = encodeEgressDesync(defaultEgress, id)
                        viewModel.updateConfig(
                            config.copy(
                                defaultPolicy = config.defaultPolicy.copy(mode = mode, nat64 = nat64)
                            )
                        )
                        viewModel.saveConfig()
                    },
                    mono = true
                )
                Text(
                    text = "默认解析策略",
                    modifier = Modifier.padding(start = 16.dp, top = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LabeledChips(
                    options = listOf(
                        "prefer_ipv4" to "IPv4 优先",
                        "prefer_ipv6" to "IPv6 优先",
                        "ipv4_only" to "仅 IPv4",
                        "ipv6_only" to "仅 IPv6"
                    ),
                    selected = config.defaultPolicy.dnsMode?.takeIf { it.isNotBlank() } ?: "prefer_ipv4",
                    onSelect = { id ->
                        viewModel.updateConfig(
                            config.copy(
                                defaultPolicy = config.defaultPolicy.copy(dnsMode = id)
                            )
                        )
                        viewModel.saveConfig()
                    }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Box(modifier = Modifier.padding(16.dp)) {
                    KeepAliveSection()
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Box(
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { navController.navigate(Screen.LearnMonitor.route) }
                ) {
                    SettingRow(icon = Icons.Default.Visibility, title = "学习机制监视") {
                        Icon(
                            Icons.Default.KeyboardArrowRight,
                            contentDescription = "打开",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    trailing: @Composable () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.padding(10.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        trailing()
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun OptionChips(
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    mono: Boolean = false
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { option ->
            FilterChip(
                selected = selected == option,
                onClick = { onSelect(option) },
                label = {
                    Text(
                        if (mono) option.uppercase() else option,
                        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default
                    )
                }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun LabeledChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (id, label) ->
            FilterChip(
                selected = selected == id,
                onClick = { onSelect(id) },
                label = { Text(label) }
            )
        }
    }
}
