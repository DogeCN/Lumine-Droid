package com.moi.lumine

import android.app.Application
import android.util.Log
import com.moi.lumine.keepalive.KeepAlive
import com.moi.lumine.network.ConnectionOwnerResolver
import com.moi.lumine.network.NetworkMonitor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import mobile.Mobile

class LumineApp : Application() {
    override fun onCreate() {
        super.onCreate()
        installCrashLogHandler()
        runCatching {
            val dir = File(filesDir, "logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            File(dir, "process_starts.log").appendText("$stamp pid=${android.os.Process.myPid()}\n")
        }
        enableFdsanWarnIfFlagged()

        if (KeepAlive.shouldRun(this)) {
            KeepAlive.scheduleAll(this)
        }

        NetworkMonitor.start(this)
        installConnectionOwnerResolver()
    }

    /**
     * Lets the connection audit name the app behind every flow. Installed once
     * for the life of the process (it is not the per-app routing resolver the
     * VPN service owns, so stopping the tunnel never clears it), off the main
     * thread because the first touch of the native library initializes Go.
     */
    private fun installConnectionOwnerResolver() {
        val resolver = ConnectionOwnerResolver(this)
        Thread({
            runCatching { Mobile.setConnOwnerResolver(resolver) }
                .onFailure { Log.w("LumineApp", "connection owner resolver not installed: ${it.message}") }
        }, "lumine-owner-resolver").start()
    }

    private fun enableFdsanWarnIfFlagged() {
        val flag = File(filesDir, "fdsan_warn").exists()
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (flag || debuggable) {
            Log.w("LumineApp", "fdsan warn-always enabled (flag=$flag debuggable=$debuggable)")
            runCatching { Mobile.setFdsanWarnOnly(true) }
                .onFailure { Log.e("LumineApp", "setFdsanWarnOnly failed: ${it.message}") }
        }
    }

    private fun installCrashLogHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val dir = File(filesDir, "logs").apply { mkdirs() }
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val crashFile = File(dir, "crash_$stamp.txt")
                val recent = VpnRuntimeState.logSnapshot.value.entries.takeLast(150)
                val fdSnap = FdDiag.dump(filesDir, "java_crash", thread.name)
                crashFile.writeText(
                    buildString {
                        appendLine("Crash time: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                        appendLine("Thread: ${thread.name}")
                        appendLine("Phase: ${VpnRuntimeState.status.value.phase}")
                        appendLine("Active: ${VpnRuntimeState.isVpnActive.value}")
                        fdSnap?.let { appendLine("Fd snapshot: ${it.name}") }
                        appendLine()
                        appendLine("Recent log lines: ${recent.size}")
                        recent.forEach { appendLine(it.raw) }
                        appendLine()
                        appendLine("Stack trace:")
                        appendLine(Log.getStackTraceString(throwable))
                    }
                )
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

}
