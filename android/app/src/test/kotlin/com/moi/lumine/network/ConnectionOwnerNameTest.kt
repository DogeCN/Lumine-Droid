package com.moi.lumine.network

import org.junit.Assert.assertEquals
import org.junit.Test

/** The one name the connection audit shows for a uid. */
class ConnectionOwnerNameTest {
    @Test
    fun aSinglePackageIsItsOwnName() {
        assertEquals("org.telegram.messenger", ownerLabelForUid(10213, listOf("org.telegram.messenger")))
    }

    @Test
    fun aSharedUidReportsTheSamePackageWhateverTheOrder() {
        val one = ownerLabelForUid(10100, listOf("com.b.app", "com.a.app"))
        val two = ownerLabelForUid(10100, listOf("com.a.app", "com.b.app"))
        assertEquals("com.a.app", one)
        assertEquals(one, two)
    }

    @Test
    fun aUidWithoutPackagesIsNamedByItsNumber() {
        assertEquals("uid:1000", ownerLabelForUid(1000, emptyList()))
    }
}
