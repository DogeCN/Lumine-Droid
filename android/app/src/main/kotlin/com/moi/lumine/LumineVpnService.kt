package com.moi.lumine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.moi.lumine.keepalive.KeepAlive
import com.moi.lumine.repository.AppRoutingMode
import com.moi.lumine.repository.ConfigRepository
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import mobile.AppRouteResolver // This will be available after gomobile bind
import com.moi.lumine.core.bridge.LumineCoreGateway
import org.json.JSONObject

class LumineVpnService : VpnService() {

    @Volatile private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var coreTunFd: Int? = null
    @Volatile private var configName: String = "config" // Default config name
    private val transitionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lumine-lifecycle").apply { isDaemon = false }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + transitionExecutor.asCoroutineDispatcher())
    private val repository by lazy { ConfigRepository(applicationContext) }
    private val core by lazy { LumineCoreGateway.get(applicationContext) }
    @Volatile private var logCursor = 0L
    private val transitionLock = Any()
    @Volatile private var logPumpJob: Job? = null
    @Volatile private var watchdogJob: Job? = null
    @Volatile private var isStarting = false
    @Volatile private var isStopping = false
    @Volatile private var coreStarted = false
    @Volatile private var coreOwnsTunFd = false
    @Volatile private var pendingStopRequested = false
    @Volatile private var pendingReload = false
    @Volatile private var coreStopIssued = false
    @Volatile private var suppressAutoRestart = false
    @Volatile private var lastWatchdogRecoveryAt = 0L
    private var watchdogRecoveryAttempts = 0 // 仅 watchdog 协程内读写

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        if (repository.recordCrashRestart()) {
            suppressAutoRestart = true
            Log.w("LumineVpn", "Too many rapid restarts, suppressing auto-recovery")
            serviceScope.launch {
                FdDiag.dump(filesDir, "restart", "auto-recovery suppressed")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_SET_ACTIVE_CONFIG) {
            intent?.getStringExtra(EXTRA_CONFIG_NAME)?.takeIf { it.isNotBlank() }?.let {
                configName = it
                repository.setSelectedConfigName(it)
                repository.setVpnShouldRun(true, it)
                VpnController.setActiveConfig(it)
            }
            return START_STICKY
        }
        if (action == ACTION_RESTART_CORE) {
            intent?.getStringExtra(EXTRA_CONFIG_NAME)?.takeIf { it.isNotBlank() }?.let {
                configName = it
                repository.setSelectedConfigName(it)
                repository.setVpnShouldRun(true, it)
                restartCoreOnly()
            }
            return START_STICKY
        }
        if (action == ACTION_RELOAD) {
            val reloadConfig = intent.getStringExtra(EXTRA_CONFIG_NAME)?.takeIf { it.isNotBlank() }
                ?: repository.getLastRunningConfigName()
            if (reloadConfig != null) {
                configName = reloadConfig
                repository.setSelectedConfigName(reloadConfig)
                repository.setVpnShouldRun(true, reloadConfig)
                VpnController.setPhase("starting", "正在重建 VPN 路由")
                if (VpnController.state.value.coreRunning || isStarting || isStopping || vpnInterface != null) {
                    pendingReload = true
                    stopVpn()
                } else {
                    startVpn()
                }
            }
            return START_STICKY
        }
        if (action == ACTION_STOP) {
            startForeground(NOTIFICATION_ID, buildNotification("正在停止代理"))
            repository.resetCrashCounter()
            suppressAutoRestart = false
            repository.setVpnShouldRun(false)
            VpnController.setPhase("stopping", "正在停止代理")
            stopVpn()
            return START_NOT_STICKY
        }

        val requestedConfig = intent?.getStringExtra(EXTRA_CONFIG_NAME)?.takeIf { it.isNotBlank() }
        val shouldRecover = requestedConfig == null && repository.shouldVpnBeRunning()
        val targetConfig = requestedConfig ?: if (shouldRecover) repository.getLastRunningConfigName() else null

        if (requestedConfig != null) {
            repository.resetCrashCounter()
            suppressAutoRestart = false
        }

        if (shouldRecover && suppressAutoRestart) {
            Log.w("LumineVpn", "Suppressing auto-recovery after repeated crashes")
            startForeground(NOTIFICATION_ID, buildNotification("已停止自动恢复"))
            repository.setVpnShouldRun(false)
            VpnController.setTunnelActive(false)
            VpnController.setPhase("idle", "多次异常退出，已停止自动恢复代理")
            stopSelf()
            return START_NOT_STICKY
        }

        if (shouldRecover && VpnService.prepare(this) != null) {
            Log.i("LumineVpn", "VPN permission lost, requesting re-authorization")
            startForeground(NOTIFICATION_ID, buildNotification("等待 VPN 授权"))
            VpnController.setPhase("authorizing", "需要重新授权 VPN 权限")
            requestVpnPermissionFromUi()
            return START_STICKY
        }

        if (targetConfig == null) {
            Log.i("LumineVpn", "Ignoring sticky restart without persisted running state")
            startForeground(NOTIFICATION_ID, buildNotification("待机"))
            if (!VpnController.state.value.coreRunning && VpnController.state.value.phase != "error") {
                VpnController.setTunnelActive(false)
                VpnController.setPhase("idle", "点此启动服务")
            }
            return START_STICKY
        }

        configName = targetConfig
        repository.setSelectedConfigName(configName)
        repository.setVpnShouldRun(true, configName)
        if (shouldRecover) {
            VpnController.setPhase("starting", "正在恢复代理")
            Log.i("LumineVpn", "Recovering VPN after service restart with config: $configName")
        }
        startVpn()
        return START_STICKY
    }

    private fun requestVpnPermissionFromUi() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_REQUEST_VPN_PERMISSION, true)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w("LumineVpn", "无法打开授权页面: ${e.message}")
        }
    }

    private fun restartCoreOnly() {
        val canRestart = synchronized(transitionLock) {
            if (isStarting || isStopping || !coreStarted || vpnInterface == null) {
                false
            } else {
                isStarting = true
                true
            }
        }
        if (!canRestart) return
        serviceScope.launch {
            try {
                startForeground(NOTIFICATION_ID, buildNotification("正在更新核心配置"))
                stopLogPump()
                stopWatchdog()
                performCoreShutdownIfNeeded()
                val tun = vpnInterface ?: throw IllegalStateException("VPN interface is not active")
                coreStopIssued = false
                configureCoreRuntime()
                val error = core.start(tun.fd, configName)
                if (error.isNotBlank()) throw IllegalStateException(error)
                coreStarted = true
                coreOwnsTunFd = true
                VpnController.setCoreRunning(true)
                VpnController.setTunnelActive(true)
                VpnController.setActiveConfig(configName)
                VpnController.setPhase("running", "配置已应用，VPN 路由保持不变")
                updateNotification("代理运行中")
                startLogPump()
                startWatchdog()
            } catch (error: Exception) {
                Log.e("LumineVpn", "Core-only restart failed", error)
                VpnController.setCoreRunning(false)
                VpnController.setTunnelActive(false)
                VpnController.setPhase("error", "核心重启失败：${error.message ?: "未知错误"}")
                repository.setVpnShouldRun(false)
                stopVpn()
            } finally {
                isStarting = false
            }
        }
    }

    private suspend fun configureCoreRuntime() {
        core.setWorkingDirectory(filesDir.absolutePath)
        val warpPackages = repository.getWarpRoutingPackages()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && warpPackages.isNotEmpty()) {
            Log.w("LumineVpn", "Per-app WARP routing needs Android 10+; selected apps stay on the normal Lumine route")
        }
        core.setWarpRoutingEnabled(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && warpPackages.isNotEmpty()
        )
        core.setAppRouteResolver(object : AppRouteResolver {
            override fun appRoute(
                protocol: Int,
                localAddress: String,
                localPort: Int,
                remoteAddress: String,
                remotePort: Int
            ): Int {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || warpPackages.isEmpty()) return 0
                return try {
                    val uid = getSystemService(ConnectivityManager::class.java).getConnectionOwnerUid(
                        protocol,
                        InetSocketAddress(InetAddress.getByName(localAddress), localPort),
                        InetSocketAddress(InetAddress.getByName(remoteAddress), remotePort)
                    )
                    if (uid < 0) -1
                    else {
                        val ownerPackages = packageManager.getPackagesForUid(uid) ?: return -1
                        if (ownerPackages.any { it in warpPackages }) 1 else 0
                    }
                } catch (e: Exception) {
                    Log.d("LumineVpn", "Cannot resolve app owner for TUN flow: ${e.message}")
                    -1
                }
            }
        })
    }

    private fun startVpn() {
        synchronized(transitionLock) {
            if (isStarting || isStopping || coreStarted || vpnInterface != null || coreTunFd != null) {
                Log.i("LumineVpn", "Ignoring duplicate start request")
                return
            }
            isStarting = true
            VpnController.setActiveConfig(configName)
            pendingStopRequested = false
            coreStopIssued = false
        }

        try {
            RuntimeLogStore.clearLogs()
            logCursor = 0L
            VpnController.setCoreRunning(false)
            VpnController.setTunnelActive(false)
            VpnController.setPhase("starting", "正在建立 VPN")
            startForeground(NOTIFICATION_ID, buildNotification("正在启动代理"))

            val builder = Builder()
                .setSession("Lumine")
                .setMtu(1500)
                .addAddress("172.19.0.1", 30) // Virtual IP
                .addAddress("fd66:6c75:6d69::1", 64) // Virtual IPv6
                .addDnsServer("172.19.0.2")   // Lumine hijacked DNS
                .addRoute("0.0.0.0", 0)       // Global IPv4 proxy
                .addRoute("::", 0)            // Global IPv6 proxy

            // Keep the app's own sockets out of the VPN to avoid proxy self-loops.
            applyAppRouting(builder)

            val established = builder.establish()
            vpnInterface = established

            if (established != null) {
                val pfd = established
                val fd = pfd.fd
                Log.i("LumineVpn", "Established TUN FD: $fd")
                VpnController.setPhase("starting", "VPN 已建立，正在启动核心")

                serviceScope.launch {
                    try {
                        ensureConfigFile(configName)
                        if (consumePendingStopRequest()) {
                            closePendingTunFd()
                            VpnController.setTunnelActive(false)
                            VpnController.setPhase("idle", "点此启动服务")
                            return@launch
                        }

                        configureCoreRuntime()
                        synchronized(transitionLock) {
                            if (pendingStopRequested) {
                                closePendingTunFd()
                                VpnController.setTunnelActive(false)
                                VpnController.setPhase("idle", "点此启动服务")
                                return@launch
                            }
                            coreOwnsTunFd = true
                        }
                        val error = core.start(fd, configName)
                        closePendingTunFd()
                        if (error.isNotEmpty()) {
                            coreOwnsTunFd = false
                            VpnController.setCoreRunning(false)
                            Log.e("LumineVpn", "Go core failed: $error")
                            updateNotification("启动失败: $error")
                            VpnController.setTunnelActive(false)
                            VpnController.setPhase("error", "启动失败: $error")
                            repository.setVpnShouldRun(false)
                            stopVpn()
                        } else {
                            coreStarted = true
                            VpnController.setCoreRunning(true)
                            Log.i("LumineVpn", "Lumine started successfully")
                            FdDiag.dump(filesDir, "start", "original_fd=$fd engine=dup-close")
                            VpnController.setTunnelActive(true)
                            VpnController.setPhase("running", "代理运行中")
                            updateNotification("代理运行中")
                            startLogPump()
                            startWatchdog()
                            if (consumePendingStopRequest()) {
                                stopVpn()
                            }
                        }
                    } catch (e: Exception) {
                        closePendingTunFd()
                        Log.e("LumineVpn", "Failed to initialize Go core", e)
                        VpnController.setCoreRunning(false)
                        VpnController.setTunnelActive(false)
                        VpnController.setPhase("error", "核心初始化失败")
                        repository.setVpnShouldRun(false)
                        stopVpn()
                    } finally {
                        isStarting = false
                    }
                }
            } else {
                isStarting = false
                VpnController.setTunnelActive(false)
                VpnController.setPhase("error", "VPN 建立失败")
                repository.setVpnShouldRun(false)
                serviceScope.launch {
                    stopServiceShell()
                }
            }
        } catch (e: Exception) {
            Log.e("LumineVpn", "Failed to start VPN", e)
            isStarting = false
            VpnController.setTunnelActive(false)
            VpnController.setPhase("error", "启动 VPN 失败")
            repository.setVpnShouldRun(false)
            serviceScope.launch {
                stopServiceShell()
            }
        }
    }

    private fun stopVpn() {
        val stopShellImmediately = synchronized(transitionLock) {
            if (isStopping) {
                Log.i("LumineVpn", "Ignoring duplicate stop request")
                return@synchronized false
            }
            if (!isStarting && !coreStarted && vpnInterface == null && coreTunFd == null) {
                true
            } else {
                pendingStopRequested = true
                isStopping = true
                false
            }
        }
        if (stopShellImmediately) {
            serviceScope.launch {
                stopWatchdog()
                stopServiceShell()
            }
            return
        }
        serviceScope.launch {
            try {
                stopWatchdog()
                stopLogPump()
                performCoreShutdownIfNeeded()
                FdDiag.dump(filesDir, "stop", "engine stopped")
                pendingStopRequested = false
                VpnController.setTunnelActive(false)

                val tun = synchronized(transitionLock) {
                    val t = vpnInterface
                    vpnInterface = null
                    t
                }
                runCatching { tun?.close() }

                withContext(Dispatchers.Main) {
                    if (pendingReload) return@withContext
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(true)
                        }
                    }
                    stopSelf()
                    if (VpnController.state.value.phase != "error") {
                        VpnController.setPhase("idle", "点此启动服务")
                    }
                }
            } finally {
                isStarting = false
                isStopping = false
            }
            if (pendingReload) {
                pendingReload = false
                withContext(Dispatchers.Main) { startVpn() }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Removing the activity task is not a request to disconnect the VPN.
        // Keep the foreground service and core alive; recovery is only a fallback.
        if (KeepAlive.shouldRun(this)) KeepAlive.scheduleAll(this)
    }

    override fun onDestroy() {
        isServiceRunning = false
        stopWatchdog()
        stopLogPump()
        transitionExecutor.execute {
            performCoreShutdownIfNeeded()
        }
        serviceScope.cancel()
        transitionExecutor.shutdown()
        pendingStopRequested = false
        VpnController.setTunnelActive(false)
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        isStarting = false
        isStopping = false
        if (VpnController.state.value.phase != "error") {
            VpnController.setPhase("idle", "点此启动服务")
        }
        super.onDestroy()
    }

    private fun applyAppRouting(builder: Builder) {
        val mode = repository.getAppRoutingMode()
        val packages = repository.getAppRoutingPackages()
            .filter { it.isNotBlank() && it != packageName }
            .distinct()
        val warpPackages = repository.getWarpRoutingPackages()
            .filter { it.isNotBlank() && it != packageName }
            .distinct()
        when (mode) {
            AppRoutingMode.WHITELIST -> {
                val allowedPackages = (packages + warpPackages).distinct()
                if (allowedPackages.isEmpty()) {
                    builder.addDisallowedApplication(packageName)
                    return
                }
                var added = 0
                allowedPackages.forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                        .onSuccess { added += 1 }
                }
                if (added == 0) {
                    Log.e("LumineVpn", "Whitelist app routing has no valid packages: $packages")
                    throw IllegalStateException("应用分流白名单中的包名全部无效，已中止启动")
                }
            }
            AppRoutingMode.BYPASS -> {
                ((packages - warpPackages.toSet()) + packageName).forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                }
            }
            AppRoutingMode.ALL -> builder.addDisallowedApplication(packageName)
        }
    }

    private fun ensureConfigFile(name: String) {
        val target = File(filesDir, "$name.json")
        if (target.exists()) {
            return
        }

        if (name == "config") {
            val tmp = File(filesDir, "$name.json.tmp")
            assets.open("config_default.json").use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    throw IllegalStateException("Failed to persist default config atomically")
                }
            }
            Log.i("LumineVpn", "Created default config at ${target.absolutePath}")
            return
        }

        throw IllegalStateException("Config file not found: $name.json")
    }

    private fun startLogPump() {
        if (logPumpJob?.isActive == true) {
            return
        }
        logPumpJob = serviceScope.launch {
            while (isActive) {
                publishPendingLogs()
                delay(300)
            }
        }
    }

    private fun stopLogPump() {
        logPumpJob?.cancel()
        logPumpJob = null
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) {
            return
        }
        watchdogJob = serviceScope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)

                if (!repository.shouldVpnBeRunning() || isStarting || isStopping || pendingStopRequested) {
                    continue
                }

                val coreRunning = runCatching { core.isRunning() }.getOrDefault(false)
                if (coreRunning) {
                    continue
                }

                val now = SystemClock.elapsedRealtime()
                if (now - lastWatchdogRecoveryAt > WATCHDOG_STABLE_RESET_MS) {
                    watchdogRecoveryAttempts = 0
                }
                if (now - lastWatchdogRecoveryAt < WATCHDOG_RECOVERY_COOLDOWN_MS) {
                    continue
                }
                lastWatchdogRecoveryAt = now

                Log.w("LumineVpn", "Watchdog detected core/service desync, restarting VPN")
                VpnController.setTunnelActive(false)
                VpnController.setPhase("starting", "检测到核心退出，正在恢复")
                recoverVpnFromWatchdog()
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun publishPendingLogs() {
        val batch = runCatching { JSONObject(core.logsSinceBlocking(logCursor)) }.getOrNull() ?: return
        val entries = batch.optJSONArray("entries") ?: return
        val lines = ArrayList<String>(entries.length() + 1)
        val dropped = batch.optLong("dropped", 0L)
        if (dropped > 0L) lines += "[WARN] $dropped core log entries were overwritten before collection"
        var latest = logCursor
        for (index in 0 until entries.length()) {
            val item = entries.optJSONObject(index) ?: continue
            val sequence = item.optLong("sequence", latest)
            val line = item.optString("line").trimEnd()
            if (line.isNotBlank()) lines += line
            if (sequence > latest) latest = sequence
        }
        logCursor = maxOf(latest, batch.optLong("cursor", latest))
        RuntimeLogStore.appendLogs(lines)
    }

    private fun consumePendingStopRequest(): Boolean {
        synchronized(transitionLock) {
            if (!pendingStopRequested) {
                return false
            }
            pendingStopRequested = false
            return true
        }
    }

    private fun closePendingTunFd() {
        val pfd = synchronized(transitionLock) {
            coreTunFd = null
            val pending = vpnInterface
            vpnInterface = null
            pending
        }
        runCatching { pfd?.close() }
    }

    private suspend fun recoverVpnFromWatchdog() {
        val attempts = ++watchdogRecoveryAttempts

        if (repository.recordCrashRestart()) {
            giveUpWatchdogRecovery("多次快速恢复，已停止自动恢复代理")
            return
        }
        if (attempts > WATCHDOG_MAX_RECOVERY_ATTEMPTS) {
            giveUpWatchdogRecovery("自动恢复次数达到上限，已停止恢复")
            return
        }

        val claimed = synchronized(transitionLock) {
            if (isStarting || isStopping || pendingStopRequested) {
                false
            } else {
                isStopping = true
                true
            }
        }
        if (!claimed) {
            return
        }

        try {
            stopLogPump()
            performCoreShutdownIfNeeded()

            val tun = synchronized(transitionLock) {
                val t = vpnInterface
                vpnInterface = null
                t
            }
            runCatching { tun?.close() }

            closePendingTunFd()
            coreStarted = false
            coreOwnsTunFd = false
            pendingStopRequested = false
        } finally {
            isStarting = false
            isStopping = false
        }

        if (!repository.shouldVpnBeRunning()) {
            stopServiceShell()
            return
        }

        val backoffMs = minOf(
            WATCHDOG_BACKOFF_BASE_MS shl (attempts - 1),
            WATCHDOG_BACKOFF_MAX_MS
        )
        delay(backoffMs)

        if (!repository.shouldVpnBeRunning()) {
            stopServiceShell()
            return
        }
        startVpn()
    }

    private suspend fun giveUpWatchdogRecovery(reason: String) {
        Log.w("LumineVpn", "Watchdog recovery giving up: $reason")
        suppressAutoRestart = true
        repository.setVpnShouldRun(false)
        VpnController.setTunnelActive(false)
        VpnController.setPhase("error", reason)
        stopServiceShell()
    }

    private fun performCoreShutdownIfNeeded() {
        val shouldStopCore = synchronized(transitionLock) {
            if (coreStopIssued) {
                return@synchronized false
            }
            coreStopIssued = true
            coreOwnsTunFd || coreStarted
        }

        if (shouldStopCore) {
            FdDiag.dump(filesDir, "core_stop_before", "coreStarted=$coreStarted coreOwnsTunFd=$coreOwnsTunFd")
            runCatching { core.stopBlocking() }
            FdDiag.dump(filesDir, "core_stop_after", "Go stop returned")
        } else {
            closePendingTunFd()
        }

        publishPendingLogs()
        coreStarted = false
        VpnController.setCoreRunning(false)
        coreOwnsTunFd = false
        coreTunFd = null
    }

    private suspend fun stopServiceShell() {
        VpnController.setTunnelActive(false)
        withContext(Dispatchers.Main) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
            stopSelf()
            if (VpnController.state.value.phase != "error") {
                VpnController.setPhase("idle", "点此启动服务")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(contentText: String): Notification {
        createNotificationChannel()

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Lumine")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Lumine VPN",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_STOP = "STOP"
        const val ACTION_RELOAD = "RELOAD"
        const val ACTION_RESTART_CORE = "RESTART_CORE"
        const val ACTION_SET_ACTIVE_CONFIG = "SET_ACTIVE_CONFIG"
        const val EXTRA_CONFIG_NAME = "CONFIG_NAME"
        const val EXTRA_REQUEST_VPN_PERMISSION = "REQUEST_VPN_PERMISSION"
        private const val NOTIFICATION_CHANNEL_ID = "lumine_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        private const val WATCHDOG_RECOVERY_COOLDOWN_MS = 15_000L
        private const val WATCHDOG_BACKOFF_BASE_MS = 5_000L
        private const val WATCHDOG_BACKOFF_MAX_MS = 5 * 60_000L
        private const val WATCHDOG_MAX_RECOVERY_ATTEMPTS = 6
        private const val WATCHDOG_STABLE_RESET_MS = 5 * 60_000L

        @Volatile
        var isServiceRunning = false
    }
}
