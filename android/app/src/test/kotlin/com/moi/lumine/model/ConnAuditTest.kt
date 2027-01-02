package com.moi.lumine.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Kotlin side of the connection audit: parsing, merging, filtering, searching. */
class ConnAuditTest {
    private fun entry(
        id: Long,
        rev: Long = id,
        host: String = "example.com",
        app: String = "",
        src: String = "rule",
        state: String = "ok",
        leak: Boolean = false,
        port: Int = 443,
        rule: String = "",
        egress: String = "direct"
    ) = ConnAuditEntry(
        id = id, rev = rev, host = host, app = app, src = src, state = state,
        leak = leak, port = port, rule = rule, egress = egress, proto = "tcp"
    )

    @Test
    fun parsesTheGoPayload() {
        val json = """
            {"rev":12,"first":3,"entries":[
              {"id":7,"rev":12,"ts":1700000000000,"proto":"tcp","app":"org.telegram.messenger",
               "host":"api.telegram.org","port":443,"src":"rule","rule":"*.telegram.org",
               "mode":"warp","egress":"warp","target":"104.16.1.1","state":"reset",
               "err":"read: connection reset by peer","errk":"reset","leak":false,"drops":0,"future":"ignored"}
            ]}
        """.trimIndent()
        val snapshot = parseConnAudit(json)
        assertNotNull(snapshot)
        snapshot!!
        assertEquals(12L, snapshot.rev)
        assertEquals(3L, snapshot.first)
        val e = snapshot.entries.single()
        assertEquals(7L, e.id)
        assertEquals("org.telegram.messenger", e.app)
        assertEquals("*.telegram.org", e.rule)
        assertEquals("reset", e.errKind)
        assertEquals("warp", e.egress)
        assertEquals(1700000000000L, e.ts)
    }

    @Test
    fun missingFieldsFallBackToDefaults() {
        val snapshot = parseConnAudit("""{"rev":1,"entries":[{"id":1,"host":"a.test"}]}""")!!
        assertEquals(1L, snapshot.first)
        val e = snapshot.entries.single()
        assertEquals("", e.app)
        assertEquals(0, e.port)
        assertFalse(e.leak)
        assertEquals("", e.errKind)
    }

    @Test
    fun anEmptyAuditParses() {
        val snapshot = parseConnAudit("""{"rev":0,"first":1,"entries":[]}""")!!
        assertTrue(snapshot.entries.isEmpty())
    }

    @Test
    fun malformedJsonIsRejectedNotThrown() {
        assertNull(parseConnAudit(""))
        assertNull(parseConnAudit("not json"))
        assertNull(parseConnAudit("""{"rev":"x"}"""))
    }

    @Test
    fun mergeKeepsNewestFirstAndReplacesChangedEntriesById() {
        val first = ConnAuditState().merge(
            ConnAuditSnapshot(rev = 2, first = 1, entries = listOf(entry(1, state = "pending"), entry(2)))
        )
        assertEquals(listOf(2L, 1L), first.entries.map { it.id })
        assertEquals("pending", first.entries.last().state)

        // Entry 1 finishes and entry 3 arrives.
        val next = first.merge(
            ConnAuditSnapshot(rev = 4, first = 1, entries = listOf(entry(1, rev = 3, state = "answered"), entry(3, rev = 4)))
        )
        assertEquals(4L, next.rev)
        assertEquals(listOf(3L, 2L, 1L), next.entries.map { it.id })
        assertEquals("answered", next.entries.first { it.id == 1L }.state)
    }

    @Test
    fun mergeDropsEntriesTheGoRingNoLongerHolds() {
        val held = ConnAuditState(rev = 5, entries = listOf(entry(3), entry(2), entry(1)))
        val next = held.merge(ConnAuditSnapshot(rev = 6, first = 3, entries = emptyList()))
        assertEquals(listOf(3L), next.entries.map { it.id })
    }

    @Test
    fun aClearEmptiesThePageOnTheNextPoll() {
        val held = ConnAuditState(rev = 9, entries = listOf(entry(8), entry(7)))
        // The Go side bumps the revision and raises `first` past every old id.
        val next = held.merge(ConnAuditSnapshot(rev = 10, first = 9, entries = emptyList()))
        assertTrue(next.entries.isEmpty())
        assertEquals(10L, next.rev)
    }

    @Test
    fun aSnapshotFromAnOlderRevisionReplacesTheCopy() {
        val held = ConnAuditState(rev = 50, entries = listOf(entry(40), entry(39)))
        val next = held.merge(ConnAuditSnapshot(rev = 3, first = 1, entries = listOf(entry(1, rev = 3))))
        assertEquals(listOf(1L), next.entries.map { it.id })
        assertEquals(3L, next.rev)
    }

    @Test
    fun mergeKeepsOnlyTheNewestWhenOverTheCap() {
        val many = (1L..10L).map { entry(it) }
        val next = ConnAuditState().merge(ConnAuditSnapshot(rev = 10, first = 1, entries = many), cap = 4)
        assertEquals(listOf(10L, 9L, 8L, 7L), next.entries.map { it.id })
    }

    @Test
    fun filtersSeparateLeaksFailuresRulesAndLearnedHits() {
        val rule = entry(1, src = "rule")
        val app = entry(2, src = "app")
        val gfw = entry(3, src = "gfw")
        val block = entry(4, src = "block", state = "blocked")
        val learned = entry(5, src = "learned")
        val leak = entry(6, src = "default", leak = true)
        val reset = entry(7, src = "rule", state = "reset")
        val fail = entry(8, src = "default", state = "fail", leak = true)
        val local = entry(9, src = "local")
        val all = listOf(rule, app, gfw, block, learned, leak, reset, fail, local)

        assertEquals(all.size, all.filter { ConnFilter.All.matches(it) }.size)
        assertEquals(listOf(6L, 8L), all.filter { ConnFilter.Leak.matches(it) }.map { it.id })
        assertEquals(listOf(7L, 8L), all.filter { ConnFilter.Failed.matches(it) }.map { it.id })
        assertEquals(listOf(1L, 2L, 3L, 4L, 7L), all.filter { ConnFilter.Rule.matches(it) }.map { it.id })
        assertEquals(listOf(5L), all.filter { ConnFilter.Learned.matches(it) }.map { it.id })
    }

    @Test
    fun aBlockedOrDroppedFlowIsNotAFailure() {
        assertFalse(ConnFilter.Failed.matches(entry(1, state = "blocked")))
        assertFalse(ConnFilter.Failed.matches(entry(2, state = "dropped")))
        assertFalse(ConnFilter.Failed.matches(entry(3, state = "pending")))
    }

    @Test
    fun chipCountsAreTakenInOnePass() {
        val counts = listOf(
            entry(1, src = "rule"),
            entry(2, src = "default", leak = true),
            entry(3, src = "learned", state = "reset")
        ).countByFilter()
        assertEquals(3, counts[ConnFilter.All])
        assertEquals(1, counts[ConnFilter.Leak])
        assertEquals(1, counts[ConnFilter.Failed])
        assertEquals(1, counts[ConnFilter.Rule])
        assertEquals(1, counts[ConnFilter.Learned])
    }

    @Test
    fun chipOrderFollowsTheSpec() {
        assertEquals(
            listOf(ConnFilter.All, ConnFilter.Leak, ConnFilter.Failed, ConnFilter.Rule, ConnFilter.Learned),
            ConnFilter.entries.toList()
        )
    }

    @Test
    fun searchMatchesHostAppLabelRuleEgressAndPort() {
        val e = entry(
            1, host = "api.telegram.org", app = "org.telegram.messenger",
            rule = "*.telegram.org", egress = "warp", port = 8443
        )
        assertTrue(e.matchesQuery("", ""))
        assertTrue(e.matchesQuery("  ", ""))
        assertTrue(e.matchesQuery("TELEGRAM", ""))
        assertTrue(e.matchesQuery("messenger", ""))
        assertTrue(e.matchesQuery("纸飞机", "纸飞机"))
        assertTrue(e.matchesQuery("*.telegram", ""))
        assertTrue(e.matchesQuery("warp", ""))
        assertTrue(e.matchesQuery("8443", ""))
        assertFalse(e.matchesQuery("844", ""))
        assertFalse(e.matchesQuery("youtube", ""))
    }
}
