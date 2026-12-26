package com.moi.lumine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.moi.lumine.ui.ConfigViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrafficScreen(navController: NavController, viewModel: ConfigViewModel) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val sections = listOf("规则", "自动策略", "分应用", "网络")

    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Traffic",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(start = 20.dp, top = 16.dp, end = 20.dp)
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.padding(horizontal = 16.dp)
        ) {
            sections.forEachIndexed { index, label ->
                SegmentedButton(
                    selected = selected == index,
                    onClick = { selected = index },
                    shape = SegmentedButtonDefaults.itemShape(index, sections.size),
                    label = { Text(label) }
                )
            }
        }
        when (selected) {
            0 -> RuleListScreen(navController, viewModel)
            1 -> RoutingScreen(navController, viewModel)
            2 -> AppRoutingScreen(navController, viewModel)
            else -> DnsScreen(navController, viewModel)
        }
    }
}
