package com.moi.lumine

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.moi.lumine.repository.ConfigRepository
import com.moi.lumine.ui.ConfigViewModel
import com.moi.lumine.ui.Screen
import com.moi.lumine.ui.screens.*
import com.moi.lumine.ui.theme.LumineTheme
import com.moi.lumine.ui.theme.ThemePrefs
import com.moi.lumine.ui.theme.isDark
import mobile.Mobile

private const val NAV_SLIDE_MS = 350

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        // Load the appearance choices before the first frame so the theme never flashes.
        ThemePrefs.init(applicationContext)
        setContent {
            val theme by ThemePrefs.settings.collectAsState()
            val darkTheme = theme.isDark(isSystemInDarkTheme())
            LumineTheme(
                darkTheme = darkTheme,
                dynamicColor = theme.dynamicColor,
                amoled = theme.amoled
            ) {
                SideEffect {
                    WindowInsetsControllerCompat(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !darkTheme
                        isAppearanceLightNavigationBars = !darkTheme
                    }
                }
                MainContainer(
                    requestVpnPermission = intent
                        ?.getBooleanExtra(LumineVpnService.EXTRA_REQUEST_VPN_PERMISSION, false) == true
                )
            }
        }
    }
}

@Composable
fun MainContainer(requestVpnPermission: Boolean = false) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val viewModel: ConfigViewModel = viewModel()
    val vpnStatus by viewModel.vpnStatus.collectAsState()
    val configError by viewModel.configError.collectAsState()
    configError?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::dismissConfigError,
            shape = MaterialTheme.shapes.extraLarge,
            title = { Text("配置操作失败") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = viewModel::dismissConfigError) { Text("确定") } }
        )
    }
    var toggleLocked by rememberSaveable { mutableStateOf(false) }
    var lastToggleAt by rememberSaveable { mutableLongStateOf(0L) }

    LaunchedEffect(vpnStatus.phase) {
        if (vpnStatus.phase != "authorizing" && vpnStatus.phase != "starting" && vpnStatus.phase != "stopping") {
            kotlinx.coroutines.delay(650)
            toggleLocked = false
        } else {
            // Safety net: a transitional phase that never settles
            // (service wedged mid-start/stop) must not lock the
            // toggle forever; release after a generous timeout so
            // the next tap can drive recovery.
            kotlinx.coroutines.delay(20000)
            toggleLocked = false
        }
    }

    LaunchedEffect(Unit) {
        var showing = -1
        while (true) {
            kotlinx.coroutines.delay(200)
            val remain = ToggleCooldown.remainingMs()
            if (remain > 0L) {
                val seconds = ((remain + 999) / 1000).toInt().coerceAtLeast(1)
                if (seconds != showing) {
                    showing = seconds
                    val phase = VpnRuntimeState.status.value.phase
                    VpnRuntimeState.setStatus(phase, "点击频率过高，请 $seconds 秒后再试")
                }
            } else if (showing >= 0) {
                showing = -1
                val phase = VpnRuntimeState.status.value.phase
                val restored = when (phase) {
                    "running" -> "代理运行中"
                    "idle" -> "点此启动服务"
                    "error" -> "启动失败，点击重试"
                    else -> null
                }
                if (restored != null) {
                    VpnRuntimeState.setStatus(phase, restored)
                }
            }
        }
    }
    
    val vpnRequestLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            VpnRuntimeState.setStatus("starting", "权限已授予，正在启动服务")
            val intent = Intent(context, LumineVpnService::class.java).apply {
                putExtra("CONFIG_NAME", viewModel.selectedConfigName.value)
            }
            ContextCompat.startForegroundService(context, intent)
        } else {
            VpnRuntimeState.setStatus("idle", "VPN 权限未授予")
            toggleLocked = false
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    // Notifications are requested at app open; VPN authorization
    // stays at connect time (see startVpn).
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(Unit) {
        val shouldAutoRecover = requestVpnPermission ||
            (ConfigRepository.get(context).shouldVpnBeRunning() && !LumineVpnService.isServiceRunning)
        if (!shouldAutoRecover) return@LaunchedEffect

        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            VpnRuntimeState.setStatus("authorizing", "需要重新授权 VPN 权限")
            vpnRequestLauncher.launch(vpnIntent)
        } else {
            VpnRuntimeState.setStatus("starting", "正在恢复代理")
            val intent = Intent(context, LumineVpnService::class.java).apply {
                putExtra("CONFIG_NAME", viewModel.selectedConfigName.value)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    fun startVpn() {
        val now = SystemClock.elapsedRealtime()
        if (toggleLocked || now - lastToggleAt < 650L) {
            return
        }
        toggleLocked = true
        lastToggleAt = now
        val vpnIntent = VpnService.prepare(context)
        if (vpnIntent != null) {
            VpnRuntimeState.setStatus("authorizing", "等待 VPN 权限授权")
            vpnRequestLauncher.launch(vpnIntent)
        } else {
            VpnRuntimeState.setStatus("starting", "正在启动服务")
            val intent = Intent(context, LumineVpnService::class.java).apply {
                putExtra("CONFIG_NAME", viewModel.selectedConfigName.value)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    fun stopVpn() {
        val now = SystemClock.elapsedRealtime()
        if (toggleLocked || now - lastToggleAt < 650L) {
            return
        }
        toggleLocked = true
        lastToggleAt = now
        VpnRuntimeState.setStatus("stopping", "正在停止代理")
        val intent = Intent(context, LumineVpnService::class.java).apply {
            action = "STOP"
        }
        runCatching {
            context.startService(intent)
        }.onFailure {
            VpnRuntimeState.setStatus("error", "停止服务失败")
            toggleLocked = false
        }
    }

    fun handleToggle() {
        if (ToggleCooldown.acquire() != ToggleCooldown.Result.ALLOWED) {
            return
        }
        if (VpnRuntimeState.isVpnActive.value) {
            stopVpn()
        } else {
            startVpn()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { innerPadding ->
        // Plain horizontal slides between home and its sub-pages: the new page
        // enters from the right while the old one drifts a third of the width to
        // the left, and back. No scale, no fade. The predictive-back pair plays
        // the same slides under the finger (Android 14+ back preview).
        NavHost(
            navController = navController,
            startDestination = Screen.Home.route,
            modifier = Modifier.padding(innerPadding),
            enterTransition = { slideInHorizontally(tween(NAV_SLIDE_MS)) { it } },
            exitTransition = { slideOutHorizontally(tween(NAV_SLIDE_MS)) { -it / 3 } },
            popEnterTransition = { slideInHorizontally(tween(NAV_SLIDE_MS)) { -it / 3 } },
            popExitTransition = { slideOutHorizontally(tween(NAV_SLIDE_MS)) { it } },
            predictivePopEnterTransition = { slideInHorizontally(tween(NAV_SLIDE_MS)) { -it / 3 } },
            predictivePopExitTransition = { slideOutHorizontally(tween(NAV_SLIDE_MS)) { it } }
        ) {
            composable(Screen.Home.route) {
                HomeScreen(
                    navController = navController,
                    viewModel = viewModel,
                    onToggle = { handleToggle() }
                )
            }
            composable(Screen.Rules.route) { RuleListScreen(navController, viewModel) }
            composable(
                Screen.RuleDetail.route,
                arguments = listOf(
                    navArgument("type") { type = NavType.StringType }
                )
            ) { backStackEntry ->
                val type = backStackEntry.arguments?.getString("type") ?: ""
                RuleEditorScreen(navController, viewModel, type)
            }
            composable(Screen.Settings.route) { GlobalSettingsScreen(navController, viewModel) }
            composable(Screen.Logs.route) { LogScreen(navController, viewModel) }
            composable(Screen.Nat64.route) { ProxiesScreen(navController, viewModel) }
            composable(Screen.AppRouting.route) { AppRoutingScreen(navController, viewModel) }
            composable(Screen.Dns.route) { DnsScreen(navController, viewModel) }
            composable(Screen.LearnMonitor.route) { LearnMonitorScreen(navController, viewModel) }
        }
    }
}

@Composable
fun TestScreen(onStart: () -> Unit) {
    var version by remember { mutableStateOf("Loading...") }
    val spliceMsg = remember { Mobile.helloSplice() }

    LaunchedEffect(Unit) {
        version = Mobile.getVersion()
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = "Lumine Mobile", style = MaterialTheme.typography.headlineMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = "Version: $version")
        Text(text = "Syscall Test: $spliceMsg")
        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = onStart) {
            Text("Start VPN")
        }
    }
}
