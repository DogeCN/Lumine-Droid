package com.moi.lumine.repository

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.content.FileProvider
import com.moi.lumine.VpnStatus
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import com.squareup.moshi.JsonReader
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import okio.buffer
import okio.source
import com.moi.lumine.model.DnsConfig
import com.moi.lumine.model.DnsUpstream
import com.moi.lumine.chronologicalLogLines
import com.moi.lumine.mergeLogHistory

class ConfigRepository private constructor(private val context: Context) {

    private val moshi by lazy { Moshi.Builder().add(KotlinJsonAdapterFactory()).build() }

    // Until unknown fields can be preserved end-to-end, fail closed rather than
    // accepting a config that a later model serialization would silently erase.
    private val adapter by lazy { moshi.adapter(LumineConfig::class.java).failOnUnknown().indent("    ") }
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Latest successfully loaded or saved configuration, shared by every caller. */
    private val _savedConfigFlow = MutableStateFlow<ConfigSnapshot?>(null)
    val savedConfigFlow: StateFlow<ConfigSnapshot?> = _savedConfigFlow

    @Volatile private var liveConfigCache: LumineConfig? = null
    @Volatile private var liveConfigName: String? = null

    // Unified storage: a rule's enabled state rides on the rule
    // itself (Policy.enabled); the engine skips disabled rules at
    // load. Legacy disabled_rules / app-routing list shapes are
    // folded into the unified model on load and never written back.
    // SharedPreferences only keeps session state
    // (selected config, should-run, crash counters); pre-unification
    // prefs data (app lists, rule snapshots) is abandoned by design.

    /** One-time tops-ups for shipped policy marks the engine cannot
        learn (currently only the app-layer NAT64 refusal marks).
        Rules themselves are the shipped seed's responsibility: the
        full network-layer rule table (host pins, desync modes and
        their parameters) is restored in the seed, and runtime
        learning is only a fallback for unmatched traffic. */
    /** Fold the legacy per-package lists into the unified app_routing
        dict (warp wins over direct, mirroring the UI tri-state;
        manual entries survive at default routing) and clear the
        legacy fields so saves never write them back. Applied on
        both load and save; idempotent once normalized. */
    private fun unifyAppRouting(config: LumineConfig): LumineConfig {
        if (config.appRoutingPackages == null && config.warpRoutingPackages == null &&
            config.manualPackages == null
        ) {
            return config
        }
        val merged = LinkedHashMap<String, String>()
        merged.putAll(config.appRouting)
        config.appRoutingPackages?.forEach { pkg ->
            if (pkg.isNotBlank() && merged[pkg] != "warp") merged[pkg] = "direct"
        }
        config.warpRoutingPackages?.forEach { pkg ->
            if (pkg.isNotBlank()) merged[pkg] = "warp"
        }
        config.manualPackages?.forEach { pkg ->
            if (pkg.isNotBlank() && pkg !in merged) merged[pkg] = "manual"
        }
        return config.copy(
            appRouting = merged,
            appRoutingPackages = null,
            warpRoutingPackages = null,
            manualPackages = null
        )
    }

    /** Materialize legacy dns type/addr/resolvers into upstreams (when
        no structured nodes exist yet) and clear the legacy fields.
        Applied on both load and save; idempotent once normalized. */
    private fun unifyDnsFields(dns: DnsConfig): DnsConfig {
        val needsNodes = dns.upstreams.isNullOrEmpty() && !dns.addr.isNullOrBlank()
        val withNodes = if (needsNodes) {
            val legacyType = dns.type ?: "https"
            dns.copy(
                upstreams = listOf(DnsUpstream(legacyType, dns.addr!!)) +
                    (dns.resolvers ?: emptyList()).map { DnsUpstream(legacyType, it) }
            )
        } else {
            dns
        }
        return if (withNodes.type == null && withNodes.addr == null && withNodes.resolvers == null) {
            withNodes
        } else {
            withNodes.copy(type = null, addr = null, resolvers = null)
        }
    }

    /** Fold the legacy disabled_rules registry into the rule maps:
        each entry becomes its rule with enabled=false (type "i" goes
        to the IP table, otherwise the domain table), then the field
        is cleared. Existing map entries win, matching the old merge. */
    private fun unifyDisabled(config: LumineConfig): LumineConfig {
        val legacy = config.disabledRules
        if (legacy.isNullOrEmpty()) {
            return if (legacy == null) config else config.copy(disabledRules = null)
        }
        var domains = config.domainPolicies
        var ips = config.ipPolicies
        for ((key, entry) in legacy) {
            val policy = entry.policy.copy(enabled = false)
            if (entry.type == "i") {
                if (key !in ips) ips = ips + (key to policy)
            } else if (key !in domains) {
                domains = domains + (key to policy)
            }
        }
        return config.copy(domainPolicies = domains, ipPolicies = ips, disabledRules = null)
    }

    private fun normalizeLegacy(config: LumineConfig): LumineConfig =
        unifyDisabled(unifyAppRouting(config.copy(dns = unifyDnsFields(config.dns))))

    /** bootstrap_ip is removed: legacy values parse for tolerance but
        are stripped on save so files never carry them again. */
    private fun stripBootstrap(config: LumineConfig): LumineConfig {
        val nodes = config.dns.upstreams ?: return config
        if (nodes.all { it.bootstrapIp == null }) return config
        return config.copy(
            dns = config.dns.copy(upstreams = nodes.map { it.copy(bootstrapIp = null) })
        )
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
                    if (reader.nextName() == "dns") {
                        return@withContext dnsAdapter.fromJson(reader)?.let { unifyDnsFields(it) }
                    }
                    reader.skipValue()
                }
                reader.endObject()
                DnsConfig()
            }
        } catch (e: Exception) {
            null
        }
    }

    suspend fun loadConfig(name: String): LumineConfig? {
        val config = withContext(Dispatchers.IO) {
            synchronized(configLock) { readConfigLocked(name) }
        }
        if (config != null) publishConfig(name, config)
        return config
    }

    /** Synchronous config read for the VpnService start path. */
    fun loadConfigBlocking(name: String): LumineConfig? {
        val config = synchronized(configLock) { readConfigLocked(name) }
        if (config != null) publishConfig(name, config)
        return config
    }

    /** Synchronous snapshot for service start: warm cache when it
        matches [name], else a one-off blocking disk read. */
    fun liveConfigForStart(name: String): LumineConfig? {
        val cached = liveConfigCache
        if (cached != null && liveConfigName == name) return cached
        return loadConfigBlocking(name)
    }

    private fun publishConfig(name: String, config: LumineConfig) {
        liveConfigCache = config
        liveConfigName = name
        _savedConfigFlow.value = ConfigSnapshot(name, config)
    }

    private fun readConfigLocked(name: String): LumineConfig? {
        try {
            val file = File(context.filesDir, "$name.json")
            if (!file.exists() && !File(file.path + ".bak").exists()) {
                if (name == "config") {
                    val assetJson = try {
                        context.assets.open("config_default.json").bufferedReader().use { it.readText() }
                    } catch (_: Exception) {
                        null
                    }
                    val seeded = if (assetJson != null) {
                        adapter.fromJson(assetJson) ?: LumineConfig()
                    } else {
                        LumineConfig()
                    }
                    val config = normalizeLegacy(seeded)
                    saveConfigLocked("config", config)
                    return config.also { liveConfigCache = it; liveConfigName = name }
                }
                return null
            }
            val raw = AtomicFile(file).openRead().bufferedReader().use { it.readText() }
            val parsed = adapter.fromJson(raw) ?: return null
            return normalizeLegacy(parsed).also { liveConfigCache = it; liveConfigName = name }
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    suspend fun saveConfig(name: String, config: LumineConfig) = withContext(Dispatchers.IO) {
        val saved = synchronized(configLock) {
            val normalized = normalizeLegacy(stripBootstrap(config))
            saveConfigLocked(name, normalized)
            normalized
        }
        publishConfig(name, saved)
    }

    private fun saveConfigLocked(name: String, config: LumineConfig) {
        val file = File(context.filesDir, "$name.json")
        if (file.exists() || File(file.path + ".bak").exists()) {
            val existing = AtomicFile(file).openRead().bufferedReader().use { it.readText() }
            // Refuse to overwrite unrecognized or corrupt data, including files
            // changed outside this repository since the model was loaded.
            adapter.fromJson(existing) ?: throw java.io.IOException("原配置无法解析，已拒绝覆盖")
        }
        writeTextAtomic(file, adapter.toJson(config))
    }

    private fun writeTextAtomic(file: File, content: String) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(content.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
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

    fun recordCrashRestart(): Int {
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
        return next
    }

    fun resetCrashCounter() {
        prefs.edit().remove(KEY_CRASH_COUNTER).remove(KEY_CRASH_WINDOW_START).apply()
    }

    fun generateConfigName(displayName: String): String {
        val base = displayName
            .trim()
            .lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_')
            .ifBlank { "config" }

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

    /**
     * Writes the persisted diagnostic history once, in chronological order,
     * with a compact header. [extraSections] is reserved for live connection
     * audit data; the learned table is deliberately not serialized as JSON.
     */
    suspend fun exportLogs(
        logs: List<String>,
        status: VpnStatus,
        selectedConfigName: String,
        extraSections: List<Pair<String, String>> = emptyList()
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
            ?.sortedBy { logSequence(it.name) }
            .orEmpty()
        val diagnostics = logsDir.listFiles().orEmpty().filter { it.isFile }
        val diagnosticFiles = (
            diagnostics.filter { it.name.startsWith("crash_") }
                .sortedByDescending { it.lastModified() }
                .take(10) +
                diagnostics.filter { it.name.startsWith("fds_") }
                    .sortedByDescending { it.lastModified() }
                    .take(20) +
                diagnostics.filter { it.name == "process_starts.log" }
            ).distinctBy { it.absolutePath }
            .sortedBy { it.name }
        val inMemoryLines = logs.map { it.trimEnd() }.filter { it.isNotBlank() }
        val persistedLines = mutableListOf<String>()
        sessionLogFiles.forEach { logFile ->
            logFile.bufferedReader().useLines { lines ->
                lines.map { it.trimEnd() }.filter { it.isNotBlank() }.forEach { persistedLines.add(it) }
            }
        }

        // High-density export: one chronological body, preserving continuation
        // and stack-trace lines instead of turning each into a table row. Live
        // lines are merged with disk history so a just-written record is not
        // lost merely because the Go file handle has not flushed yet.
        val bodyLines = chronologicalLogLines(mergeLogHistory(persistedLines, inMemoryLines))
        file.bufferedWriter().use { writer ->
            writer.appendLine("Lumine Diagnostic Log Export")
            writer.appendLine("Exported-At: $exportedAt")
            writer.appendLine("Selected-Config: $selectedConfigName")
            writer.appendLine("VPN-Phase: ${status.phase}")
            writer.appendLine("VPN-Message: ${status.message}")
            writer.appendLine("Log-Files: ${sessionLogFiles.size}")
            writer.appendLine("Log-Lines: ${bodyLines.size.toLong()}")
            writer.appendLine("Diagnostic-Files: ${diagnosticFiles.size}")
            writer.appendLine("Order: oldest to newest")
            writer.appendLine()
            bodyLines.forEach { writer.appendLine(it) }
            diagnosticFiles.forEach { diagnosticFile ->
                writer.appendLine()
                writer.appendLine("===== ${diagnosticFile.name} =====")
                diagnosticFile.bufferedReader().useLines { lines ->
                    lines.forEach { writer.appendLine(it) }
                }
            }
            extraSections.forEach { (title, body) ->
                writer.appendLine()
                writer.appendLine("===== $title =====")
                writer.appendLine(body.trimEnd())
            }
        }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        ExportedLogFile(uri = uri, fileName = fileName)
    }

    /** Rotation counters are increasing; the unsuffixed current file is newest. */
    private fun logSequence(name: String): Int = when (name) {
        "lumine.log" -> Int.MAX_VALUE
        else -> name.removePrefix("lumine.").removeSuffix(".log").toIntOrNull() ?: 0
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
        val fileName = if (safeName == "config") "lumine-config-$stamp.json"
            else "lumine-config-$safeName-$stamp.json"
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
            mobile.Mobile.checkConfig(content)
        } catch (e: Throwable) {
            e.message
        }
        if (!engineCheck.isNullOrBlank()) {
            return@withContext ("引擎校验失败：$engineCheck" to null)
        }
        val configName = generateConfigName("import")
        try {
            saveConfig(configName, parsed)
            null to configName
        } catch (e: Exception) {
            "保存配置失败：${e.message ?: "未知错误"}" to null
        }
    }

    companion object {
        @Volatile
        private var instance: ConfigRepository? = null

        /** Process-wide repository. All UI, service, and background callers
            must use this accessor so they share both files and config flow. */
        @JvmStatic
        fun get(context: Context): ConfigRepository {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: ConfigRepository(context.applicationContext ?: context).also { instance = it }
            }
        }

        // Shared across repository instances in this process. This does not make
        // preferences and configuration files a single crash-safe transaction.
        private val configLock = Any()
        private const val PREFS_NAME = "lumine_prefs"
        private const val KEY_SELECTED_CONFIG = "selected_config_name"
        private const val KEY_VPN_SHOULD_RUN = "vpn_should_run"
        private const val KEY_LAST_RUNNING_CONFIG = "last_running_config_name"
        private const val KEY_CRASH_COUNTER = "crash_restart_counter"
        private const val KEY_CRASH_WINDOW_START = "crash_restart_window_start"
        private const val CRASH_WINDOW_MS = 60_000L
    }
}

data class ConfigSnapshot(
    val name: String,
    val config: LumineConfig
)

data class ExportedLogFile(
    val uri: Uri,
    val fileName: String
)

