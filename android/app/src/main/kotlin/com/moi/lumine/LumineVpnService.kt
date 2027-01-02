package com.moi.lumine

import android.app.Notification
import android.widget.RemoteViews
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.moi.lumine.keepalive.KeepAlive
import com.moi.lumine.network.NetworkMonitor
import com.moi.lumine.repository.ConfigRepository
import java.io.File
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import mobile.AppRouteResolver // This will be available after gomobile bind
import mobile.Mobile
import org.json.JSONObject
import android.content.res.Configuration

class LumineVpnService : VpnService() {

    // Immutable snapshot of the running config's per-app routing table.
    // Direct, NAT64, and WARP choices are all resolved by Go after the
    // packet enters the TUN; none of them is frozen into Builder.
    @Volatile private var liveAppRouting: Map<String, String> = emptyMap()

    @Volatile private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var coreTunFd: Int? = null
    @Volatile private var configName: String = "config" // Default config name
    private val transitionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lumine-lifecycle").apply { isDaemon = false }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + transitionExecutor.asCoroutineDispatcher())
    private val repository by lazy { ConfigRepository.get(applicationContext) }
    private val transitionLock = Any()
    @Volatile private var logPumpJob: Job? = null
    @Volatile private var watchdogJob: Job? = null
    @Volatile private var notificationJob: Job? = null
    @Volatile private var crashRestartRecorded = false
    @Volatile private var logsRestored = false
    @Volatile private var isStarting = false
    @Volatile private var isStopping = false
    @Volatile private var coreStarted = false
    @Volatile private var coreStartedAtMs = 0L
    // Dedicated thread for the blocking Go stop call so the shutdown
    // path can bound its wait (the lifecycle executor is single-
    // threaded and also backs serviceScope, so reusing it would
    // deadlock the wait).
    private val coreStopExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lumine-core-stop").apply { isDaemon = true }
    }
    @Volatile private var coreOwnsTunFd = false
    @Volatile private var pendingStopRequested = false
    @Volatile private var coreStopIssued = false

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        serviceScope.launch {
            repository.savedConfigFlow.collect { snapshot ->
                if (snapshot == null || snapshot.name != configName) return@collect
                runCatching {
                    liveAppRouting = snapshot.config.appRouting
                }.onFailure {
                    Log.e("LumineVpn", "saved config handling failed", it)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires foreground promotion promptly. Do it before any
        // config, permission, Mobile, or file I/O so startup cannot be killed
        // for a missing foreground notification.
        startForeground(NOTIFICATION_ID, buildNotification("正在启动代理"))
        restorePersistedLogs()
        val action = intent?.action
        if (action == ACTION_STOP) {
            updateNotification("正在停止代理")
            repository.resetCrashCounter()
            repository.setVpnShouldRun(false)
            VpnRuntimeState.setStatus("stopping", "正在停止代理")
            stopVpn()
            return START_NOT_STICKY
        }

        if (!crashRestartRecorded) {
            crashRestartRecorded = true
            val crashRestarts = repository.recordCrashRestart()
            if (crashRestarts >= 2) {
                Log.w("LumineVpn", "Service (re)created after abnormal exit; crash-restart count within window: $crashRestarts")
                serviceScope.launch {
                    FdDiag.dump(filesDir, "restart", "abnormal restart count=$crashRestarts")
                }
            }
        }

        val requestedConfig = intent?.getStringExtra(EXTRA_CONFIG_NAME)?.takeIf { it.isNotBlank() }
        val shouldRecover = requestedConfig == null && repository.shouldVpnBeRunning()
        val targetConfig = requestedConfig ?: if (shouldRecover) repository.getLastRunningConfigName() else null

        if (requestedConfig != null) {
            repository.resetCrashCounter()
        }

        if (shouldRecover && VpnService.prepare(this) != null) {
            Log.i("LumineVpn", "VPN permission lost, requesting re-authorization")
            updateNotification("等待 VPN 授权")
            VpnRuntimeState.setStatus("authorizing", "需要重新授权 VPN 权限")
            requestVpnPermissionFromUi()
            return START_STICKY
        }

        if (targetConfig == null) {
            Log.i("LumineVpn", "Ignoring sticky restart without persisted running state")
            updateNotification("待机")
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
            VpnRuntimeState.setActive(false)
            VpnRuntimeState.setStatus("starting", "正在建立 VPN")
            updateNotification("正在启动代理")

            val builder = Builder()
                .setSession("Lumine")
                .setMtu(1500)
                .addAddress("172.19.0.1", 30) // Virtual IP
                .addAddress("fd66:6c75:6d69::1", 64) // Virtual IPv6
                .addDnsServer("172.19.0.2")   // Lumine hijacked DNS
                .addRoute("0.0.0.0", 0)       // Global IPv4 proxy
                .addRoute("::", 0)            // Global IPv6 proxy

            // Only Lumine's own sockets stay outside the TUN, to prevent
            // proxy self-loops. Direct/NAT64/WARP app choices are resolved
            // dynamically by Go and must not be frozen into this Builder.
            val startConfig = repository.liveConfigForStart(configName)
            liveAppRouting = startConfig?.appRouting.orEmpty()
            runCatching { builder.addDisallowedApplication(packageName) }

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
                        // WARP tunnel starts unconditionally with the
                        // engine; config only decides which flows use it.
                        Mobile.setAppRouteResolver(object : AppRouteResolver {
                            override fun appRoute(
                                protocol: Int,
                                localAddress: String,
                                localPort: Int,
                                remoteAddress: String,
                                remotePort: Int
                            ): Int {
                                val routing = liveAppRouting
                                fun hasExplicitRoute(): Boolean = routing.values.any {
                                    it == "direct" || it == "nat64" || it == "warp"
                                }
                                if (!hasExplicitRoute()) return 0
                                // getConnectionOwnerUid requires Android Q. On
                                // older releases, fail closed rather than send
                                // an explicitly routed app down the wrong exit.
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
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
                                            when {
                                                // A shared UID can contain several
                                                // packages; retain the previous
                                                // WARP > NAT64 > direct precedence.
                                                ownerPackages.any { routing[it] == "warp" } -> 1
                                                ownerPackages.any { routing[it] == "nat64" } -> 2
                                                ownerPackages.any { routing[it] == "direct" } -> 3
                                                else -> 0
                                            }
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
                        val error = Mobile.startLumine(fd.toLong(), configName)
                        // Keep vpnInterface installed while the engine runs:
                        // Go never closes the fd number, so this side
                        // closes the PFD exactly once, in
                        // performCoreShutdownIfNeeded after the engine
                        // stops (raw Go closes bypass fdsan bookkeeping
                        // and caused spurious double-close aborts).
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
                            coreStartedAtMs = SystemClock.elapsedRealtime()
                            Log.i("LumineVpn", "Lumine started successfully")
                            FdDiag.dump(filesDir, "start", "original_fd=$fd engine=pfd-direct")
                            VpnRuntimeState.setActive(true)
                            VpnRuntimeState.setStatus("running", "代理运行中")
                            updateNotification("代理运行中")
                            startLogPump()
                            startNotificationStats()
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
        stopWatchdog()
        stopLogPump()
        stopNotificationStats()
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

    /** Restore a bounded recent suffix without blocking the UI thread. */
    private fun restorePersistedLogs() {
        if (logsRestored) return
        logsRestored = true
        serviceScope.launch {
            val lines = withContext(Dispatchers.IO) {
                val dir = File(filesDir, "logs")
                val files = dir.listFiles().orEmpty()
                    .filter { it.isFile && it.name.matches(Regex("lumine(?:\\.\\d+)?\\.log")) }
                    .sortedBy { file ->
                        if (file.name == "lumine.log") Int.MAX_VALUE
                        else file.name.removePrefix("lumine.").removeSuffix(".log").toIntOrNull() ?: 0
                    }
                val recent = ArrayDeque<String>(1000)
                files.forEach { file ->
                    runCatching {
                        file.useLines { sequence ->
                            sequence.forEach { line ->
                                val clean = line.trimEnd()
                                if (clean.isNotBlank()) {
                                    if (recent.size == 1000) recent.removeFirst()
                                    recent.addLast(clean)
                                }
                            }
                        }
                    }
                }
                recent.toList()
            }
            VpnRuntimeState.restoreLogs(lines)
        }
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
            var misses = 0
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)

                if (!repository.shouldVpnBeRunning() || isStarting || isStopping || pendingStopRequested) {
                    misses = 0
                    continue
                }

                val coreRunning = runCatching { Mobile.isRunning() }.getOrDefault(false)
                if (coreRunning) {
                    misses = 0
                    continue
                }

                // Grace period right after start (the core may still
                // be coming up, especially with no network), then
                // require two consecutive misses before declaring
                // the core dead — a single transient false must
                // never tear down a just-started session.
                if (coreStartedAtMs > 0L &&
                    SystemClock.elapsedRealtime() - coreStartedAtMs < WATCHDOG_START_GRACE_MS
                ) {
                    continue
                }
                misses++
                if (misses < 2) {
                    continue
                }

                Log.e("LumineVpn", "核心已退出但服务仍认为代理在运行；不再自动恢复，等待用户手动重启")
                VpnRuntimeState.setActive(false)
                VpnRuntimeState.setStatus("error", "核心已退出，请手动重启代理")
                repository.setVpnShouldRun(false)
                stopServiceShell()
                break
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
            // Bound the wait: Go's stop self-limits (~5s), but a JNI
            // call must never hold shutdown (and the UI's stopping
            // state) hostage if the core wedges — proceed and let
            // the daemon thread finish in the background.
            val stopFuture = coreStopExecutor.submit { runCatching { Mobile.stopLumine() } }
            try {
                stopFuture.get(10, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                Log.w("LumineVpn", "Go core stop exceeded 10s; proceeding with shutdown")
            }
            closePendingTunFd()
            FdDiag.dump(filesDir, "core_stop_after", "Go stop returned")
        } else {
            closePendingTunFd()
        }

        runCatching { publishPendingLogs() }
        coreStarted = false
        coreOwnsTunFd = false
        coreTunFd = null
    }

    private suspend fun stopServiceShell() {
        stopNotificationStats()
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

    /** Both notification sizes share the same two-column RemoteViews skeleton. */
    private fun notificationSkeleton(status: String): Pair<RemoteViews, RemoteViews> {
        val collapsed = RemoteViews(packageName, R.layout.notification_collapsed)
        val expanded = RemoteViews(packageName, R.layout.notification_expanded)
        listOf(collapsed, expanded).forEach { views ->
            views.setTextViewText(R.id.notif_status, status)
            views.setTextViewText(R.id.notif_down, "—")
            views.setTextViewText(R.id.notif_up, "—")
        }
        expanded.setTextViewText(R.id.notif_tcp, "—")
        expanded.setTextViewText(R.id.notif_udp, "—")
        expanded.setTextViewText(R.id.notif_ipv6, "—")
        expanded.setTextViewText(R.id.notif_warp, "—")
        return collapsed to expanded
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(
        contentText: String,
        bigText: String? = null,
        collapsedViews: RemoteViews? = null,
        expandedViews: RemoteViews? = null
    ): Notification {
        createNotificationChannel()

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Even the initial startup notification is a RemoteViews skeleton;
        // no Mobile.getStats call is needed to show it.
        val skeleton = notificationSkeleton(contentText)
        val collapsed = collapsedViews ?: skeleton.first
        val expanded = expandedViews ?: skeleton.second

        return builder
            .setContentTitle("Lumine")
            .setContentText(bigText ?: contentText)
            .setSmallIcon(R.drawable.ic_notification_diamond)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .build()
    }

    private fun updateNotification(
        contentText: String,
        bigText: String? = null,
        collapsedViews: RemoteViews? = null,
        expandedViews: RemoteViews? = null
    ) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            buildNotification(contentText, bigText, collapsedViews, expandedViews)
        )
    }

    // Mirrors the badge row on the home screen: down/up rates,
    // TCP/UDP connection counts, IPv6 availability and WARP state.
    // Rates derive from cumulative-counter deltas between polls,
    // exactly like HomeScreen's SessionBadges. The notification
    // itself is a true two-column table (label/value rows via
    // RemoteViews): collapsed shows the two rates, expanded adds
    // connection counts, IPv6 and WARP. The plain text forms are
    // kept only as fallbacks for surfaces that ignore custom views.
    private fun startNotificationStats() {
        if (notificationJob?.isActive == true) {
            return
        }
        notificationJob = serviceScope.launch {
            var prevDown: Long? = null
            var prevUp: Long? = null
            var prevAtMs = 0L
            var lastShown = ""
            while (isActive) {
                delay(NOTIFICATION_POLL_MS)
                val snapshot = runCatching {
                    val json = JSONObject(Mobile.getStats())
                    val nowMs = System.currentTimeMillis()
                    val curDown = json.optLong("down", 0L)
                    val curUp = json.optLong("up", 0L)
                    val dtMs = nowMs - prevAtMs
                    val down = notificationRateText(prevDown, curDown, dtMs)
                    val up = notificationRateText(prevUp, curUp, dtMs)
                    prevDown = curDown
                    prevUp = curUp
                    prevAtMs = nowMs
                    val tcp = json.optLong("tcp_active", json.optLong("tcp_conns", 0L))
                    val udp = json.optLong("udp_active", json.optLong("udp_conns", 0L))
                    val warp = runCatching { Mobile.warpRouteStatus() }.getOrDefault("off")
                    val ipv6Text = when (NetworkMonitor.status.value.ipv6Available) {
                        true -> "IPv6 可用"
                        false -> "IPv6 不可用"
                        else -> "IPv6 检测中"
                    }
                    val warpText = when (warp) {
                        "on" -> "已连接"
                        "starting" -> "连接中"
                        "failed" -> "连接失败"
                        else -> "未开启"
                    }
                    val collapsed = "下行 $down，上行 $up"
                    val expanded = "下行 $down\n" +
                        "上行 $up\n" +
                        "TCP $tcp\n" +
                        "UDP $udp\n" +
                        ipv6Text + "\n" +
                        warpText
                    val notificationViews = notificationSkeleton("代理运行中")
                    val collapsedViews = notificationViews.first
                    val expandedViews = notificationViews.second
                    collapsedViews.setTextViewText(R.id.notif_down, down)
                    collapsedViews.setTextViewText(R.id.notif_up, up)
                    expandedViews.setTextViewText(R.id.notif_down, down)
                    expandedViews.setTextViewText(R.id.notif_up, up)
                    expandedViews.setTextViewText(R.id.notif_tcp, tcp.toString())
                    expandedViews.setTextViewText(R.id.notif_udp, udp.toString())
                    expandedViews.setTextViewText(R.id.notif_ipv6, ipv6Text)
                    expandedViews.setTextViewText(R.id.notif_warp, warpText)
                    runCatching {
                    if (Build.VERSION.SDK_INT >= 31) {
                        // Device-verified: both the XML day/night
                        // resources and this uiMode read resolve
                        // inverted for notification custom views
                        // (dark panel renders dark text and vice
                        // versa), so the mapping is flipped here
                        // and in the XML colors to land correctly.
                        val nightMode = (resources.configuration.uiMode and
                            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                        val textColor = resources.getColor(
                            if (nightMode) android.R.color.primary_text_dark
                            else android.R.color.primary_text_light,
                            theme
                        )
                        listOf(
                            R.id.notif_status,
                            R.id.notif_down_label, R.id.notif_down,
                            R.id.notif_up_label, R.id.notif_up
                        ).forEach { collapsedViews.setTextColor(it, textColor) }
                        listOf(
                            R.id.notif_status,
                            R.id.notif_down_label, R.id.notif_down,
                            R.id.notif_up_label, R.id.notif_up,
                            R.id.notif_tcp_label, R.id.notif_tcp,
                            R.id.notif_udp_label, R.id.notif_udp,
                            R.id.notif_ipv6_label, R.id.notif_ipv6,
                            R.id.notif_warp_label, R.id.notif_warp
                        ).forEach { expandedViews.setTextColor(it, textColor) }
                    }
                    }
                    Triple(collapsed, expanded, collapsedViews to expandedViews)
                }.getOrNull() ?: continue
                if (snapshot.second != lastShown) {
                    lastShown = snapshot.second
                    val views = snapshot.third
                    runCatching {
                        updateNotification(snapshot.first, snapshot.second, views.first, views.second)
                    }.onFailure {
                        updateNotification(snapshot.first, snapshot.second)
                    }
                }
            }
        }
    }

    private fun stopNotificationStats() {
        notificationJob?.cancel()
        notificationJob = null
    }

    private fun notificationRateText(prev: Long?, cur: Long, dtMs: Long): String {
        if (prev == null || dtMs <= 0L || cur < prev) return "0 B/s"
        return notificationFormatBytes((cur - prev) * 1000L / dtMs) + "/s"
    }

    private fun notificationFormatBytes(bytes: Long): String {
        if (bytes < 0) return "-"
        if (bytes < 1024L) return "$bytes B"
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024f)
        return String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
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
        private const val NOTIFICATION_POLL_MS = 2000L
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        private const val WATCHDOG_START_GRACE_MS = 15_000L

        @Volatile
        var isServiceRunning = false
    }
}
