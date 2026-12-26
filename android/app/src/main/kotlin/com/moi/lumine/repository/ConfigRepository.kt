package com.moi.lumine.repository

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.moi.lumine.data.config.ApplyMode
import com.moi.lumine.core.bridge.LumineCoreGateway
import com.moi.lumine.data.config.ConfigStore
import androidx.core.content.FileProvider
import com.moi.lumine.ConnectionState
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.SubscriptionProfile
import com.squareup.moshi.JsonReader
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject
import okio.buffer
import okio.source
import com.moi.lumine.model.DnsConfig

class ConfigRepository(private val context: Context) {

    private val moshi by lazy { Moshi.Builder().add(KotlinJsonAdapterFactory()).build() }

    private val adapter by lazy { moshi.adapter(LumineConfig::class.java).indent("    ") }
    private val subscriptionListAdapter by lazy {
        moshi.adapter<List<SubscriptionProfile>>(
            Types.newParameterizedType(List::class.java, SubscriptionProfile::class.java)
        ).indent("    ")
    }
    private val policyAdapter by lazy { moshi.adapter(com.moi.lumine.model.Policy::class.java) }
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val configStore = ConfigStore(context)
    private val core = LumineCoreGateway.get(context)

    private fun disabledPrefKey(name: String) = "disabled_rules_$name"

    private fun loadDisabledSnapshots(name: String): JSONObject {
        return try {
            JSONObject(prefs.getString(disabledPrefKey(name), "{}") ?: "{}")
        } catch (e: Exception) {
            throw java.io.IOException("禁用规则数据损坏，已停止配置操作", e)
        }
    }

    suspend fun disabledRuleKeys(name: String): Set<String> = withContext(Dispatchers.IO) {
        val snap = loadDisabledSnapshots(name)
        val out = mutableSetOf<String>()
        val it = snap.keys()
        while (it.hasNext()) out.add(it.next())
        out
    }

    suspend fun setRuleEnabled(name: String, config: LumineConfig, key: String, enabled: Boolean) =
        withContext(Dispatchers.IO) {
          synchronized(configLock) {
            val previous = prefs.getString(disabledPrefKey(name), null)
            val snap = loadDisabledSnapshots(name)
            val inDomain = config.domainPolicies.containsKey(key)
            val inIp = config.ipPolicies.containsKey(key)
            if (!inDomain && !inIp) return@synchronized
            if (enabled) {
                snap.remove(key)
            } else {
                val policy = when {
                    inDomain -> config.domainPolicies[key]
                    else -> config.ipPolicies[key]
                } ?: return@synchronized
                val entry = JSONObject()
                entry.put("t", if (inDomain) "d" else "i")
                entry.put("p", policyAdapter.toJson(policy))
                snap.put(key, entry)
            }
            updateDisabledAndSave(name, previous, snap, config)
          }
        }

    suspend fun deleteRule(name: String, config: LumineConfig, key: String): LumineConfig =
        withContext(Dispatchers.IO) {
          synchronized(configLock) {
            val previous = prefs.getString(disabledPrefKey(name), null)
            val snap = loadDisabledSnapshots(name)
            snap.remove(key)
            val updated = config.copy(
                domainPolicies = config.domainPolicies - key,
                ipPolicies = config.ipPolicies - key
            )
            updateDisabledAndSave(name, previous, snap, updated)
            updated
          }
        }

    private fun updateDisabledAndSave(name: String, previous: String?, snapshot: JSONObject, config: LumineConfig) {
        val key = disabledPrefKey(name)
        try {
            if (!prefs.edit().putString(key, snapshot.toString()).commit()) {
                throw java.io.IOException("无法保存禁用规则")
            }
            saveConfigLocked(name, config)
        } catch (e: Exception) {
            val edit = prefs.edit()
            if (previous == null) edit.remove(key) else edit.putString(key, previous)
            if (!edit.commit()) android.util.Log.e("ConfigRepository", "Failed to restore disabled rules after save error")
            throw e
        }
    }

    private fun stripDisabled(config: LumineConfig, name: String): LumineConfig {
        val snap = loadDisabledSnapshots(name)
        val dp = config.domainPolicies.toMutableMap()
        val ip = config.ipPolicies.toMutableMap()
        val keys = snap.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = snap.optJSONObject(key) ?: continue
            if (entry.optString("t") == "i") ip.remove(key) else dp.remove(key)
        }
        return config.copy(domainPolicies = dp, ipPolicies = ip)
    }

    private fun mergeDisabledSnapshots(config: LumineConfig, name: String): LumineConfig {
        val snap = loadDisabledSnapshots(name)
        if (snap.length() == 0) return config
        val dp = config.domainPolicies.toMutableMap()
        val ip = config.ipPolicies.toMutableMap()
        val keys = snap.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = snap.optJSONObject(key) ?: continue
            // Do not silently discard snapshots the current schema cannot read.
            val policy = policyAdapter.fromJson(entry.getString("p"))
                ?: throw java.io.IOException("无法读取禁用规则 $key")
            if (entry.optString("t") == "i") ip[key] = policy else dp[key] = policy
        }
        return config.copy(domainPolicies = dp, ipPolicies = ip)
    }

    /** Read only DNS for network detection; do not deserialize thousands of policies. */
    suspend fun loadDnsConfig(name: String): DnsConfig? = withContext(Dispatchers.IO) {
        try {
            val file = File(context.filesDir, "$name.json")
            val source = if (file.exists()) file.source().buffer()
                else if (name == "config") context.assets.open("config_default.json").source().buffer()
                else return@withContext null
            source.use {
                val reader = JsonReader.of(it)
                val dnsAdapter = moshi.adapter(DnsConfig::class.java)
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "dns") return@withContext dnsAdapter.fromJson(reader)
                    reader.skipValue()
                }
                reader.endObject()
                DnsConfig()
            }
        } catch (e: Exception) {
            null
        }
    }

    suspend fun loadConfig(name: String): LumineConfig? = withContext(Dispatchers.IO) {
      synchronized(configLock) {
        try {
            val file = File(context.filesDir, "$name.json")
            if (!file.exists() && !File(file.path + ".bak").exists()) {
                if (name == "config") {
                    val assetJson = try {
                        context.assets.open("config_default.json").bufferedReader().use { it.readText() }
                    } catch (_: Exception) {
                        null
                    }

                    val config = if (assetJson != null) adapter.fromJson(assetJson) ?: LumineConfig() else LumineConfig()
                    if (assetJson != null) configStore.writeRaw("config", assetJson)
                    else configStore.write("config", adapter.toJson(config))
                    return@synchronized mergeDisabledSnapshots(config, "config")
                }
                return@synchronized null
            }
            val raw = configStore.read(name) ?: return@synchronized null
            val parsed = adapter.fromJson(raw) ?: return@synchronized null
            mergeDisabledSnapshots(parsed, name)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
      }
    }

    suspend fun readRawConfig(name: String): String? = withContext(Dispatchers.IO) {
        synchronized(configLock) { configStore.read(name) }
    }

    suspend fun restoreRawConfig(name: String, rawJson: String) = withContext(Dispatchers.IO) {
        synchronized(configLock) { configStore.writeRaw(name, rawJson) }
    }

    suspend fun saveConfig(name: String, config: LumineConfig): ApplyMode = withContext(Dispatchers.IO) {
        val serialized = adapter.toJson(stripDisabled(config, name))
        val validationError = core.checkConfig(serialized)
        if (validationError.isNotBlank()) throw IOException("核心配置校验失败：$validationError")
        synchronized(configLock) {
            val mode = configStore.classifyApplyMode(name, serialized)
            configStore.write(name, serialized)
            mode
        }
    }

    suspend fun saveRawConfig(name: String, rawJson: String): ApplyMode = withContext(Dispatchers.IO) {
        val validationError = core.checkConfig(rawJson)
        if (validationError.isNotBlank()) throw IOException("核心配置校验失败：$validationError")
        synchronized(configLock) {
            val mode = configStore.classifyApplyMode(name, rawJson)
            configStore.writeRaw(name, rawJson)
            mode
        }
    }

    private fun saveConfigLocked(name: String, config: LumineConfig) {
        configStore.write(name, adapter.toJson(stripDisabled(config, name)))
    }

    fun listConfigs(): List<String> {
        val files = context.filesDir.listFiles { _, name -> name.endsWith(".json") }
        return files?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()
    }

    fun deleteConfig(name: String) {
        val file = File(context.filesDir, "$name.json")
        if (file.exists()) {
            file.delete()
        }
    }

    fun getSelectedConfigName(): String {
        return prefs.getString(KEY_SELECTED_CONFIG, "config") ?: "config"
    }

    fun setSelectedConfigName(name: String) {
        prefs.edit().putString(KEY_SELECTED_CONFIG, name).apply()
    }

    fun shouldVpnBeRunning(): Boolean {
        return prefs.getBoolean(KEY_VPN_SHOULD_RUN, false)
    }

    fun setVpnShouldRun(shouldRun: Boolean, configName: String? = null) {
        prefs.edit().apply {
            putBoolean(KEY_VPN_SHOULD_RUN, shouldRun)
            if (!configName.isNullOrBlank()) {
                putString(KEY_LAST_RUNNING_CONFIG, configName)
            }
        }.apply()
    }

    fun getLastRunningConfigName(): String {
        return prefs.getString(KEY_LAST_RUNNING_CONFIG, getSelectedConfigName())
            ?: getSelectedConfigName()
    }

    fun getAppRoutingMode(): AppRoutingMode {
        val raw = prefs.getString(KEY_APP_ROUTING_MODE, AppRoutingMode.ALL.value) ?: AppRoutingMode.ALL.value
        return AppRoutingMode.entries.firstOrNull { it.value == raw } ?: AppRoutingMode.ALL
    }

    fun setAppRoutingMode(mode: AppRoutingMode) {
        prefs.edit().putString(KEY_APP_ROUTING_MODE, mode.value).apply()
    }

    fun getAppRoutingPackages(): Set<String> {
        return prefs.getStringSet(KEY_APP_ROUTING_PACKAGES, emptySet()) ?: emptySet()
    }

    fun setAppRoutingPackages(packages: Set<String>) {
        prefs.edit().putStringSet(KEY_APP_ROUTING_PACKAGES, packages).apply()
    }

    fun getWarpRoutingPackages(): Set<String> {
        return prefs.getStringSet(KEY_WARP_ROUTING_PACKAGES, emptySet()) ?: emptySet()
    }

    fun setWarpRoutingPackages(packages: Set<String>) {
        prefs.edit().putStringSet(KEY_WARP_ROUTING_PACKAGES, packages).apply()
    }

    /** Persist all Android VPN route selectors in one preference transaction. */
    fun updateAppRouting(mode: AppRoutingMode, packages: Set<String>, warpPackages: Set<String>): Boolean {
        val normalizedPackages = packages.toSet()
        val normalizedWarpPackages = warpPackages.toSet()
        if (getAppRoutingMode() == mode &&
            getAppRoutingPackages() == normalizedPackages &&
            getWarpRoutingPackages() == normalizedWarpPackages
        ) return false

        prefs.edit()
            .putString(KEY_APP_ROUTING_MODE, mode.value)
            .putStringSet(KEY_APP_ROUTING_PACKAGES, normalizedPackages)
            .putStringSet(KEY_WARP_ROUTING_PACKAGES, normalizedWarpPackages)
            .apply()
        return true
    }

    fun recordCrashRestart(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val windowStart = prefs.getLong(KEY_CRASH_WINDOW_START, 0L)
        val counter = if (windowStart > 0L && now - windowStart <= CRASH_WINDOW_MS) {
            prefs.getInt(KEY_CRASH_COUNTER, 0)
        } else {
            0
        }
        val next = counter + 1
        prefs.edit()
            .putLong(KEY_CRASH_WINDOW_START, now)
            .putInt(KEY_CRASH_COUNTER, next)
            .apply()
        return next >= MAX_CRASH_RESTARTS
    }

    fun resetCrashCounter() {
        prefs.edit().remove(KEY_CRASH_COUNTER).remove(KEY_CRASH_WINDOW_START).apply()
    }

    suspend fun loadSubscriptions(): List<SubscriptionProfile> = withContext(Dispatchers.IO) {
        try {
            val raw = prefs.getString(KEY_SUBSCRIPTIONS, "[]") ?: "[]"
            subscriptionListAdapter.fromJson(raw).orEmpty()
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    suspend fun saveSubscriptions(subscriptions: List<SubscriptionProfile>) = withContext(Dispatchers.IO) {
        try {
            prefs.edit().putString(KEY_SUBSCRIPTIONS, subscriptionListAdapter.toJson(subscriptions)).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    suspend fun downloadConfigDocument(
        url: String,
        onStatus: (DownloadStatus) -> Unit = {}
    ): DownloadedConfig = withContext(Dispatchers.IO) {
        onStatus(DownloadStatus(DownloadPhase.Connecting))
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("User-Agent", "LumineAndroid/1.0")
        }

        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            if (code !in 200..299) {
                val body = stream?.bufferedReader().use { it?.readText().orEmpty() }
                throw IllegalStateException("订阅请求失败: HTTP $code ${body.take(160)}".trim())
            }

            val totalBytes = connection.contentLengthLong.takeIf { it > 0L }
            val output = ByteArrayOutputStream()
            stream?.use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var downloadedBytes = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) {
                        break
                    }
                    output.write(buffer, 0, count)
                    downloadedBytes += count
                    onStatus(
                        DownloadStatus(
                            phase = DownloadPhase.Downloading,
                            downloadedBytes = downloadedBytes,
                            totalBytes = totalBytes
                        )
                    )
                }
            }

            onStatus(
                DownloadStatus(
                    phase = DownloadPhase.Parsing,
                    downloadedBytes = output.size().toLong(),
                    totalBytes = totalBytes
                )
            )
            val body = output.toString(Charsets.UTF_8.name())
            val parsed = adapter.fromJson(body)
                ?: throw IllegalArgumentException("订阅内容不是有效的 Lumine 配置 JSON")
            DownloadedConfig(parsed, body)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun downloadConfig(
        url: String,
        onStatus: (DownloadStatus) -> Unit = {}
    ): LumineConfig = downloadConfigDocument(url, onStatus).config

    fun generateConfigName(displayName: String): String {
        val base = displayName
            .trim()
            .lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_')
            .ifBlank { "subscription" }

        val existing = listConfigs().toSet()
        if (base !in existing) {
            return base
        }

        var index = 2
        while (true) {
            val candidate = "${base}_$index"
            if (candidate !in existing) {
                return candidate
            }
            index++
        }
    }

    suspend fun exportLogs(
        logs: List<String>,
        status: ConnectionState,
        selectedConfigName: String
    ): ExportedLogFile = withContext(Dispatchers.IO) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        exportDir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(9)
            ?.forEach { it.delete() }

        val now = Date()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(now)
        val exportedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
        val fileName = "lumine-log-$stamp.txt"
        val file = File(exportDir, fileName)
        val logsDir = File(context.filesDir, "logs")
        val sessionLogFiles = logsDir.listFiles()
            ?.filter { it.isFile && it.name.matches(Regex("lumine(?:\\.\\d+)?\\.log")) }
            ?.sortedByDescending { it.name.removePrefix("lumine.").removeSuffix(".log").toIntOrNull() ?: 0 }
            .orEmpty()
        val diagnostics = logsDir.listFiles().orEmpty().filter { it.isFile }
        val diagnosticFiles = (
            diagnostics.filter { it.name.startsWith("crash_") }
                .sortedByDescending { it.lastModified() }
                .take(10) +
                diagnostics.filter { it.name.startsWith("fds_") }
                    .sortedByDescending { it.lastModified() }
                    .take(20)
            ).distinctBy { it.absolutePath }
            .sortedBy { it.name }
        val persistedLineCount = sessionLogFiles.sumOf { logFile ->
            logFile.useLines { lines -> lines.count().toLong() }
        }
        val linesToExport = if (sessionLogFiles.isEmpty()) logs.size.toLong() else persistedLineCount

        file.bufferedWriter().use { writer ->
            writer.appendLine("Lumine Diagnostic Log Export")
            writer.appendLine("Exported-At: $exportedAt")
            writer.appendLine("Selected-Config: $selectedConfigName")
            writer.appendLine("VPN-Phase: ${status.phase}")
            writer.appendLine("VPN-Message: ${status.message}")
            writer.appendLine("Log-Files: ${sessionLogFiles.size}")
            writer.appendLine("Log-Lines: $linesToExport")
            writer.appendLine("Diagnostic-Files: ${diagnosticFiles.size}")
            writer.appendLine("Persistence: append-only since this app installation; retained across app/VPN restarts")
            writer.appendLine()
            if (sessionLogFiles.isEmpty()) {
                if (logs.isEmpty()) {
                    writer.appendLine("[no logs captured]")
                } else {
                    logs.forEach { writer.appendLine(it) }
                }
            } else {
                sessionLogFiles.forEach { logFile ->
                    writer.appendLine("===== ${logFile.name} =====")
                    logFile.bufferedReader().useLines { lines ->
                        lines.forEach { writer.appendLine(it) }
                    }
                }
            }
            diagnosticFiles.forEach { diagnosticFile ->
                writer.appendLine()
                writer.appendLine("===== ${diagnosticFile.name} =====")
                diagnosticFile.bufferedReader().useLines { lines ->
                    lines.forEach { writer.appendLine(it) }
                }
            }
        }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        ExportedLogFile(uri = uri, fileName = fileName)
    }

    suspend fun exportConfigJson(name: String, config: LumineConfig): ExportedLogFile = withContext(Dispatchers.IO) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        exportDir.listFiles()
            ?.filter { it.name.startsWith("lumine-config-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(9)
            ?.forEach { it.delete() }

        val now = Date()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
        val safeName = name.replace(Regex("[^A-Za-z0-9_-]+"), "_")
        val fileName = "lumine-config-$safeName-$stamp.json"
        val file = File(exportDir, fileName)
        file.writeText(adapter.toJson(config))

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        ExportedLogFile(uri = uri, fileName = fileName)
    }

    suspend fun importConfigFromUri(uri: Uri): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val content = try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        } catch (e: Exception) {
            null
        }
        if (content.isNullOrBlank()) {
            return@withContext ("配置文件为空或不可读" to null)
        }
        val parsed = try {
            adapter.fromJson(content)
        } catch (e: Exception) {
            null
        }
        if (parsed == null) {
            return@withContext ("配置 JSON 无效或包含当前版本不支持的字段，未导入" to null)
        }
        val engineCheck = try {
            core.checkConfig(content)
        } catch (e: Throwable) {
            e.message
        }
        if (!engineCheck.isNullOrBlank()) {
            return@withContext ("引擎校验失败：$engineCheck" to null)
        }
        val configName = generateConfigName("import")
        try {
            configStore.writeRaw(configName, content)
            null to configName
        } catch (e: Exception) {
            "保存配置失败：${e.message ?: "未知错误"}" to null
        }
    }

    companion object {
        // Shared across repository instances in this process. This does not make
        // preferences and configuration files a single crash-safe transaction.
        private val configLock = Any()
        private const val PREFS_NAME = "lumine_prefs"
        private const val KEY_SELECTED_CONFIG = "selected_config_name"
        private const val KEY_SUBSCRIPTIONS = "subscriptions_json"
        private const val KEY_VPN_SHOULD_RUN = "vpn_should_run"
        private const val KEY_LAST_RUNNING_CONFIG = "last_running_config_name"
        private const val KEY_APP_ROUTING_MODE = "app_routing_mode"
        private const val KEY_APP_ROUTING_PACKAGES = "app_routing_packages"
        private const val KEY_WARP_ROUTING_PACKAGES = "warp_routing_packages"
        private const val KEY_CRASH_COUNTER = "crash_restart_counter"
        private const val KEY_CRASH_WINDOW_START = "crash_restart_window_start"
        private const val CRASH_WINDOW_MS = 60_000L
        private const val MAX_CRASH_RESTARTS = 3
    }
}

enum class AppRoutingMode(val value: String) {
    ALL("all"),
    WHITELIST("whitelist"),
    BYPASS("bypass")
}

data class ExportedLogFile(
    val uri: Uri,
    val fileName: String
)

data class DownloadedConfig(
    val config: LumineConfig,
    val rawJson: String
)

data class DownloadStatus(
    val phase: DownloadPhase,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null
)

enum class DownloadPhase {
    Connecting,
    Downloading,
    Parsing
}
