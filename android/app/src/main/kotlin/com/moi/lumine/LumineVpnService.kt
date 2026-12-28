package com.moi.lumine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.moi.lumine.keepalive.KeepAlive
import com.moi.lumine.repository.ConfigRepository
import java.io.File
import java.io.FileDescriptor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
import mobile.Mobile

class LumineVpnService : VpnService() {

    // Mid-session WARP selection changes: flip the Go-side enabled flag and
    // start/stop the tunnel without restarting the VPN. (Builder-level
    // allowed/disallowed lists still require a restart — Android freezes
    // them at establish().)
    private val warpRoutingListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == repository.warpRoutingPackagesKey()) {
            // SharedPreferences fires listeners synchronously on the
            // caller's thread — the UI thread when apply() comes from
            // a screen — and tunnel start/stop does network IO.
            // Dispatch to the transition executor so selection changes
            // never freeze the UI.
            transitionExecutor.execute {
                if (Mobile.isRunning()) {
                    val pkgs = repository.getWarpRoutingPackages()
                    val enabled = pkgs.isNotEmpty()
                    Mobile.setWarpRoutingEnabled(enabled)
                    if (enabled) Mobile.ensureWarpRoute() else Mobile.stopWarpRoute()
                    Log.i("LumineVpn", "WARP app selection changed mid-session: ${pkgs.size} app(s)")
                }
            }
        }
    }

    @Volatile private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var coreTunFd: Int? = null

    // Bionic-tracked dup of the TUN fd handed to the Go engine.
    // Owned (and closed exactly once) by this side; Go never
    // closes the number (raw closes bypass fdsan bookkeeping and
    // caused spurious double-close aborts on Stop).
    @Volatile private var coreDupFd: FileDescriptor? = null
    @Volatile private var configName: String = "config" // Default config name
    private val transitionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lumine-lifecycle").apply { isDaemon = false }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + transitionExecutor.asCoroutineDispatcher())
    private val repository by lazy { ConfigRepository(applicationContext) }
    private val transitionLock = Any()
    @Volatile private var logPumpJob: Job? = null
    @Volatile private var watchdogJob: Job? = null
    @Volatile private var isStarting = false
    @Volatile private var isStopping = false
    @Volatile private var coreStarted = false
    @Volatile private var coreOwnsTunFd = false
    @Volatile private var pendingStopRequested = false
    @Volatile private var coreStopIssued = false
    @Volatile private var suppressAutoRestart = false
    @Volatile private var lastWatchdogRecoveryAt = 0L
    private var watchdogRecoveryAttempts = 0 // 仅 watchdog 协程内读写

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        repository.registerWarpRoutingListener(warpRoutingListener)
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
        if (action == ACTION_STOP) {
            startForeground(NOTIFICATION_ID, buildNotification("正在停止代理"))
            repository.resetCrashCounter()
            suppressAutoRestart = false
            repository.setVpnShouldRun(false)
            VpnRuntimeState.setStatus("stopping", "正在停止代理")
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
            VpnRuntimeState.setActive(false)
            VpnRuntimeState.setStatus("idle", "多次异常退出，已停止自动恢复代理")
            stopSelf()
            return START_NOT_STICKY
        }

        if (shouldRecover && VpnService.prepare(this) != null) {
            Log.i("LumineVpn", "VPN permission lost, requesting re-authorization")
            startForeground(NOTIFICATION_ID, buildNotification("等待 VPN 授权"))
            VpnRuntimeState.setStatus("authorizing", "需要重新授权 VPN 权限")
            requestVpnPermissionFromUi()
            return START_STICKY
        }

        if (targetConfig == null) {
            Log.i("LumineVpn", "Ignoring sticky restart without persisted running state")
            startForeground(NOTIFICATION_ID, buildNotification("待机"))
            if (!Mobile.isRunning() && VpnRuntimeState.status.value.phase != "error") {
                VpnRuntimeState.setActive(false)
                VpnRuntimeState.setStatus("idle", "点此启动服务")
            }
            return START_STICKY
        }

        configName = targetConfig
        repository.setSelectedConfigName(configName)
        repository.setVpnShouldRun(true, configName)
        if (shouldRecover) {
            VpnRuntimeState.setStatus("starting", "正在恢复代理")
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

    private fun startVpn() {
        synchronized(transitionLock) {
            if (isStarting || isStopping || coreStarted || vpnInterface != null || coreTunFd != null) {
                Log.i("LumineVpn", "Ignoring duplicate start request")
                return
            }
            isStarting = true
            pendingStopRequested = false
            coreStopIssued = false
        }

        try {
            VpnRuntimeState.clearLogs()
            VpnRuntimeState.setActive(false)
            VpnRuntimeState.setStatus("starting", "正在建立 VPN")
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
                VpnRuntimeState.setStatus("starting", "VPN 已建立，正在启动核心")

                serviceScope.launch {
                    try {
                        ensureConfigFile(configName)
                        if (consumePendingStopRequest()) {
                            closePendingTunFd()
                            VpnRuntimeState.setActive(false)
                            VpnRuntimeState.setStatus("idle", "点此启动服务")
                            return@launch
                        }

                        Mobile.setWorkingDir(filesDir.absolutePath)
                        val warpPackages = repository.getWarpRoutingPackages()
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && warpPackages.isNotEmpty()) {
                            Log.w("LumineVpn", "Per-app WARP routing needs Android 10+; selected apps stay on the normal Lumine route")
                        }
                        Mobile.setWarpRoutingEnabled(
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && warpPackages.isNotEmpty()
                        )
                        Mobile.setAppRouteResolver(object : AppRouteResolver {
                            override fun appRoute(
                                protocol: Int,
                                localAddress: String,
                                localPort: Int,
                                remoteAddress: String,
                                remotePort: Int
                            ): Int {
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
                                val liveWarpPackages = repository.getWarpRoutingPackages()
                                if (liveWarpPackages.isEmpty()) return 0
                                fun lookupOwnerRoute(): Int {
                                    return try {
                                        val uid = getSystemService(ConnectivityManager::class.java).getConnectionOwnerUid(
                                            protocol,
                                            InetSocketAddress(InetAddress.getByName(localAddress), localPort),
                                            InetSocketAddress(InetAddress.getByName(remoteAddress), remotePort)
                                        )
                                        if (uid < 0) -1
                                        else {
                                            val ownerPackages = packageManager.getPackagesForUid(uid) ?: return -1
                                            if (ownerPackages.any { it in liveWarpPackages }) 1 else 0
                                        }
                                    } catch (e: Exception) {
                                        Log.d("LumineVpn", "Cannot resolve app owner for TUN flow: ${e.message}")
                                        -1
                                    }
                                }
                                val first = lookupOwnerRoute()
                                if (first != -1) return first
                                // Socket-owner lookups race socket registration in
                                // the kernel; one brief retry recovers most
                                // transient failures before giving up.
                                runCatching { Thread.sleep(150) }
                                return lookupOwnerRoute()
                            }
                        })
                        synchronized(transitionLock) {
                            if (pendingStopRequested) {
                                closePendingTunFd()
                                VpnRuntimeState.setActive(false)
                                VpnRuntimeState.setStatus("idle", "点此启动服务")
                                return@launch
                            }
                            coreOwnsTunFd = true
                        }
                        val engineFd = Os.dup(pfd.fileDescriptor)
                        synchronized(transitionLock) { coreDupFd = engineFd }
                        val error = Mobile.startLumine(engineFd.fd.toLong(), configName)
                        closePendingTunFd()
                        if (error.isNotEmpty()) {
                            coreOwnsTunFd = false
                            Log.e("LumineVpn", "Go core failed: $error")
                            updateNotification("启动失败: $error")
                            VpnRuntimeState.setActive(false)
                            VpnRuntimeState.setStatus("error", "启动失败: $error")
                            repository.setVpnShouldRun(false)
                            stopVpn()
                        } else {
                            coreStarted = true
                            Log.i("LumineVpn", "Lumine started successfully")
                            FdDiag.dump(filesDir, "start", "original_fd=$fd engine_dup=${engineFd.fd}")
                            VpnRuntimeState.setActive(true)
                            VpnRuntimeState.setStatus("running", "代理运行中")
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
                        VpnRuntimeState.setActive(false)
                        VpnRuntimeState.setStatus("error", "核心初始化失败")
                        repository.setVpnShouldRun(false)
                        stopVpn()
                    } finally {
                        isStarting = false
                    }
                }
            } else {
                isStarting = false
                VpnRuntimeState.setActive(false)
                VpnRuntimeState.setStatus("error", "VPN 建立失败")
                repository.setVpnShouldRun(false)
                serviceScope.launch {
                    stopServiceShell()
                }
            }
        } catch (e: Exception) {
            Log.e("LumineVpn", "Failed to start VPN", e)
            isStarting = false
            VpnRuntimeState.setActive(false)
            VpnRuntimeState.setStatus("error", "启动 VPN 失败")
            repository.setVpnShouldRun(false)
            serviceScope.launch {
                stopServiceShell()
            }
        }
    }

    // Step markers appended to the Go session log so a process
    // death during stop can be localized from the next export
    // even when the death itself (Go runtime fatal) leaves no
    // stack anywhere else.
    private fun traceStop(step: String) {
        runCatching {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            File(filesDir, "logs/lumine.log").appendText("$stamp INFO  [stop-trace] step=$step pid=${android.os.Process.myPid()}\n")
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
                traceStop("shell-stop")
                stopWatchdog()
                stopServiceShell()
            }
            return
        }
        serviceScope.launch {
            try {
                traceStop("shutdown:start")
                stopWatchdog()
                stopLogPump()
                performCoreShutdownIfNeeded()
                traceStop("core-shutdown-done")
                FdDiag.dump(filesDir, "stop", "engine stopped")
                traceStop("fd-dump-done")
                pendingStopRequested = false
                VpnRuntimeState.setActive(false)

                val tun = synchronized(transitionLock) {
                    val t = vpnInterface
                    vpnInterface = null
                    t
                }
                runCatching { tun?.close() }
                traceStop("tun-closed")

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
                    traceStop("stopSelf-done")
                    if (VpnRuntimeState.status.value.phase != "error") {
                        VpnRuntimeState.setStatus("idle", "点此启动服务")
                    }
                }
            } catch (e: Exception) {
                // Shutdown must never crash the process: an uncaught
                // exception in this supervisor-scope child would reach the
                // default uncaught-exception handler and kill the app.
                Log.e("LumineVpn", "Stop failed", e)
            } finally {
                isStarting = false
                isStopping = false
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
        traceStop("onDestroy")
        isServiceRunning = false
        runCatching { repository.unregisterWarpRoutingListener(warpRoutingListener) }
        stopWatchdog()
        stopLogPump()
        transitionExecutor.execute {
            performCoreShutdownIfNeeded()
        }
        serviceScope.cancel()
        transitionExecutor.shutdown()
        pendingStopRequested = false
        VpnRuntimeState.setActive(false)
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        isStarting = false
        isStopping = false
        if (VpnRuntimeState.status.value.phase != "error") {
            VpnRuntimeState.setStatus("idle", "点此启动服务")
        }
        super.onDestroy()
    }

    private fun applyAppRouting(builder: Builder) {
        // Single semantics (no routing modes): every app enters the
        // tunnel by default; the direct list bypasses it at the VPN
        // layer. Per-connection default/WARP decisions happen in the
        // app-route resolver.
        val directPackages = repository.getAppRoutingPackages()
            .filter { it.isNotBlank() && it != packageName }
            .distinct()
        (directPackages + packageName).forEach { pkg ->
            runCatching { builder.addDisallowedApplication(pkg) }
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

                val coreRunning = runCatching { Mobile.isRunning() }.getOrDefault(false)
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
                VpnRuntimeState.setActive(false)
                VpnRuntimeState.setStatus("starting", "检测到核心退出，正在恢复")
                recoverVpnFromWatchdog()
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun publishPendingLogs() {
        val newLogs = Mobile.getLogs()
        if (newLogs.isBlank()) {
            return
        }
        val lines = newLogs
            .lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .toList()
        VpnRuntimeState.appendLogs(lines)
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

    private fun closeCoreDupFd() {
        val dup = synchronized(transitionLock) {
            val pending = coreDupFd
            coreDupFd = null
            pending
        }
        if (dup != null) {
            runCatching { Os.close(dup) }
        }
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
        VpnRuntimeState.setActive(false)
        VpnRuntimeState.setStatus("error", reason)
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
            runCatching { Mobile.stopLumine() }
            closeCoreDupFd()
            FdDiag.dump(filesDir, "core_stop_after", "Go stop returned")
        } else {
            closePendingTunFd()
            closeCoreDupFd()
        }

        runCatching { publishPendingLogs() }
        coreStarted = false
        coreOwnsTunFd = false
        coreTunFd = null
    }

    private suspend fun stopServiceShell() {
        closeCoreDupFd()
        VpnRuntimeState.setActive(false)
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
            if (VpnRuntimeState.status.value.phase != "error") {
                VpnRuntimeState.setStatus("idle", "点此启动服务")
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
