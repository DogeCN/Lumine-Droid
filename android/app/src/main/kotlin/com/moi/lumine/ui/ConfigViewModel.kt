package com.moi.lumine.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.moi.lumine.RuntimeLogSnapshot
import com.moi.lumine.VpnRuntimeState
import com.moi.lumine.VpnStatus
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import com.moi.lumine.repository.ExportedLogFile
import com.moi.lumine.repository.ConfigRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobile.Mobile

class RuleListState(
    val domainRules: List<String> = emptyList(),
    val ipRules: List<String> = emptyList()
)

class ConfigViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = ConfigRepository.get(application)

    private var configLoadJob: Job? = null
    private var loadedConfigName: String? = null
    private val _configError = MutableStateFlow<String?>(null)
    val configError: StateFlow<String?> = _configError

    fun dismissConfigError() { _configError.value = null }

    private suspend fun reportConfigFailure(block: suspend () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _configError.value = "配置保存失败：${e.message ?: "未知错误"}。请检查配置和存储状态后重试。"
            return false
        }
    }

    // Hot-reload the running core after a saved config change so rule/DNS
    // edits take effect without dropping the TUN interface. No-ops when
    // the VPN is not running (the next start reads the file anyway).
    private fun reloadCoreIfRunning() {
        if (!VpnRuntimeState.isVpnActive.value) return
        val name = _selectedConfigName.value
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { Mobile.reloadLumine(name) }
            val err = result.exceptionOrNull()?.message ?: result.getOrNull().orEmpty()
            if (err.isNotBlank()) {
                _configError.value = "配置已保存，但热重载失败：$err。请重启代理后生效。"
            }
        }
    }

    private val _currentConfig = MutableStateFlow(LumineConfig())
    val currentConfig: StateFlow<LumineConfig> = _currentConfig

    private val _ruleSearchQuery = MutableStateFlow("")

    /** Last rule-list page (0=domain, 1=ip); kept across navigation. */
    var ruleListPage: Int = 0
    val ruleSearchQuery: StateFlow<String> = _ruleSearchQuery

    // These indexes are accessed only by the serial mapLatest transform below.
    private var indexedDomainPolicies: Map<String, Policy>? = null
    private var indexedIpPolicies: Map<String, Policy>? = null
    private var sortedDomainKeys: List<String> = emptyList()
    private var sortedIpKeys: List<String> = emptyList()

    val homeWorkMode: StateFlow<String?> = _currentConfig
        .map { it.defaultPolicy.mode }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, _currentConfig.value.defaultPolicy.mode)
    @OptIn(ExperimentalCoroutinesApi::class)
    val ruleListState: StateFlow<RuleListState> = combine(_currentConfig, _ruleSearchQuery) { config, query ->
        config to query
    }.mapLatest { (config, query) ->
        withContext(Dispatchers.Default) {
            if (indexedDomainPolicies !== config.domainPolicies) {
                sortedDomainKeys = config.domainPolicies.keys.sorted()
                indexedDomainPolicies = config.domainPolicies
            }
            if (indexedIpPolicies !== config.ipPolicies) {
                sortedIpKeys = config.ipPolicies.keys.sorted()
                indexedIpPolicies = config.ipPolicies
            }
            val normalizedQuery = query.trim()
            fun filterKeys(keys: List<String>): List<String> {
                if (normalizedQuery.isEmpty()) return keys
                val matches = ArrayList<String>()
                keys.forEachIndexed { index, key ->
                    if (index % 256 == 0) ensureActive()
                    if (key.contains(normalizedQuery, ignoreCase = true)) matches.add(key)
                }
                return matches
            }
            RuleListState(
                domainRules = filterKeys(sortedDomainKeys),
                ipRules = filterKeys(sortedIpKeys)
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RuleListState())

    private val _configList = MutableStateFlow<List<String>>(emptyList())
    val configList: StateFlow<List<String>> = _configList

    private val _selectedConfigName = MutableStateFlow(repository.getSelectedConfigName())
    val selectedConfigName: StateFlow<String> = _selectedConfigName

    private val _selectedConfigDisplayName = MutableStateFlow(_selectedConfigName.value)
    val selectedConfigDisplayName: StateFlow<String> = _selectedConfigDisplayName

    private val _isExportingLogs = MutableStateFlow(false)
    val isExportingLogs: StateFlow<Boolean> = _isExportingLogs

    private val _logExportEvent = MutableStateFlow<LogExportEvent?>(null)
    val logExportEvent: StateFlow<LogExportEvent?> = _logExportEvent

    private val _logExportMessage = MutableStateFlow<String?>(null)
    val logExportMessage: StateFlow<String?> = _logExportMessage

    val logSnapshot: StateFlow<RuntimeLogSnapshot> = VpnRuntimeState.logSnapshot
    val isVpnActive: StateFlow<Boolean> = VpnRuntimeState.isVpnActive

    val vpnStatus: StateFlow<VpnStatus> = VpnRuntimeState.status
    val isLogCaptureEnabled: StateFlow<Boolean> = VpnRuntimeState.isLogCaptureEnabled

    private val _editingRuleKey = MutableStateFlow<String?>(null)
    val editingRuleKey: StateFlow<String?> = _editingRuleKey

    init {
        refreshConfigList()
        loadConfig(_selectedConfigName.value)
    }

    fun clearLogs() {
        VpnRuntimeState.clearLogs()
    }

    fun toggleLogCapture() {
        VpnRuntimeState.toggleLogCapture()
    }

    fun exportLogs() {
        if (_isExportingLogs.value) {
            return
        }

        viewModelScope.launch {
            _isExportingLogs.value = true
            try {
                val exported: ExportedLogFile = repository.exportLogs(
                    logs = logSnapshot.value.entries.map { it.raw },
                    status = vpnStatus.value,
                    selectedConfigName = _selectedConfigName.value,
                    extraSections = liveDiagnosticSections()
                )
                _logExportEvent.value = LogExportEvent(
                    uri = exported.uri,
                    fileName = exported.fileName
                )
            } catch (e: Exception) {
                _logExportMessage.value = e.message ?: "导出日志失败"
            } finally {
                _isExportingLogs.value = false
            }
        }
    }

    /**
     * Live state the log files do not hold, appended to every diagnostic
     * export: the connection audit (which app, which rule, which exit, how
     * each flow ended) and the learned-egress table. Best effort: a failing
     * section is left out rather than failing the export.
     */
    private suspend fun liveDiagnosticSections(): List<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            buildList<Pair<String, String>> {
                runCatching { Mobile.connAuditText() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { add("Connection-Audit" to it) }
                runCatching { Mobile.getLearnedEntries() }.getOrNull()
                    ?.takeIf { it.isNotBlank() && it != "[]" }
                    ?.let { add("Learned-Entries" to it) }
            }
        }

    fun consumeLogExportEvent() {
        _logExportEvent.value = null
    }

    fun consumeLogExportMessage() {
        _logExportMessage.value = null
    }

    fun reportLogExportMessage(message: String) {
        _logExportMessage.value = message
    }

    fun setEditingRule(key: String?) {
        _editingRuleKey.value = key
    }

    fun setRuleSearchQuery(query: String) {
        _ruleSearchQuery.value = query
    }

    fun refreshConfigList() {
        viewModelScope.launch {
            val configs = withContext(Dispatchers.IO) { repository.listConfigs() }
            _configList.value = configs
        }
    }

    fun loadConfig(name: String) {
        configLoadJob?.cancel()
        configLoadJob = viewModelScope.launch {
            try {
                val config = repository.loadConfig(name)
                if (config != null) {
                    coroutineContext.ensureActive()
                    _currentConfig.value = config
                    loadedConfigName = name
                    _selectedConfigName.value = name
                    repository.setSelectedConfigName(name)
                    updateSelectedConfigDisplayName()
                    reloadCoreIfRunning()
                } else {
                    _configError.value = "无法读取配置 $name：文件无效或含当前版本不支持的字段。原文件未修改。"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _configError.value = "无法读取配置 $name：${e.message ?: "未知错误"}。原文件未修改。"
            }
        }
    }

    private fun configIsLoaded(): Boolean {
        if (loadedConfigName == _selectedConfigName.value) return true
        _configError.value = "配置尚未成功加载，已阻止保存以保护原文件。"
        return false
    }

    fun saveConfig() {
        if (!configIsLoaded()) return
        val name = _selectedConfigName.value
        val config = _currentConfig.value
        viewModelScope.launch {
            if (reportConfigFailure { repository.saveConfig(name, config) }) reloadCoreIfRunning()
        }
    }

    fun updateConfig(updated: LumineConfig) {
        _currentConfig.value = updated
    }

    // Copying a large policy map on the Compose thread blocks navigation and
    // animations. Rebase if another edit completes while the copy is running.
    fun saveRule(type: String, oldKey: String, newKey: String, policy: Policy) {
        if (!configIsLoaded()) return
        val name = _selectedConfigName.value
        val original = _currentConfig.value
        viewModelScope.launch {
            var base = original
            while (true) {
                val updated = withContext(Dispatchers.Default) {
                    if (type == "domain") {
                        val rules = base.domainPolicies.toMutableMap()
                        if (oldKey != newKey) rules.remove(oldKey)
                        rules[newKey] = policy
                        base.copy(domainPolicies = rules)
                    } else {
                        val rules = base.ipPolicies.toMutableMap()
                        if (oldKey != newKey) rules.remove(oldKey)
                        rules[newKey] = policy
                        base.copy(ipPolicies = rules)
                    }
                }
                if (_selectedConfigName.value != name) {
                    _configError.value = "配置已切换，本次规则修改未保存，请重新编辑。"
                    return@launch
                }
                if (_currentConfig.value !== base) {
                    base = _currentConfig.value
                    continue
                }
                _currentConfig.value = updated
                if (reportConfigFailure { repository.saveConfig(name, updated) }) reloadCoreIfRunning()
                return@launch
            }
        }
    }

    fun setRuleEnabled(key: String, enabled: Boolean) {
        if (!configIsLoaded()) return
        val config = _currentConfig.value
        val flag = if (enabled) null else false
        val updated = when {
            key in config.domainPolicies ->
                config.copy(domainPolicies = config.domainPolicies.mapValues { (k, p) ->
                    if (k == key) p.copy(enabled = flag) else p
                })
            key in config.ipPolicies ->
                config.copy(ipPolicies = config.ipPolicies.mapValues { (k, p) ->
                    if (k == key) p.copy(enabled = flag) else p
                })
            else -> return
        }
        updateConfig(updated)
        saveConfig()
    }

    fun setRulesEnabled(keys: Collection<String>, enabled: Boolean) {
        if (!configIsLoaded()) return
        val config = _currentConfig.value
        val keySet = keys.toSet()
        val flag = if (enabled) null else false
        updateConfig(
            config.copy(
                domainPolicies = config.domainPolicies.mapValues { (k, p) ->
                    if (k in keySet) p.copy(enabled = flag) else p
                },
                ipPolicies = config.ipPolicies.mapValues { (k, p) ->
                    if (k in keySet) p.copy(enabled = flag) else p
                }
            )
        )
        saveConfig()
    }

    /** Set the mode on every selected rule (enabled or disabled), one save. */
    fun setRulesMode(keys: Collection<String>, mode: String) {
        if (!configIsLoaded()) return
        val keySet = keys.toSet()
        val config = _currentConfig.value
        updateConfig(
            config.copy(
                domainPolicies = config.domainPolicies.mapValues { (k, p) ->
                    if (k in keySet) p.copy(mode = mode) else p
                },
                ipPolicies = config.ipPolicies.mapValues { (k, p) ->
                    if (k in keySet) p.copy(mode = mode) else p
                }
            )
        )
        saveConfig()
    }

    fun deleteRules(keys: Collection<String>) {
        if (!configIsLoaded()) return
        val keySet = keys.toSet()
        val config = _currentConfig.value
        updateConfig(
            config.copy(
                domainPolicies = config.domainPolicies.filterKeys { it !in keySet },
                ipPolicies = config.ipPolicies.filterKeys { it !in keySet }
            )
        )
        saveConfig()
    }

    fun deleteRule(key: String) {
        if (!configIsLoaded()) return
        val config = _currentConfig.value
        updateConfig(
            config.copy(
                domainPolicies = config.domainPolicies - key,
                ipPolicies = config.ipPolicies - key
            )
        )
        saveConfig()
    }

    fun applyConfig(name: String) {
        loadConfig(name)
    }

    suspend fun exportCurrentConfig(): ExportedLogFile {
        return repository.exportConfigJson(_selectedConfigName.value, _currentConfig.value)
    }

    suspend fun importConfigUri(uri: Uri): String? {
        val (error, configName) = repository.importConfigFromUri(uri)
        if (error != null) {
            return error
        }
        refreshConfigList()
        configName?.let { loadConfig(it) }
        return null
    }

    private fun updateSelectedConfigDisplayName() {
        _selectedConfigDisplayName.value = _selectedConfigName.value
    }

}

data class LogExportEvent(
    val uri: Uri,
    val fileName: String
)
