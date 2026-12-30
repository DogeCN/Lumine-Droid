package com.moi.lumine.repository

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.content.FileProvider
import com.moi.lumine.VpnStatus
import com.moi.lumine.model.DisabledRule
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import com.squareup.moshi.JsonReader
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import okio.buffer
import okio.source
import com.moi.lumine.model.DnsConfig
import com.moi.lumine.model.DnsUpstream

class ConfigRepository(private val context: Context) {

    private val moshi by lazy { Moshi.Builder().add(KotlinJsonAdapterFactory()).build() }

    // Until unknown fields can be preserved end-to-end, fail closed rather than
    // accepting a config that a later model serialization would silently erase.
    private val adapter by lazy { moshi.adapter(LumineConfig::class.java).failOnUnknown().indent("    ") }
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Every successful save, for live consumers (VpnService WARP routing). */
    val savedConfigFlow = MutableSharedFlow<LumineConfig>(extraBufferCapacity = 1)

    @Volatile private var liveConfigCache: LumineConfig? = null
    @Volatile private var liveConfigName: String? = null

    // Unified storage: disabled rules and per-app routing lists are
    // fields of LumineConfig inside each named config file. The
    // engine never sees disabled rules: saveConfigLocked strips
    // them into the disabled_rules field, loadConfig merges them
    // back for editing. SharedPreferences only keeps session state
    // (selected config, should-run, crash counters); pre-unification
    // prefs data (app lists, rule snapshots) is abandoned by design.

    /** One-time app-layer rebuild: network-layer fields (host/map_to
        pins, desync modes and their parameters) are stripped from every
        stored rule; only semantic marks survive — block, direct, warp,
        and NAT64-on (the app-layer refusal mark). Exit/mode selection
        below the rules is learned at runtime now. */
    private fun migrateIfNeeded(name: String, parsed: LumineConfig): LumineConfig {
        var result = parsed
        if (!prefs.getBoolean(KEY_LEARN_REBUILD, false)) {
            result = rebuildAppLayerRules(result)
            prefs.edit().putBoolean(KEY_LEARN_REBUILD, true).apply()
        }
        if (!prefs.getBoolean(KEY_NAT64_RESTORE, false)) {
            result = restoreAppLayerNat64(result)
            prefs.edit().putBoolean(KEY_NAT64_RESTORE, true).apply()
        }
        if (result != parsed) saveConfigLocked(name, result)
        return result
    }

    private fun appLayerPolicy(p: Policy): Policy? = when {
        p.mode == "block" -> Policy(mode = "block")
        p.mode == "warp" -> Policy(mode = "warp")
        p.mode == "direct" || p.mode == "transparent" ->
            if (p.nat64 == true) Policy(mode = "direct", nat64 = true) else Policy(mode = "direct")
        p.nat64 == true -> Policy(nat64 = true)
        else -> null
    }

    private fun rebuildAppLayerRules(config: LumineConfig): LumineConfig {
        fun remap(map: Map<String, Policy>): Map<String, Policy> {
            val out = LinkedHashMap<String, Policy>()
            for ((k, pol) in map) {
                if (k == GATEWAY_BOOTSTRAP_DOMAIN) {
                    out[k] = Policy(host = "cdn.rpnet.cc")
                    continue
                }
                val np = appLayerPolicy(pol)
                if (np != null) out[k] = np
            }
            return out
        }
        val disabled = LinkedHashMap<String, DisabledRule>()
        for ((k, r) in config.disabledRules) {
            if (k == GATEWAY_BOOTSTRAP_DOMAIN) {
                disabled[k] = r.copy(policy = Policy(host = "cdn.rpnet.cc"))
                continue
            }
            val np = appLayerPolicy(r.policy)
            if (np != null) disabled[k] = r.copy(policy = np)
        }
        return config.copy(
            domainPolicies = remap(config.domainPolicies),
            ipPolicies = remap(config.ipPolicies),
            disabledRules = disabled
        )
    }

    /** App-layer refusal marks: targets that reject mainland IPs over
        HTTP (AI services, Meta, Microsoft login, Pixiv) — the TCP connection
        succeeds and the refusal is an HTTP 403, so L4 learning can
        never observe it. These nat64 marks are shipped policy; this
        one-time top-up restores them for installs whose first rebuild
        dropped the mark (direct-branch precedence) or started from
        the emptied seed. User-disabled groups are left alone. */
    private fun restoreAppLayerNat64(config: LumineConfig): LumineConfig {
        var domains = config.domainPolicies
        for ((key, mark) in NAT64_REFUSAL_GROUPS) {
            if (key in config.disabledRules) continue
            val cur = domains[key]
            domains = when {
                cur == null -> domains + (key to mark)
                cur.nat64 == true -> domains
                else -> domains + (key to cur.copy(nat64 = true))
            }
        }
        return if (domains == config.domainPolicies) config
            else config.copy(domainPolicies = domains)
    }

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

    private fun normalizeLegacy(config: LumineConfig): LumineConfig =
        unifyAppRouting(config.copy(dns = unifyDnsFields(config.dns)))

    /** bootstrap_ip is removed: legacy values parse for tolerance but
        are stripped on save so files never carry them again. */
    private fun stripBootstrap(config: LumineConfig): LumineConfig {
        val nodes = config.dns.upstreams ?: return config
        if (nodes.all { it.bootstrapIp == null }) return config
        return config.copy(
            dns = config.dns.copy(upstreams = nodes.map { it.copy(bootstrapIp = null) })
        )
    }

    private fun splitDisabled(config: LumineConfig): LumineConfig {
        if (config.disabledRules.isEmpty()) return config
        val rebuilt = LinkedHashMap<String, DisabledRule>()
        for (key in config.disabledRules.keys) {
            when {
                key in config.domainPolicies -> rebuilt[key] = DisabledRule("d", config.domainPolicies.getValue(key))
                key in config.ipPolicies -> rebuilt[key] = DisabledRule("i", config.ipPolicies.getValue(key))
            }
        }
        val disabledKeys = rebuilt.keys
        return config.copy(
            domainPolicies = config.domainPolicies.filterKeys { it !in disabledKeys },
            ipPolicies = config.ipPolicies.filterKeys { it !in disabledKeys },
            disabledRules = rebuilt
        )
    }

    private fun withDisabledMerged(config: LumineConfig): LumineConfig {
        if (config.disabledRules.isEmpty()) return config
        val dp = config.domainPolicies.toMutableMap()
        val ip = config.ipPolicies.toMutableMap()
        for ((key, entry) in config.disabledRules) {
            if (entry.type == "i") {
                if (key !in ip) ip[key] = entry.policy
            } else if (key !in dp) {
                dp[key] = entry.policy
            }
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

    suspend fun loadConfig(name: String): LumineConfig? = withContext(Dispatchers.IO) {
        synchronized(configLock) { readConfigLocked(name) }
    }

    /** Synchronous config read for the VpnService start path. */
    fun loadConfigBlocking(name: String): LumineConfig? = synchronized(configLock) { readConfigLocked(name) }

    /** Synchronous snapshot for service start: warm cache when it
        matches [name], else a one-off blocking disk read. */
    fun liveConfigForStart(name: String): LumineConfig? {
        val cached = liveConfigCache
        if (cached != null && liveConfigName == name) return cached
        return loadConfigBlocking(name)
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
                    val config = migrateIfNeeded("config", seeded)
                    saveConfigLocked("config", config)
                    return withDisabledMerged(normalizeLegacy(config)).also { liveConfigCache = it; liveConfigName = name }
                }
                return null
            }
            val raw = AtomicFile(file).openRead().bufferedReader().use { it.readText() }
            val parsed = adapter.fromJson(raw) ?: return null
            val migrated = migrateIfNeeded(name, parsed)
            return withDisabledMerged(normalizeLegacy(migrated)).also { liveConfigCache = it; liveConfigName = name }
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    suspend fun saveConfig(name: String, config: LumineConfig) = withContext(Dispatchers.IO) {
        synchronized(configLock) {
            saveConfigLocked(name, config)
            liveConfigCache = config
            liveConfigName = name
        }
        savedConfigFlow.tryEmit(config)
    }

    private fun saveConfigLocked(name: String, config: LumineConfig) {
        val file = File(context.filesDir, "$name.json")
        if (file.exists() || File(file.path + ".bak").exists()) {
            val existing = AtomicFile(file).openRead().bufferedReader().use { it.readText() }
            // Refuse to overwrite unrecognized or corrupt data, including files
            // changed outside this repository since the model was loaded.
            adapter.fromJson(existing) ?: throw java.io.IOException("原配置无法解析，已拒绝覆盖")
        }
        writeTextAtomic(file, adapter.toJson(normalizeLegacy(stripBootstrap(splitDisabled(config)))))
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

    suspend fun exportLogs(
        logs: List<String>,
        status: VpnStatus,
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
                    .take(20) +
                diagnostics.filter { it.name == "process_starts.log" }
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
        // The Cloudflare Gateway bootstrap pin is DNS infrastructure, not a
        // traffic rule: resolving the DoH endpoint itself depends on it.
        private const val GATEWAY_BOOTSTRAP_DOMAIN = "xwfpeb16ii.cloudflare-gateway.com"

        // Shared across repository instances in this process. This does not make
        // preferences and configuration files a single crash-safe transaction.
        private val configLock = Any()
        private const val PREFS_NAME = "lumine_prefs"
        private const val KEY_SELECTED_CONFIG = "selected_config_name"
        private const val KEY_VPN_SHOULD_RUN = "vpn_should_run"
        private const val KEY_LAST_RUNNING_CONFIG = "last_running_config_name"
        private const val KEY_CRASH_COUNTER = "crash_restart_counter"
        private const val KEY_CRASH_WINDOW_START = "crash_restart_window_start"
        private const val KEY_LEARN_REBUILD = "learn_rebuild_v1"
        private const val KEY_NAT64_RESTORE = "nat64_refusal_restore_v1"

        // Groups carrying the app-layer refusal nat64 mark in the seed
        // config (see restoreAppLayerNat64). Keys must match the seed
        // grouping verbatim.
        private val NAT64_REFUSAL_GROUPS = listOf(
            "*.admin.microsoft.com;*.bingapis.com;*.login.live.com;*.login.microsoftonline.com;*.m365.cloud.microsoft;*.strate.office.com;admin.microsoft.com;bingapis.com;login.live.com;login.microsoftonline.com;m365.cloud.microsoft;strate.office.com" to
                Policy(mode = "direct", nat64 = true),
            "*.arena.ai;*.character.ai;*.chatgpt.com;*.claude.ai;*.grok.com;*.openai.com;*.poe.com;*.x.ai;arena.ai;character.ai;chatgpt.com;claude.ai;grok.com;openai.com;poe.com;x.ai" to
                Policy(nat64 = true),
            "*.facebook.com;*.facebook.net;*.fb.com;*.fbcdn.net;*.fbsbx.com;*.meta.ai;*.meta.com;facebook.com;facebook.net;fb.com;fbcdn.net;fbsbx.com;meta.ai;meta.com" to
                Policy(nat64 = true),
            "*.pixiv.net;pixiv.net;*.pximg.net;pximg.net" to
                Policy(nat64 = true)
        )
        private const val CRASH_WINDOW_MS = 60_000L
    }
}

data class ExportedLogFile(
    val uri: Uri,
    val fileName: String
)

