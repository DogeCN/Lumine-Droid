package com.moi.lumine.ui.screens

import com.moi.lumine.model.ConnAuditEntry

/** Colour family of a state pill; the screen maps it onto the theme's status tokens. */
internal enum class StateTone { Neutral, Good, Warn, Bad }

/** Who decided the flow, as the short pill the list shows. */
internal fun decisionLabel(entry: ConnAuditEntry): String = when (entry.src) {
    "rule" -> if (entry.rule.isNotEmpty()) "规则 ${entry.rule}" else "规则"
    "app" -> "应用路由"
    "learned" -> "学习命中"
    "gfw" -> "GFW 名单"
    "plain", "default" -> "漏网"
    "local" -> "局域网"
    "block" -> if (entry.rule.isNotEmpty()) "拦截 ${entry.rule}" else "拦截"
    else -> ""
}

/** The exit the flow used (or is about to use). */
internal fun egressLabel(egress: String): String = when (egress) {
    "direct" -> "直连"
    "nat64" -> "NAT64"
    "warp" -> "WARP"
    "unknown" -> "未确定"
    else -> ""
}

/** How the flow ended, as one or two words. */
internal fun stateLabel(entry: ConnAuditEntry): String = when (entry.state) {
    "pending" -> "连接中"
    "ok" -> if (entry.proto == "udp") "活跃" else "已连接"
    "answered" -> "已响应"
    "reset" -> "重置"
    "blocked" -> "拦截"
    "dropped" -> "丢弃"
    "fail" -> when (entry.errKind) {
        "timeout" -> "超时"
        "refused" -> "拒绝"
        "reset" -> "重置"
        "unreach" -> "不可达"
        "warp" -> "WARP 不可用"
        "owner" -> "应用未识别"
        "canceled" -> "已取消"
        "plan" -> "解析失败"
        else -> "失败"
    }
    else -> ""
}

internal fun stateTone(entry: ConnAuditEntry): StateTone = when (entry.state) {
    "answered" -> StateTone.Good
    "reset", "fail" -> if (entry.errKind == "canceled") StateTone.Neutral else StateTone.Bad
    "blocked", "dropped" -> StateTone.Warn
    else -> StateTone.Neutral
}

/** `TCP 443`, `UDP 443`. */
internal fun endpointLabel(entry: ConnAuditEntry): String =
    "${entry.proto.uppercase()} ${entry.port}"

/** The name to show for an owner: its label, or the raw package / `uid:N` when unknown. */
internal fun ownerName(pkg: String, label: String): String = when {
    pkg.isEmpty() -> "未知应用"
    label.isEmpty() -> pkg
    else -> label
}
