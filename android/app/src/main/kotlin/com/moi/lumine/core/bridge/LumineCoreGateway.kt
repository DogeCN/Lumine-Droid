package com.moi.lumine.core.bridge

import android.content.Context
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import mobile.AppRouteResolver
import mobile.Mobile

/** The only Android boundary allowed to invoke gomobile/JNI methods. */
class LumineCoreGateway(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lumine-core-bridge").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    suspend fun setWorkingDirectory(path: String) = withContext(dispatcher) {
        Mobile.setWorkingDir(path)
    }

    suspend fun setFdsanWarnOnly(enabled: Boolean) = withContext(dispatcher) {
        Mobile.setFdsanWarnOnly(enabled)
    }

    suspend fun start(tunFd: Int, configName: String): String = withContext(dispatcher) {
        Mobile.startLumine(tunFd.toLong(), configName)
    }

    suspend fun stop() = withContext(dispatcher) { Mobile.stopLumine() }

    fun stopBlocking() {
        executor.submit { Mobile.stopLumine() }.get(30, TimeUnit.SECONDS)
    }

    suspend fun isRunning(): Boolean = withContext(dispatcher) { Mobile.isRunning() }

    fun isRunningBlocking(): Boolean = executor.submit<Boolean> { Mobile.isRunning() }.get(10, TimeUnit.SECONDS)

    suspend fun applyConfig(json: String): String = withContext(dispatcher) {
        Mobile.applyConfig(json)
    }

    suspend fun checkConfig(json: String): String = withContext(dispatcher) {
        Mobile.checkConfig(json)
    }

    suspend fun logsSince(cursor: Long): String = withContext(dispatcher) {
        Mobile.getLogsSince(cursor)
    }

    fun logsSinceBlocking(cursor: Long): String =
        executor.submit<String> { Mobile.getLogsSince(cursor) }.get(10, TimeUnit.SECONDS)

    suspend fun stats(): String = withContext(dispatcher) { Mobile.getStats() }

    suspend fun telemetry(): String = withContext(dispatcher) { Mobile.getTelemetry() }

    suspend fun version(): String = withContext(dispatcher) { Mobile.getVersion() }

    suspend fun helloSplice(): String = withContext(dispatcher) { Mobile.helloSplice() }

    suspend fun setWarpRoutingEnabled(enabled: Boolean) = withContext(dispatcher) {
        Mobile.setWarpRoutingEnabled(enabled)
    }

    suspend fun setAppRouteResolver(resolver: AppRouteResolver?) = withContext(dispatcher) {
        Mobile.setAppRouteResolver(resolver)
    }

    suspend fun onNetworkChanged(): String = withContext(dispatcher) {
        Mobile.onNetworkChanged()
    }

    suspend fun testDns(upstreamType: String, address: String): String = withContext(dispatcher) {
        Mobile.testDNSUpstream(upstreamType, address)
    }

    suspend fun testDnsWithBootstrap(
        upstreamType: String,
        address: String,
        bootstrapIp: String
    ): String = withContext(dispatcher) {
        Mobile.testDNSUpstreamWithBootstrap(upstreamType, address, bootstrapIp)
    }

    override fun close() {
        dispatcher.close()
    }

    companion object {
        @Volatile
        private var instance: LumineCoreGateway? = null

        fun get(context: Context): LumineCoreGateway =
            instance ?: synchronized(this) {
                instance ?: LumineCoreGateway(context).also { instance = it }
            }
    }
}
