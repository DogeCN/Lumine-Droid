package com.moi.lumine.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultNetworkTrackerTest {
    @Test fun onlyIdentityChangesAndCurrentLossTriggerReset() {
        val tracker = DefaultNetworkTracker<String>()
        assertTrue(tracker.available("wifi"))
        assertFalse(tracker.available("wifi"))
        assertTrue(tracker.available("cellular"))
        assertFalse(tracker.isCurrent("wifi"))
        assertTrue(tracker.isCurrent("cellular"))
        assertFalse(tracker.lost("wifi"))
        assertTrue(tracker.lost("cellular"))
        assertFalse(tracker.lost("cellular"))
        assertTrue(tracker.available("wifi"))
        tracker.clear()
        assertTrue(tracker.available("wifi"))
    }
}
