package com.moi.lumine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VpnStatus(
    val phase: String = "idle",
    val message: String = "点此启动服务"
)

enum class RuntimeLogLevel {
    Info,
    Warn,
    Error,
    Debug,
    Other
}

data class RuntimeLogEntry(
    val id: Long,
    val raw: String,
    val timestamp: String?,
    val tag: String?,
    val level: RuntimeLogLevel,
    val message: String
)

data class RuntimeLogSnapshot(
    val entries: List<RuntimeLogEntry> = emptyList(),
    val totalCount: Int = 0,
    val infoCount: Int = 0,
    val errorCount: Int = 0,
    val debugCount: Int = 0,
    val warnCount: Int = 0
)

object VpnRuntimeState {
    private const val MAX_LOG_ENTRIES = 1000

    // Go's console logger writes `yyyy-MM-dd HH:mm:ss.SSS`, while older
    // files and some producers use `yyyy/MM/dd HH:mm:ss`. The timestamp can
    // follow a session tag, so do not anchor the expression to byte zero.
    private val TIMESTAMP_REGEX = Regex(
        """\d{4}[-/]\d{2}[-/]\d{2} \d{2}:\d{2}:\d{2}(?:[.,]\d{1,6})?\s+"""
    )
    private val TAG_REGEX = Regex("""^\[[^\]]+\]\s*""")
    private val LEVEL_REGEX = Regex(
        """^(TRACE|DEBUG|INFO|WARN|WARNING|ERROR)\s+""",
        RegexOption.IGNORE_CASE
    )

    private val _status = MutableStateFlow(VpnStatus())
    val status: StateFlow<VpnStatus> = _status.asStateFlow()

    private val _isVpnActive = MutableStateFlow(false)
    val isVpnActive: StateFlow<Boolean> = _isVpnActive.asStateFlow()

    // Kept for compatibility with the service. The old capture switch is
    // intentionally no longer exposed in the UI; collection remains on.
    private val _isLogCaptureEnabled = MutableStateFlow(true)
    val isLogCaptureEnabled: StateFlow<Boolean> = _isLogCaptureEnabled.asStateFlow()

    private val _logSnapshot = MutableStateFlow(RuntimeLogSnapshot())
    val logSnapshot: StateFlow<RuntimeLogSnapshot> = _logSnapshot.asStateFlow()

    private val logLock = Any()
    private val logBuffer = ArrayDeque<RuntimeLogEntry>(MAX_LOG_ENTRIES)
    private var nextLogId = 0L
    private var infoCount = 0
    private var errorCount = 0
    private var debugCount = 0
    private var warnCount = 0

    fun setStatus(phase: String, message: String) {
        _status.value = VpnStatus(phase = phase, message = message)
    }

    fun setActive(active: Boolean) {
        _isVpnActive.value = active
    }

    fun setLogCaptureEnabled(enabled: Boolean) {
        _isLogCaptureEnabled.value = enabled
    }

    fun toggleLogCapture() {
        _isLogCaptureEnabled.value = !_isLogCaptureEnabled.value
    }

    fun appendLogs(lines: List<String>) {
        if (!_isLogCaptureEnabled.value || lines.isEmpty()) {
            return
        }
        synchronized(logLock) {
            lines.forEach { raw -> appendEntryLocked(raw) }
            trimLogBufferLocked()
            emitLogSnapshotLocked()
        }
    }

    /**
     * Restore recent on-disk history and merge it with lines already pumped
     * into this process. Only a disk suffix/live prefix overlap is removed;
     * matching an older subsequence must not discard newer live records.
     */
    fun restoreLogs(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(logLock) {
            val live = logBuffer.map { it.raw }
            val merged = mergeLogHistory(lines, live)
            logBuffer.clear()
            resetLogCountsLocked()
            merged.forEach { raw -> appendEntryLocked(raw) }
            trimLogBufferLocked()
            emitLogSnapshotLocked()
        }
    }

    private fun resetLogCountsLocked() {
        infoCount = 0
        errorCount = 0
        debugCount = 0
        warnCount = 0
    }

    private fun appendEntryLocked(raw: String) {
        if (raw.isBlank()) return
        val entry = parseLogEntry(raw)
        logBuffer.addLast(entry)
        incrementCount(entry.level)
    }

    private fun trimLogBufferLocked() {
        while (logBuffer.size > MAX_LOG_ENTRIES) {
            decrementCount(logBuffer.removeFirst().level)
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            logBuffer.clear()
            nextLogId = 0L
            infoCount = 0
            errorCount = 0
            debugCount = 0
            warnCount = 0
            _logSnapshot.value = RuntimeLogSnapshot()
        }
    }

    private fun emitLogSnapshotLocked() {
        _logSnapshot.value = RuntimeLogSnapshot(
            entries = logBuffer.toList(),
            totalCount = logBuffer.size,
            infoCount = infoCount,
            errorCount = errorCount,
            debugCount = debugCount,
            warnCount = warnCount
        )
    }

    private fun parseLogEntry(raw: String): RuntimeLogEntry {
        val trimmedRaw = raw.trim()
        val timestampMatch = TIMESTAMP_REGEX.find(trimmedRaw)
        val timestamp = timestampMatch?.value?.trim()
        val beforeTimestamp = if (timestampMatch != null) {
            trimmedRaw.substring(0, timestampMatch.range.first).trim()
        } else {
            ""
        }
        var rest = if (timestampMatch != null) {
            trimmedRaw.substring(timestampMatch.range.last + 1).trim()
        } else {
            trimmedRaw
        }

        // consoleLogger places an optional prefix (for example `[DNS]` or
        // `T1a2b`) before the timestamp. Keep that prefix as the tag. Older
        // files may instead put a bracketed tag after the timestamp/level.
        val prefixTag = beforeTimestamp.takeIf { it.isNotEmpty() }
        val tagMatch = if (prefixTag == null) TAG_REGEX.find(rest) else null
        var tag = prefixTag ?: tagMatch?.value?.trim()
        if (tagMatch != null) {
            rest = rest.substring(tagMatch.range.last + 1).trim()
        }

        val levelMatch = LEVEL_REGEX.find(rest)
        val level = when (levelMatch?.groupValues?.get(1)?.uppercase()) {
            "TRACE", "DEBUG" -> RuntimeLogLevel.Debug
            "INFO" -> RuntimeLogLevel.Info
            "WARN", "WARNING" -> RuntimeLogLevel.Warn
            "ERROR" -> RuntimeLogLevel.Error
            else -> detectLogLevel(rest)
        }
        var message = if (levelMatch != null) {
            rest.substring(levelMatch.range.last + 1).trim()
        } else {
            rest
        }
        if (tag == null) {
            val trailingTag = TAG_REGEX.find(message)
            if (trailingTag != null) {
                tag = trailingTag.value.trim()
                message = message.substring(trailingTag.range.last + 1).trim()
            }
        }

        return RuntimeLogEntry(
            id = nextLogId++,
            raw = raw,
            timestamp = timestamp,
            tag = tag,
            level = level,
            message = message
        )
    }

    private fun detectLogLevel(message: String): RuntimeLogLevel {
        val lower = message.lowercase()
        return when {
            lower.contains("error") || lower.contains("failed") || lower.contains("panic") ->
                RuntimeLogLevel.Error
            lower.contains("warn") -> RuntimeLogLevel.Warn
            lower.contains("debug") || lower.contains("closed") || lower.contains("trace") ->
                RuntimeLogLevel.Debug
            lower.contains("info") || lower.contains("started") || lower.contains("connect") ->
                RuntimeLogLevel.Info
            else -> RuntimeLogLevel.Other
        }
    }

    private fun incrementCount(level: RuntimeLogLevel) {
        when (level) {
            RuntimeLogLevel.Info -> infoCount += 1
            RuntimeLogLevel.Warn -> warnCount += 1
            RuntimeLogLevel.Error -> errorCount += 1
            RuntimeLogLevel.Debug -> debugCount += 1
            RuntimeLogLevel.Other -> Unit
        }
    }

    private fun decrementCount(level: RuntimeLogLevel) {
        when (level) {
            RuntimeLogLevel.Info -> infoCount -= 1
            RuntimeLogLevel.Warn -> warnCount -= 1
            RuntimeLogLevel.Error -> errorCount -= 1
            RuntimeLogLevel.Debug -> debugCount -= 1
            RuntimeLogLevel.Other -> Unit
        }
    }
}
