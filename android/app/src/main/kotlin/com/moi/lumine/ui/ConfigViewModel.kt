package com.moi.lumine.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.moi.lumine.RuntimeLogSnapshot
import com.moi.lumine.RuntimeLogStore
import com.moi.lumine.ConnectionState
import com.moi.lumine.VpnController
import com.moi.lumine.core.bridge.LumineCoreGateway
import com.moi.lumine.data.config.ApplyMode
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import com.moi.lumine.repository.ExportedLogFile
import com.moi.lumine.model.SubscriptionProfile
import com.moi.lumine.repository.ConfigRepository
import com.moi.lumine.repository.DownloadPhase
import com.moi.lumine.repository.DownloadStatus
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

class RuleListState(
    val domainRules: List<String> = emptyList(),
    val ipRules: List<String> = emptyList()
)

class ConfigViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = ConfigRepository(application)
    private val core = LumineCoreGateway.get(application)

    private var configLoadJob: Job? = null
    private var loadedConfigName: String? = null
    private val _configError = MutableStateFlow<String?>(null)
    val configError: StateFlow<String?> = _configError

    fun dismissConfigError() { _configError.value = null }

    private suspend fun reportConfigFailure(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _configError.value = "配置保存失败：${e.message ?: "未知错误"}。请检查配置和存储状态后重试。"
        }
    }

    private val _currentConfig = MutableStateFlow(LumineConfig())
    val currentConfig: StateFlow<LumineConfig> = _currentConfig

    private val _ruleSearchQuery = MutableStateFlow("")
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

    private val _disabledRuleKeys = MutableStateFlow<Set<String>>(emptySet())
    val disabledRuleKeys: StateFlow<Set<String>> = _disabledRuleKeys

    private val _subscriptions = MutableStateFlow<List<SubscriptionProfile>>(emptyList())
    val subscriptions: StateFlow<List<SubscriptionProfile>> = _subscriptions

    private val _subscriptionBusyId = MutableStateFlow<String?>(null)
    val subscriptionBusyId: StateFlow<String?> = _subscriptionBusyId

    private val _isRefreshingAllSubscriptions = MutableStateFlow(false)
    val isRefreshingAllSubscriptions: StateFlow<Boolean> = _isRefreshingAllSubscriptions

    private val _subscriptionMessage = MutableStateFlow<String?>(null)
    val subscriptionMessage: StateFlow<String?> = _subscriptionMessage

    private val _subscriptionImportState = MutableStateFlow(SubscriptionImportState())
    val subscriptionImportState: StateFlow<SubscriptionImportState> = _subscriptionImportState

    private val _isExportingLogs = MutableStateFlow(false)
    val isExportingLogs: StateFlow<Boolean> = _isExportingLogs

    private val _logExportEvent = MutableStateFlow<LogExportEvent?>(null)
    val logExportEvent: StateFlow<LogExportEvent?> = _logExportEvent

    private val _logExportMessage = MutableStateFlow<String?>(null)
    val logExportMessage: StateFlow<String?> = _logExportMessage

    val logSnapshot: StateFlow<RuntimeLogSnapshot> = RuntimeLogStore.logSnapshot
    val isVpnActive: StateFlow<Boolean> = VpnController.state
        .map { it.tunnelActive }
        .stateIn(viewModelScope, SharingStarted.Eagerly, VpnController.state.value.tunnelActive)

    val vpnStatus: StateFlow<ConnectionState> = VpnController.state
    val isLogCaptureEnabled: StateFlow<Boolean> = RuntimeLogStore.isLogCaptureEnabled

    private val _editingRuleKey = MutableStateFlow<String?>(null)
    val editingRuleKey: StateFlow<String?> = _editingRuleKey

    init {
        refreshConfigList()
        refreshSubscriptions()
        loadConfig(_selectedConfigName.value)
    }

    fun clearLogs() {
        RuntimeLogStore.clearLogs()
    }

    fun toggleLogCapture() {
        RuntimeLogStore.toggleLogCapture()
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
                    selectedConfigName = _selectedConfigName.value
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

    fun consumeLogExportEvent() {
        _logExportEvent.value = null
    }

    fun consumeLogExportMessage() {
        _logExportMessage.value = null
    }

    fun reportLogExportMessage(message: String) {
        _logExportMessage.value = message
    }

    fun resetSubscriptionImportState() {
        if (!_subscriptionImportState.value.isRunning) {
            _subscriptionImportState.value = SubscriptionImportState()
        }
    }

    fun setEditingRule(key: String?) {
        _editingRuleKey.value = key
    }

    fun setRuleSearchQuery(query: String) {
        _ruleSearchQuery.value = query
    }

    fun consumeSubscriptionMessage() {
        _subscriptionMessage.value = null
    }

    fun refreshConfigList() {
        viewModelScope.launch {
            val configs = withContext(Dispatchers.IO) { repository.listConfigs() }
            _configList.value = configs
        }
    }

    fun refreshSubscriptions() {
        viewModelScope.launch {
            val subscriptions = repository.loadSubscriptions()
                .sortedWith(compareByDescending<SubscriptionProfile> { it.updatedAt }.thenBy { it.name.lowercase() })
            _subscriptions.value = subscriptions
            updateSelectedConfigDisplayName()
        }
    }

    fun loadConfig(name: String) {
        configLoadJob?.cancel()
        configLoadJob = viewModelScope.launch {
            try {
                val config = repository.loadConfig(name)
                if (config != null) {
                    val disabled = repository.disabledRuleKeys(name)
                    coroutineContext.ensureActive()
                    _currentConfig.value = config
                    loadedConfigName = name
                    _selectedConfigName.value = name
                    repository.setSelectedConfigName(name)
                    updateSelectedConfigDisplayName()
                    _disabledRuleKeys.value = disabled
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

    private suspend fun applySavedConfigIfActive(name: String) {
        val state = VpnController.state.value
        if (!state.coreRunning || state.activeConfig != name) return
        val raw = repository.readRawConfig(name)
            ?: throw IllegalStateException("保存后的配置无法读取")
        val result = core.applyConfig(raw)
        when {
            result.isBlank() -> Unit
            result.startsWith("rebuild_required:") -> VpnController.requestTunnelRebuild(getApplication(), name)
            result.startsWith("restart_required:") -> VpnController.requestCoreRestart(getApplication(), name)
            else -> throw IllegalStateException(result)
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
            reportConfigFailure {
                val wasActive = VpnController.state.value.coreRunning &&
                    VpnController.state.value.activeConfig == name
                val previous = if (wasActive) repository.readRawConfig(name) else null
                val mode = repository.saveConfig(name, config)
                if (wasActive) {
                    val raw = repository.readRawConfig(name)
                        ?: throw IllegalStateException("保存后的配置无法读取")
                    val result = if (mode == ApplyMode.HotSwap) core.applyConfig(raw) else "rebuild_required: route-affecting config changed"
                    when {
                        result.isBlank() -> Unit
                        result.startsWith("rebuild_required:") ->
                            VpnController.requestTunnelRebuild(getApplication(), name)
                        result.startsWith("restart_required:") ->
                            VpnController.requestCoreRestart(getApplication(), name)
                        else -> {
                            if (previous != null) repository.restoreRawConfig(name, previous)
                            throw IllegalStateException(result)
                        }
                    }
                }
            }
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
                reportConfigFailure {
                    repository.saveConfig(name, updated)
                    applySavedConfigIfActive(name)
                }
                return@launch
            }
        }
    }

    fun setRuleEnabled(key: String, enabled: Boolean) {
        if (!configIsLoaded()) return
        val name = _selectedConfigName.value
        val config = _currentConfig.value
        viewModelScope.launch {
            reportConfigFailure {
                repository.setRuleEnabled(name, config, key, enabled)
                applySavedConfigIfActive(name)
                val disabled = repository.disabledRuleKeys(name)
                if (_selectedConfigName.value == name) _disabledRuleKeys.value = disabled
            }
        }
    }

    fun deleteRule(key: String) {
        if (!configIsLoaded()) return
        val name = _selectedConfigName.value
        val config = _currentConfig.value
        viewModelScope.launch {
            reportConfigFailure {
                val updated = repository.deleteRule(name, config, key)
                applySavedConfigIfActive(name)
                val disabled = repository.disabledRuleKeys(name)
                if (_selectedConfigName.value == name && _currentConfig.value === config) {
                    _currentConfig.value = updated
                    _disabledRuleKeys.value = disabled
                }
            }
        }
    }

    fun applyConfig(name: String) {
        loadConfig(name)
    }

    fun activateConfig(name: String) {
        val previous = VpnController.state.value.activeConfig
        loadConfig(name)
        viewModelScope.launch {
            val state = VpnController.state.value
            when {
                state.coreRunning -> {
                    val raw = repository.readRawConfig(name)
                    if (raw == null) {
                        _configError.value = "无法读取配置 $name，当前连接未更改。"
                        return@launch
                    }
                    when (val result = core.applyConfig(raw)) {
                        "" -> VpnController.requestSetActiveConfig(getApplication(), name)
                        else -> when {
                            result.startsWith("rebuild_required:") ->
                                VpnController.requestTunnelRebuild(getApplication(), name)
                            result.startsWith("restart_required:") ->
                                VpnController.requestCoreRestart(getApplication(), name)
                            else -> {
                                if (previous != null) {
                                    repository.setSelectedConfigName(previous)
                                    loadConfig(previous)
                                }
                                _configError.value = "配置未应用：$result"
                            }
                        }
                    }
                }
                state.phase == "starting" || state.phase == "stopping" || state.tunnelActive ->
                    VpnController.requestTunnelRebuild(getApplication(), name)
            }
        }
    }

    fun addSubscription(name: String, url: String) {
        val trimmedName = name.trim()
        val trimmedUrl = url.trim()
        if (trimmedName.isEmpty() || trimmedUrl.isEmpty()) {
            _subscriptionImportState.value = SubscriptionImportState(
                stage = SubscriptionImportStage.Error,
                title = "名称和订阅链接都不能为空"
            )
            return
        }
        if (_subscriptions.value.any { it.url.equals(trimmedUrl, ignoreCase = true) }) {
            _subscriptionImportState.value = SubscriptionImportState(
                stage = SubscriptionImportStage.Error,
                title = "这个订阅链接已经添加过了"
            )
            return
        }

        viewModelScope.launch {
            _subscriptionImportState.value = SubscriptionImportState(
                stage = SubscriptionImportStage.Validating,
                title = "正在校验订阅信息",
                detail = trimmedName,
                progress = 0.08f,
                isRunning = true
            )
            _subscriptionBusyId.value = NEW_SUBSCRIPTION_ID
            try {
                val downloaded = repository.downloadConfigDocument(trimmedUrl) { status ->
                    _subscriptionImportState.value = status.toImportState(trimmedName)
                }
                _subscriptionImportState.value = SubscriptionImportState(
                    stage = SubscriptionImportStage.Saving,
                    title = "正在保存配置",
                    detail = trimmedName,
                    progress = 0.94f,
                    isRunning = true
                )
                val configName = repository.generateConfigName(trimmedName)
                repository.saveRawConfig(configName, downloaded.rawJson)

                val subscription = SubscriptionProfile(
                    id = configName,
                    name = trimmedName,
                    url = trimmedUrl,
                    configName = configName,
                    updatedAt = System.currentTimeMillis()
                )
                val updated = (_subscriptions.value + subscription)
                    .sortedWith(compareByDescending<SubscriptionProfile> { it.updatedAt }.thenBy { it.name.lowercase() })
                repository.saveSubscriptions(updated)
                _subscriptions.value = updated
                refreshConfigList()
                updateSelectedConfigDisplayName()
                _subscriptionImportState.value = SubscriptionImportState(
                    stage = SubscriptionImportStage.Success,
                    title = "导入完成",
                    detail = trimmedName,
                    progress = 1f,
                    isRunning = false
                )
                _subscriptionMessage.value = "已导入订阅 $trimmedName"
            } catch (e: Exception) {
                _subscriptionImportState.value = SubscriptionImportState(
                    stage = SubscriptionImportStage.Error,
                    title = e.message ?: "导入订阅失败",
                    detail = trimmedName
                )
            } finally {
                _subscriptionBusyId.value = null
            }
        }
    }

    fun refreshSubscription(subscription: SubscriptionProfile) {
        viewModelScope.launch {
            _subscriptionBusyId.value = subscription.id
            try {
                val downloaded = repository.downloadConfigDocument(subscription.url)
                repository.saveRawConfig(subscription.configName, downloaded.rawJson)
                applySavedConfigIfActive(subscription.configName)
                val updatedSubscription = subscription.copy(updatedAt = System.currentTimeMillis())
                val updated = _subscriptions.value.map {
                    if (it.id == subscription.id) updatedSubscription else it
                }.sortedWith(compareByDescending<SubscriptionProfile> { it.updatedAt }.thenBy { it.name.lowercase() })
                repository.saveSubscriptions(updated)
                _subscriptions.value = updated
                _subscriptionMessage.value = "已更新 ${subscription.name}"
                if (_selectedConfigName.value == subscription.configName) {
                    loadConfig(subscription.configName)
                }
            } catch (e: Exception) {
                _subscriptionMessage.value = e.message ?: "刷新订阅失败"
            } finally {
                _subscriptionBusyId.value = null
            }
        }
    }

    fun refreshAllSubscriptions() {
        val items = _subscriptions.value
        if (items.isEmpty()) {
            _subscriptionMessage.value = "还没有订阅可以刷新"
            return
        }

        viewModelScope.launch {
            _isRefreshingAllSubscriptions.value = true
            try {
                for (subscription in items) {
                    _subscriptionBusyId.value = subscription.id
                    val downloaded = repository.downloadConfigDocument(subscription.url)
                    repository.saveRawConfig(subscription.configName, downloaded.rawJson)
                    applySavedConfigIfActive(subscription.configName)
                    _subscriptions.value = _subscriptions.value.map {
                        if (it.id == subscription.id) it.copy(updatedAt = System.currentTimeMillis()) else it
                    }
                }
                val normalized = _subscriptions.value
                    .sortedWith(compareByDescending<SubscriptionProfile> { it.updatedAt }.thenBy { it.name.lowercase() })
                repository.saveSubscriptions(normalized)
                _subscriptions.value = normalized
                if (_selectedConfigName.value in normalized.map { it.configName }) {
                    loadConfig(_selectedConfigName.value)
                }
                _subscriptionMessage.value = "订阅已全部刷新"
            } catch (e: Exception) {
                _subscriptionMessage.value = e.message ?: "批量刷新失败"
            } finally {
                _subscriptionBusyId.value = null
                _isRefreshingAllSubscriptions.value = false
            }
        }
    }

    fun applySubscription(subscription: SubscriptionProfile) {
        applyConfig(subscription.configName)
        _subscriptionMessage.value = "已应用 ${subscription.name}"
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

    fun deleteSubscription(subscription: SubscriptionProfile) {
        viewModelScope.launch {
            repository.deleteConfig(subscription.configName)
            val updated = _subscriptions.value.filterNot { it.id == subscription.id }
            repository.saveSubscriptions(updated)
            _subscriptions.value = updated
            refreshConfigList()
            if (_selectedConfigName.value == subscription.configName) {
                applyConfig("config")
            } else {
                updateSelectedConfigDisplayName()
            }
            _subscriptionMessage.value = "已删除 ${subscription.name}"
        }
    }

    private fun updateSelectedConfigDisplayName() {
        val match = _subscriptions.value.firstOrNull { it.configName == _selectedConfigName.value }
        _selectedConfigDisplayName.value = match?.name ?: _selectedConfigName.value
    }

    companion object {
        const val NEW_SUBSCRIPTION_ID = "__new_subscription__"
    }
}

data class LogExportEvent(
    val uri: Uri,
    val fileName: String
)

data class SubscriptionImportState(
    val stage: SubscriptionImportStage = SubscriptionImportStage.Idle,
    val title: String = "",
    val detail: String? = null,
    val progress: Float? = null,
    val isRunning: Boolean = false
)

enum class SubscriptionImportStage {
    Idle,
    Validating,
    Connecting,
    Downloading,
    Parsing,
    Saving,
    Success,
    Error
}

private fun DownloadStatus.toImportState(name: String): SubscriptionImportState {
    return when (phase) {
        DownloadPhase.Connecting -> SubscriptionImportState(
            stage = SubscriptionImportStage.Connecting,
            title = "正在连接订阅服务器",
            detail = name,
            progress = 0.16f,
            isRunning = true
        )

        DownloadPhase.Downloading -> {
            val progressValue = totalBytes
                ?.takeIf { it > 0L }
                ?.let { total ->
                    val ratio = downloadedBytes.toFloat() / total.toFloat()
                    (0.18f + ratio.coerceIn(0f, 1f) * 0.62f).coerceIn(0f, 0.8f)
                }
            val detailText = totalBytes
                ?.takeIf { it > 0L }
                ?.let { total -> "已下载 ${formatBytes(downloadedBytes)} / ${formatBytes(total)}" }
                ?: "已下载 ${formatBytes(downloadedBytes)}"
            SubscriptionImportState(
                stage = SubscriptionImportStage.Downloading,
                title = "正在下载配置",
                detail = detailText,
                progress = progressValue,
                isRunning = true
            )
        }

        DownloadPhase.Parsing -> SubscriptionImportState(
            stage = SubscriptionImportStage.Parsing,
            title = "正在解析配置",
            detail = "已接收 ${formatBytes(downloadedBytes)}",
            progress = 0.88f,
            isRunning = true
        )
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) {
        return "${bytes} B"
    }
    if (bytes < 1024L * 1024L) {
        return String.format("%.1f KB", bytes / 1024f)
    }
    return String.format("%.2f MB", bytes / (1024f * 1024f))
}
