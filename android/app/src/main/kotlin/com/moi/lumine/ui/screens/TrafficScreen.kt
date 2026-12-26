package com.moi.lumine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrafficScreen(navController: NavController, viewModel: ConfigViewModel) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var nat64Only by rememberSaveable { mutableStateOf(false) }
    val sections = listOf("规则", "策略", "应用", "网络")

    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "流量",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(horizontal = 20.dp)
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
        ) {
            sections.forEachIndexed { index, label ->
                SegmentedButton(
                    modifier = Modifier.weight(1f),
                    selected = selected == index,
                    onClick = { selected = index },
                    shape = SegmentedButtonDefaults.itemShape(index, sections.size),
                    label = {
                        Text(label, maxLines = 1, softWrap = false, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
                    }
                )
            }
        }
        androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxWidth()) {
            when (selected) {
                0 -> RuleListContent(
                    navController,
                    viewModel,
                    Modifier.fillMaxSize(),
                    nat64Only = nat64Only,
                    onNat64FilterChange = { nat64Only = it }
                )
                1 -> RoutingScreen(navController, viewModel, embedded = true)
                2 -> AppRoutingScreen(navController, viewModel, embedded = true)
                else -> DnsScreen(
                    navController,
                    viewModel,
                    embedded = true,
                    onViewNat64Rules = {
                        nat64Only = true
                        selected = 0
                    }
                )
            }
        }
    }
}
