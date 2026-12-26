package com.moi.lumine

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Immutable, process-wide authority for the externally observable VPN lifecycle. */
data class ConnectionState(
    val phase: String = "idle",
    val tunnelActive: Boolean = false,
    val coreRunning: Boolean = false,
    val activeConfig: String? = null,
    val lastError: String? = null,
    val revision: Long = 0L,
    val message: String = "点此启动服务"
)

object VpnController {
    private val commandExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lumine-vpn-commands").apply { isDaemon = true }
    }
    private val lock = Any()
    private val mutableState = MutableStateFlow(ConnectionState())
    val state: StateFlow<ConnectionState> = mutableState.asStateFlow()

    fun setPhase(phase: String, message: String) = update {
        it.copy(
            phase = phase,
            message = message,
            lastError = when (phase) {
                "error" -> message
                "idle", "running" -> null
                else -> it.lastError
            }
        )
    }

    fun setTunnelActive(active: Boolean) = update { it.copy(tunnelActive = active) }

    fun setCoreRunning(running: Boolean) = update { it.copy(coreRunning = running) }

    fun setActiveConfig(configName: String?) = update { it.copy(activeConfig = configName) }

    fun requestStart(context: Context, configName: String) {
        commandExecutor.execute {
            setActiveConfig(configName)
            setPhase("starting", "正在启动 VPN")
            val intent = Intent(context.applicationContext, LumineVpnService::class.java).apply {
                putExtra(LumineVpnService.EXTRA_CONFIG_NAME, configName)
            }
            runCatching { ContextCompat.startForegroundService(context.applicationContext, intent) }
                .onFailure { setPhase("error", "启动服务失败：${it.message ?: "未知错误"}") }
        }
    }

    fun requestSetActiveConfig(context: Context, configName: String) {
        commandExecutor.execute {
            val intent = Intent(context.applicationContext, LumineVpnService::class.java).apply {
                action = LumineVpnService.ACTION_SET_ACTIVE_CONFIG
                putExtra(LumineVpnService.EXTRA_CONFIG_NAME, configName)
            }
            runCatching { context.applicationContext.startService(intent) }
                .onSuccess { setActiveConfig(configName) }
                .onFailure { setPhase("error", "切换配置失败：${it.message ?: "未知错误"}") }
        }
    }

    fun requestTunnelRebuild(context: Context, configName: String) {
        commandExecutor.execute {
            setActiveConfig(configName)
            setPhase("starting", "正在重建 VPN 路由")
            val intent = Intent(context.applicationContext, LumineVpnService::class.java).apply {
                action = LumineVpnService.ACTION_RELOAD
                putExtra(LumineVpnService.EXTRA_CONFIG_NAME, configName)
            }
            runCatching { ContextCompat.startForegroundService(context.applicationContext, intent) }
                .onFailure { setPhase("error", "重建 VPN 失败：${it.message ?: "未知错误"}") }
        }
    }

    fun requestCoreRestart(context: Context, configName: String) {
        commandExecutor.execute {
            setActiveConfig(configName)
            setPhase("starting", "正在重启核心（保留 VPN 路由）")
            val intent = Intent(context.applicationContext, LumineVpnService::class.java).apply {
                action = LumineVpnService.ACTION_RESTART_CORE
                putExtra(LumineVpnService.EXTRA_CONFIG_NAME, configName)
            }
            runCatching { ContextCompat.startForegroundService(context.applicationContext, intent) }
                .onFailure { setPhase("error", "重启核心失败：${it.message ?: "未知错误"}") }
        }
    }

    fun requestStop(context: Context) {
        commandExecutor.execute {
            setPhase("stopping", "正在停止代理")
            val intent = Intent(context.applicationContext, LumineVpnService::class.java).apply {
                action = LumineVpnService.ACTION_STOP
            }
            runCatching { context.applicationContext.startService(intent) }
                .onFailure { setPhase("error", "停止服务失败：${it.message ?: "未知错误"}") }
        }
    }

    private inline fun update(transform: (ConnectionState) -> ConnectionState) {
        synchronized(lock) {
            val current = mutableState.value
            mutableState.value = transform(current).copy(revision = current.revision + 1)
        }
    }
}
