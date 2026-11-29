package com.nuvio.tv.core.dub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests of what is read where ([DubSyncPlan]) and of the speed helpers ([DubSpeed]). */
class DubSyncPlanTest {

    private val hour = 3_600_000L

    @Test
    fun longFilmGetsAllWindowsAndTheEndsComeFirst() {
        val d = 2 * hour
        val starts = DubSyncPlan.windowStarts(d)
        assertEquals(DubSyncPlan.MAX_WINDOWS, starts.size)
        assertEquals(starts.size, starts.toSet().size)
        assertTrue(starts.all { it >= DubSyncPlan.MIN_START_MS && it + DubSyncPlan.WINDOW_MS <= d - DubSyncPlan.END_MARGIN_MS })
        // Earliest and latest window first: a speed difference shows up early.
        assertEquals(starts.minOf { it }, starts[0])
        assertEquals(starts.maxOf { it }, starts[1])
    }

    @Test
    fun shortFilmGetsFewerWindowsThatDoNotOverlap() {
        val starts = DubSyncPlan.windowStarts(DubSyncPlan.MIN_DURATION_MS).sorted()
        assertTrue("windows ${starts.size}", starts.size in DubSyncAnalyzer.MIN_WINDOWS until DubSyncPlan.MAX_WINDOWS)
        for (i in 1 until starts.size) assertTrue(starts[i] - starts[i - 1] >= DubSyncPlan.WINDOW_MS - 1)
    }

    @Test
    fun spreadOrderStartsAtTheEndsAndFillsTheGaps() {
        assertEquals(listOf(0, 4, 2, 1, 3), DubSyncPlan.spreadOrder(listOf(0, 1, 2, 3, 4)))
        assertEquals(listOf(7), DubSyncPlan.spreadOrder(listOf(7)))
    }

    @Test
    fun earlyStopNeedsEnoughStableWindowsSpreadOverTheFilm() {
        val stop = DubSyncPlan.EarlyStop()
        // Too few windows, not spread over the film: never.
        assertFalse(stop.accept(100, DubSyncPlan.EARLY_MIN_WINDOWS - 1, true))
        assertFalse(stop.accept(100, DubSyncPlan.EARLY_MIN_WINDOWS, false))
        // Three in a row within the tolerance.
        assertFalse(stop.accept(100, 6, true))
        assertFalse(stop.accept(120, 7, true))
        assertTrue(stop.accept(110, 8, true))
        // A different result in between starts over.
        val other = DubSyncPlan.EarlyStop()
        assertFalse(other.accept(100, 6, true))
        assertFalse(other.accept(900, 7, true))
        assertFalse(other.accept(100, 8, true))
        // Not an Ok at all: the history is cleared.
        val broken = DubSyncPlan.EarlyStop()
        assertFalse(broken.accept(100, 6, true))
        assertFalse(broken.accept(null, 7, true))
        assertFalse(broken.accept(100, 8, true))
        assertFalse(broken.accept(100, 9, true))
        assertTrue(broken.accept(100, 10, true))
    }

    @Test
    fun coverageNeedsBothEndsOfTheFilm() {
        assertTrue(DubSyncPlan.covers(listOf(10L, 90L), 100L))
        assertFalse(DubSyncPlan.covers(listOf(10L, 50L), 100L))
        assertFalse(DubSyncPlan.covers(listOf(50L, 90L), 100L))
        assertFalse(DubSyncPlan.covers(emptyList(), 100L))
    }

    @Test
    fun blocksAreSpreadEvenlyAndOnlyOnLongFilms() {
        val d = 2 * hour
        val starts = DubSyncPlan.blockStarts(d)
        assertEquals(DubSyncPlan.BLOCK_COUNT, starts.size)
        assertTrue(starts.zipWithNext().all { (a, b) -> b - a >= DubSyncPlan.BLOCK_MS })
        assertTrue(starts.last() + DubSyncPlan.BLOCK_MS <= d - 60_000L)

        assertTrue(DubSyncPlan.useBlocks(2 * hour))
        assertFalse(DubSyncPlan.useBlocks(DubSyncPlan.BLOCK_MIN_VIDEO_MS - 1))
        // A 40 min film: fewer blocks, never fewer than two.
        val shorter = DubSyncPlan.blockStarts(40 * 60_000L)
        assertTrue("blocks ${shorter.size}", shorter.size in 2 until DubSyncPlan.BLOCK_COUNT)
    }

    @Test
    fun failedBlocksAreRetriedElsewhereInTheSameSlice() {
        val d = 2 * hour
        val primary = DubSyncPlan.blockStarts(d)[3]
        assertEquals(primary, DubSyncPlan.blockAltStart(primary, 0, d))
        assertEquals(primary + DubSyncPlan.BLOCK_MS, DubSyncPlan.blockAltStart(primary, 1, d))
        assertEquals(primary - DubSyncPlan.BLOCK_MS, DubSyncPlan.blockAltStart(primary, 2, d))
        // No retry position past the end of the film.
        assertEquals(null, DubSyncPlan.blockAltStart(d - 100_000L, 1, d))
    }

    // ---- speed helpers ----

    @Test
    fun measuredRatioSnapsToTheNominalOne() {
        val nominal = 23.976 / 25.0
        val (r, name) = DubSpeed.snapRatio(nominal + 0.0002)
        assertEquals(nominal, r, 1e-12)
        assertTrue(name != null)
        val (kept, none) = DubSpeed.snapRatio(0.9575)
        assertEquals(0.9575, kept, 0.0)
        assertEquals(null, none)
    }

    @Test
    fun refinementSnapsAndNeverRepeatsTheSameRatio() {
        val current = 23.976 / 25.0
        // A slope that only reaches the other nominal pair (24/25) is snapped to exactly that pair.
        val other = 24.0 / 25.0
        val slope = other / current - 1.0
        assertEquals(other, DubSpeed.refinedSnapped(current, slope)!!, 1e-12)
        // Noise-level and implausibly large slopes give nothing.
        assertEquals(null, DubSpeed.refinedSnapped(current, 0.00005))
        assertEquals(null, DubSpeed.refinedSnapped(current, 0.01))
        // A slope that snaps back to the current ratio is no change.
        assertEquals(null, DubSpeed.refinedSnapped(current, 0.00025))
    }

    @Test
    fun trialRatiosPutTheLikelyDirectionFirst() {
        val shorter = DubSpeed.trialRatios(dubShorter = true)
        assertTrue(shorter.take(2).all { it < 1.0 })
        val longer = DubSpeed.trialRatios(dubShorter = false)
        assertTrue(longer.take(2).all { it > 1.0 })
        assertEquals(4, shorter.size)
    }

    @Test
    fun onlyNominalRatiosAreKnown() {
        assertTrue(DubSpeed.isKnownRatio(23.976 / 25.0))
        assertFalse(DubSpeed.isKnownRatio(0.9575))
        assertTrue(DubSpeed.lengthsDiffer(dubMs = 5_000_000L, videoMs = 5_200_000L))
        assertFalse(DubSpeed.lengthsDiffer(dubMs = 5_000_000L, videoMs = 5_005_000L))
    }
}
