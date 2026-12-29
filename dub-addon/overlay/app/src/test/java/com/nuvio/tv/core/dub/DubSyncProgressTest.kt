package com.nuvio.tv.core.dub

import org.junit.Assert.assertEquals
import org.junit.Test

class DubSyncProgressTest {

    private fun now() = DubSyncProgress.percent.value

    @Test
    fun percentOnlyGrowsAndOnlyTheNewestRunCounts() {
        val old = DubSyncProgress.start()
        DubSyncProgress.scanned(old, 14, 14)
        assertEquals(30, now())
        DubSyncProgress.windows(old, 4, 5)
        assertEquals(56, now())
        // A window that is read again makes the list longer: the value stays.
        DubSyncProgress.windows(old, 4, 6)
        assertEquals(56, now())

        val new = DubSyncProgress.start()
        DubSyncProgress.finished(old)
        DubSyncProgress.end(old)
        assertEquals(0, now())
        DubSyncProgress.finished(new)
        assertEquals(100, now())
        DubSyncProgress.end(new)
        assertEquals(null, now())
    }
}
