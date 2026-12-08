package com.cognitive3d.android

import org.junit.Assert.assertEquals
import org.junit.Test

/** Items are their own size in bytes, so the size rule reads directly off the numbers. */
class StillBatcherTest {
    private fun batcher(maxAgeMs: Long = 10_000, maxBytes: Long = 100, maxCount: Int = 100) =
        StillBatcher<Long>(maxAgeMs, maxBytes, maxCount) { it }

    private val none = emptyList<List<Long>>()
    private val nothingDue = emptyMap<String, List<Long>>()

    @Test
    fun holdsStillsUntilTheirTimeIsUp() {
        val b = batcher()
        assertEquals(none, b.add("main", 10, 0))
        assertEquals(none, b.add("main", 20, 9_000))
        assertEquals(nothingDue, b.takeDue(9_999))
        // Timed from the first still, not the last
        assertEquals(mapOf("main" to listOf(10L, 20L)), b.takeDue(10_000))
        assertEquals(nothingDue, b.takeDue(20_000))
    }

    @Test
    fun stillThatWouldNotFitSendsTheBatchSoFar() {
        val b = batcher(maxBytes = 100)
        b.add("main", 40, 0)
        b.add("main", 40, 0)
        // 80 + 30 > 100: the two waiting go out, the new one starts the next batch
        assertEquals(listOf(listOf(40L, 40L)), b.add("main", 30, 1_000))
        assertEquals(mapOf("main" to listOf(30L)), b.takeAll())
    }

    @Test
    fun newBatchIsTimedFromItsOwnFirstStill() {
        val b = batcher(maxBytes = 100)
        b.add("main", 60, 0)
        b.add("main", 60, 5_000) // releases the first, starts a new batch at 5 s
        assertEquals(nothingDue, b.takeDue(14_999))
        assertEquals(mapOf("main" to listOf(60L)), b.takeDue(15_000))
    }

    @Test
    fun batchThatReachesTheBudgetExactlyGoesAtOnce() {
        val b = batcher(maxBytes = 100)
        b.add("main", 60, 0)
        assertEquals(listOf(listOf(60L, 40L)), b.add("main", 40, 0))
        assertEquals(nothingDue, b.takeAll())
    }

    @Test
    fun countCapStillApplies() {
        val b = batcher(maxBytes = 1_000_000, maxCount = 3)
        b.add("main", 1, 0)
        b.add("main", 1, 0)
        assertEquals(listOf(listOf(1L, 1L, 1L)), b.add("main", 1, 0))
    }

    @Test
    fun camerasAreBatchedSeparately() {
        val b = batcher(maxBytes = 100)
        b.add("main", 60, 0)
        b.add("thermal", 60, 0)
        assertEquals(listOf(listOf(60L)), b.add("main", 60, 0))
        assertEquals(mapOf("main" to listOf(60L), "thermal" to listOf(60L)), b.takeAll())
    }

    @Test
    fun takeAllDrainsEverything() {
        val b = batcher()
        b.add("main", 1, 0)
        b.add("thermal", 2, 0)
        assertEquals(mapOf("main" to listOf(1L), "thermal" to listOf(2L)), b.takeAll())
        assertEquals(nothingDue, b.takeAll())
    }

    @Test
    fun zeroSecondsSendsEachStillAtOnce() {
        val b = batcher(maxAgeMs = 0)
        assertEquals(listOf(listOf(1L)), b.add("main", 1, 0))
        assertEquals(nothingDue, b.takeAll())
    }

    @Test
    fun realLimitsFitThreeFullSizeStills() {
        // Three stills at the 12,451,840-byte limit fit in one 48 MiB payload; a fourth starts the next
        val b = StillBatcher<Long>(
            10_000, CameraStillPayloads.PAYLOAD_BUDGET_BYTES, CameraStillPayloads.MAX_STILLS_PER_PAYLOAD,
        ) { it + 64 * 1024 }
        val full = CameraStillPayloads.MAX_IMAGE_BYTES.toLong()
        repeat(3) { assertEquals(none, b.add("main", full, 0)) }
        assertEquals(3, b.add("main", full, 0).single().size)
    }
}
