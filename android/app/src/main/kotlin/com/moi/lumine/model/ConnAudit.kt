package com.moi.lumine.model

import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

/** How many flows the connection-tracking page keeps (the Go ring holds the same). */
const val CONN_AUDIT_CAP = 2000

/**
 * One flow of the Go connection audit (`mobile/conn_audit.go`): who opened it,
 * what decided its exit, which exit carried it and how it ended. Every field
 * has a default because Go omits empty ones.
 *
 * This package is kept by R8 and parsed reflectively (see `proguard-rules.pro`).
 */
data class ConnAuditEntry(
    val id: Long = 0,
    val rev: Long = 0,
    /** Epoch milliseconds the flow was first seen. */
    val ts: Long = 0,
    /** `tcp` or `udp`. */
    val proto: String = "",
    /** Owning package (or `uid:N`); empty while unknown. */
    val app: String = "",
    val host: String = "",
    val port: Int = 0,
    /** Decision source: rule, app, learned, gfw, plain, default, local or block. */
    val src: String = "",
    /** Pattern of the user rule that matched. */
    val rule: String = "",
    val mode: String = "",
    /** Exit actually used (or expected): direct, nat64 or warp. */
    val egress: String = "",
    val target: String = "",
    /** pending, ok, answered, reset, fail, blocked or dropped. */
    val state: String = "",
    val err: String = "",
    /** Error class: timeout, refused, reset, unreach, warp, owner, canceled, plan or other. */
    @Json(name = "errk") val errKind: String = "",
    /** 漏网: no rule, app route, learned entry or built-in list decided this flow. */
    val leak: Boolean = false,
    /** Packets dropped by the UDP/443 policy. */
    val drops: Int = 0
)

/** `{"rev":N,"first":M,"entries":[...]}`: the changes since a revision. */
data class ConnAuditSnapshot(
    val rev: Long = 0,
    /** Oldest id the Go side still holds; older ones were evicted or cleared. */
    val first: Long = 1,
    val entries: List<ConnAuditEntry> = emptyList()
)

private val connAuditAdapter by lazy {
    Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(ConnAuditSnapshot::class.java)
}

/** Parses [GetConnAudit][mobile.Mobile.getConnAudit] output; null when it is not valid. */
fun parseConnAudit(json: String): ConnAuditSnapshot? =
    runCatching { connAuditAdapter.fromJson(json) }.getOrNull()

/**
 * The page's copy of the audit: entries newest first plus the revision to
 * poll from. Merging is pure so the list logic is unit-tested off-device.
 */
data class ConnAuditState(
    val rev: Long = 0,
    val entries: List<ConnAuditEntry> = emptyList()
) {
    /**
     * Applies [snapshot]: changed entries replace theirs by id, new ones join,
     * anything older than the snapshot's `first` is dropped, and the newest
     * [cap] remain. A snapshot from an older revision (the Go side restarted)
     * replaces everything.
     */
    fun merge(snapshot: ConnAuditSnapshot, cap: Int = CONN_AUDIT_CAP): ConnAuditState {
        val base = if (snapshot.rev < rev) emptyList<ConnAuditEntry>() else entries
        val byId = LinkedHashMap<Long, ConnAuditEntry>(base.size + snapshot.entries.size)
        for (entry in base) {
            if (entry.id >= snapshot.first) byId[entry.id] = entry
        }
        for (entry in snapshot.entries) byId[entry.id] = entry
        val newestFirst = byId.values.sortedByDescending { it.id }
        return ConnAuditState(
            rev = snapshot.rev,
            entries = if (newestFirst.size > cap) newestFirst.take(cap) else newestFirst
        )
    }
}

/** The filter chips of the connection list, in the order they are shown. */
enum class ConnFilter {
    All,

    /** 漏网: no rule, app route, learned entry or list decided the flow. */
    Leak,

    /** Reset, refused, timed out or otherwise failed. */
    Failed,

    /** Decided by a user rule, a per-app route, the built-in list or a block. */
    Rule,

    /** Decided by a learned entry. */
    Learned;

    fun matches(entry: ConnAuditEntry): Boolean = when (this) {
        All -> true
        Leak -> entry.leak
        Failed -> entry.state == "reset" || entry.state == "fail"
        Rule -> entry.src == "rule" || entry.src == "app" || entry.src == "gfw" || entry.src == "block"
        Learned -> entry.src == "learned"
    }
}

/** Entries per chip, in one pass. */
fun List<ConnAuditEntry>.countByFilter(): Map<ConnFilter, Int> {
    val counts = ConnFilter.entries.associateWith { 0 }.toMutableMap()
    for (entry in this) {
        for (filter in ConnFilter.entries) {
            if (filter.matches(entry)) counts[filter] = (counts[filter] ?: 0) + 1
        }
    }
    return counts
}

/**
 * Case-insensitive search over what a user looks for: the host, the app
 * (package and [appLabel]), the matched rule, the exit and the port.
 */
fun ConnAuditEntry.matchesQuery(query: String, appLabel: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    return host.contains(q, ignoreCase = true) ||
        app.contains(q, ignoreCase = true) ||
        appLabel.contains(q, ignoreCase = true) ||
        rule.contains(q, ignoreCase = true) ||
        target.contains(q, ignoreCase = true) ||
        egress.contains(q, ignoreCase = true) ||
        proto.contains(q, ignoreCase = true) ||
        port.toString() == q
}
