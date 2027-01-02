package com.moi.lumine.ui

import com.moi.lumine.model.ConnAuditEntry
import com.moi.lumine.ui.screens.StateTone
import com.moi.lumine.ui.screens.decisionLabel
import com.moi.lumine.ui.screens.egressLabel
import com.moi.lumine.ui.screens.endpointLabel
import com.moi.lumine.ui.screens.ownerName
import com.moi.lumine.ui.screens.stateLabel
import com.moi.lumine.ui.screens.stateTone
import org.junit.Assert.assertEquals
import org.junit.Test

/** The words the connection list shows for a decision, an exit and an outcome. */
class ConnAuditLabelsTest {
    private fun e(
        src: String = "",
        state: String = "ok",
        errKind: String = "",
        rule: String = "",
        proto: String = "tcp",
        port: Int = 443
    ) = ConnAuditEntry(src = src, state = state, errKind = errKind, rule = rule, proto = proto, port = port)

    @Test
    fun decisionNamesTheRuleThatMatched() {
        assertEquals("规则 *.youtube.com", decisionLabel(e(src = "rule", rule = "*.youtube.com")))
        assertEquals("规则", decisionLabel(e(src = "rule")))
        assertEquals("应用路由", decisionLabel(e(src = "app")))
        assertEquals("学习命中", decisionLabel(e(src = "learned")))
        assertEquals("GFW 名单", decisionLabel(e(src = "gfw")))
        assertEquals("局域网", decisionLabel(e(src = "local")))
        assertEquals("拦截 *.ads.example", decisionLabel(e(src = "block", rule = "*.ads.example")))
    }

    @Test
    fun aFlowNothingDecidedIsCalledLeaked() {
        assertEquals("漏网", decisionLabel(e(src = "default")))
        assertEquals("漏网", decisionLabel(e(src = "plain")))
    }

    @Test
    fun egressUsesTheNamesOfTheRoutes() {
        assertEquals("直连", egressLabel("direct"))
        assertEquals("NAT64", egressLabel("nat64"))
        assertEquals("WARP", egressLabel("warp"))
        assertEquals("", egressLabel(""))
    }

    @Test
    fun outcomeIsOneOrTwoWords() {
        assertEquals("连接中", stateLabel(e(state = "pending")))
        assertEquals("已连接", stateLabel(e(state = "ok")))
        assertEquals("活跃", stateLabel(e(state = "ok", proto = "udp")))
        assertEquals("已响应", stateLabel(e(state = "answered")))
        assertEquals("重置", stateLabel(e(state = "reset")))
        assertEquals("超时", stateLabel(e(state = "fail", errKind = "timeout")))
        assertEquals("拒绝", stateLabel(e(state = "fail", errKind = "refused")))
        assertEquals("不可达", stateLabel(e(state = "fail", errKind = "unreach")))
        assertEquals("失败", stateLabel(e(state = "fail", errKind = "other")))
        assertEquals("丢弃", stateLabel(e(state = "dropped")))
    }

    @Test
    fun tonesFlagTheOutcomesThatNeedAttention() {
        assertEquals(StateTone.Good, stateTone(e(state = "answered")))
        assertEquals(StateTone.Bad, stateTone(e(state = "reset")))
        assertEquals(StateTone.Bad, stateTone(e(state = "fail", errKind = "timeout")))
        assertEquals(StateTone.Neutral, stateTone(e(state = "fail", errKind = "canceled")))
        assertEquals(StateTone.Warn, stateTone(e(state = "dropped")))
        assertEquals(StateTone.Neutral, stateTone(e(state = "pending")))
    }

    @Test
    fun endpointAndOwnerReadAtAGlance() {
        assertEquals("UDP 443", endpointLabel(e(proto = "udp", port = 443)))
        assertEquals("TCP 8080", endpointLabel(e(proto = "tcp", port = 8080)))
        assertEquals("Telegram", ownerName("org.telegram.messenger", "Telegram"))
        assertEquals("org.telegram.messenger", ownerName("org.telegram.messenger", ""))
        assertEquals("未知应用", ownerName("", ""))
    }
}
