package com.moi.lumine

import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.repository.ConfigRepository
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import com.moi.lumine.ui.screens.ActivityScreen
import com.moi.lumine.ui.screens.ConnectScreen
import com.moi.lumine.ui.screens.GlobalSettingsScreen
import com.moi.lumine.ui.screens.RuleEditorScreen
import com.moi.lumine.ui.screens.SubscriptionScreen
import com.moi.lumine.ui.screens.TrafficScreen
import com.moi.lumine.ui.theme.LumineTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LumineTheme {
                RootScaffold(
                    requestVpnPermission = intent
                        ?.getBooleanExtra(LumineVpnService.EXTRA_REQUEST_VPN_PERMISSION, false) == true
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RootScaffold(requestVpnPermission: Boolean = false) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val viewModel: ConfigViewModel = viewModel()
    val vpnStatus by viewModel.vpnStatus.collectAsState()
    val activeConfig by viewModel.currentConfig.collectAsState()
    val networkStatus by NetworkMonitor.status.collectAsState()
    val configError by viewModel.configError.collectAsState()
    configError?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::dismissConfigError,
            title = { Text("配置操作失败") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = viewModel::dismissConfigError) { Text("确定") } }
        )
    }
    LaunchedEffect(activeConfig.nat64Mode, activeConfig.defaultPolicy.nat64Prefix, networkStatus.nat64Prefix) {
        if (activeConfig.nat64Mode == "auto") {
            val detectedPrefix = networkStatus.nat64Prefix?.let { prefix ->
                if (prefix.contains('/')) prefix else "$prefix/96"
            }
            if (activeConfig.defaultPolicy.nat64Prefix != detectedPrefix) {
                viewModel.updateConfig(activeConfig.copy(defaultPolicy = activeConfig.defaultPolicy.copy(nat64Prefix = detectedPrefix)))
                viewModel.saveConfig()
            }
        }
    }
    var toggleLocked by rememberSaveable { mutableStateOf(false) }
    var lastToggleAt by rememberSaveable { mutableLongStateOf(0L) }
    val currentRoute = navController.currentBackStackEntryAsState().value?.destination?.route
    val primaryRoutes = setOf(Screen.Connect.route, Screen.Traffic.route, Screen.Activity.route)
    val showMainNavigation = currentRoute?.let { it in primaryRoutes || it == Screen.RuleDetail.route } == true

    LaunchedEffect(vpnStatus.phase) {
        if (vpnStatus.phase !in setOf("authorizing", "starting", "stopping")) {
            kotlinx.coroutines.delay(650L)
            toggleLocked = false
        }
    }

    LaunchedEffect(Unit) {
        var showing = -1
        while (true) {
            kotlinx.coroutines.delay(200L)
            val remain = ToggleCooldown.remainingMs()
            if (remain > 0L) {
                val seconds = ((remain + 999L) / 1000L).toInt().coerceAtLeast(1)
                if (seconds != showing) {
                    showing = seconds
                    VpnController.setPhase(VpnController.state.value.phase, "点击频率过高，请 $seconds 秒后再试")
                }
            } else if (showing >= 0) {
                showing = -1
                val phase = VpnController.state.value.phase
                val restored = when (phase) {
                    "running" -> "代理运行中"
                    "idle" -> "点此启动服务"
                    "error" -> "启动失败，点击重试"
                    else -> null
                }
                if (restored != null) VpnController.setPhase(phase, restored)
            }
        }
    }

    val vpnRequestLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            VpnController.setPhase("starting", "权限已授予，正在启动服务")
            VpnController.requestStart(context, viewModel.selectedConfigName.value)
        } else {
            VpnController.setPhase("idle", "VPN 权限未授予")
            toggleLocked = false
        }
    }

    LaunchedEffect(Unit) {
        val shouldAutoRecover = requestVpnPermission ||
            (ConfigRepository(context).shouldVpnBeRunning() && !LumineVpnService.isServiceRunning)
        if (!shouldAutoRecover) return@LaunchedEffect
        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            VpnController.setPhase("authorizing", "需要重新授权 VPN 权限")
            vpnRequestLauncher.launch(vpnIntent)
        } else {
            VpnController.setPhase("starting", "正在恢复代理")
            VpnController.requestStart(context, viewModel.selectedConfigName.value)
        }
    }

    fun toggleVpn() {
        val now = SystemClock.elapsedRealtime()
        if (toggleLocked || now - lastToggleAt < 650L) return
        if (ToggleCooldown.acquire() != ToggleCooldown.Result.ALLOWED) return
        toggleLocked = true
        lastToggleAt = now
        if (VpnController.state.value.tunnelActive) {
            VpnController.setPhase("stopping", "正在停止代理")
            VpnController.requestStop(context)
        } else {
            val vpnIntent = VpnService.prepare(context)
            if (vpnIntent != null) {
                VpnController.setPhase("authorizing", "等待 VPN 权限授权")
                vpnRequestLauncher.launch(vpnIntent)
            } else {
                VpnController.setPhase("starting", "正在启动服务")
                VpnController.requestStart(context, viewModel.selectedConfigName.value)
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (currentRoute == Screen.Connect.route) {
                TopAppBar(
                    title = { Text("Lumine") },
                    actions = {
                        IconButton(onClick = { navController.navigate(Screen.Settings.route) }) {
                            Icon(Icons.Default.Settings, contentDescription = "设置")
                        }
                    }
                )
            }
        },
        bottomBar = {
            if (showMainNavigation) {
                NavigationBar {
                    listOf(
                        Triple(Screen.Connect.route, "连接", Icons.Default.Home),
                        Triple(Screen.Traffic.route, "流量", Icons.Default.Dns),
                        Triple(Screen.Activity.route, "动态", Icons.Default.Description)
                    ).forEach { (route, label, icon) ->
                        NavigationBarItem(
                            selected = currentRoute == route || (currentRoute == Screen.RuleDetail.route && route == Screen.Traffic.route),
                            onClick = {
                                navController.navigate(route) {
                                    popUpTo(Screen.Connect.route) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Connect.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(Screen.Connect.route) {
                ConnectScreen(navController, viewModel, onToggle = { toggleVpn() })
            }
            composable(Screen.Traffic.route) { TrafficScreen(navController, viewModel) }
            composable(Screen.Activity.route) { ActivityScreen(navController, viewModel) }
            composable(Screen.Subscriptions.route) { SubscriptionScreen(navController, viewModel) }
            composable(
                Screen.RuleDetail.route,
                arguments = listOf(navArgument("type") { type = NavType.StringType })
            ) { entry ->
                RuleEditorScreen(navController, viewModel, entry.arguments?.getString("type") ?: "")
            }
            composable(Screen.Settings.route) { GlobalSettingsScreen(navController, viewModel) }
        }
    }
}
