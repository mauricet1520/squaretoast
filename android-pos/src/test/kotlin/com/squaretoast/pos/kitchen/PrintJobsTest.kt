package com.squaretoast.pos.kitchen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** K7b (docs/plans/kds-ops.md §10.9): which kitchen tasks the hub prints, and when. Pure: the clock is a number. */
class PrintJobsTest {

    private val t0 = 1_000_000L

    private fun task(id: String, firedAt: Long = t0, version: Long = 1, bumped: Boolean = false,
                     voided: Boolean = false, held: Boolean = false) =
        PrintTask(id, version, firedAt, bumped = bumped, voided = voided, held = held)

    private fun ids(jobs: List<PrintJob>) = jobs.map { it.task.taskId }

    @Test
    fun `OFF never prints`() {
        val jobs = PrintJobs.pending(PrintMode.OFF, emptyList(), t0 + 60_000, listOf(task("a")), InMemoryPrintLedger())
        assertEquals(emptyList<String>(), ids(jobs))
    }

    @Test
    fun `ALWAYS prints a fired task once`() {
        val ledger = InMemoryPrintLedger()
        val live = listOf(t0)
        assertEquals(listOf("a"), ids(PrintJobs.pending(PrintMode.ALWAYS, live, t0, listOf(task("a")), ledger)))
        assertEquals(emptyList<String>(), ids(PrintJobs.pending(PrintMode.ALWAYS, live, t0 + 1_000, listOf(task("a")), ledger)))
    }

    @Test
    fun `bumped, voided and held tasks never print`() {
        val tasks = listOf(task("b", bumped = true), task("v", voided = true), task("h", held = true))
        assertEquals(emptyList<String>(), ids(PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0, tasks, InMemoryPrintLedger())))
        assertEquals(emptyList<String>(), ids(PrintJobs.pending(PrintMode.FALLBACK, emptyList(), t0 + 60_000, tasks, InMemoryPrintLedger())))
    }

    @Test
    fun `FALLBACK prints nothing while a screen is still heard from`() {
        val jobs = PrintJobs.pending(PrintMode.FALLBACK, listOf(t0), t0 + 9_999, listOf(task("a")), InMemoryPrintLedger())
        assertEquals(emptyList<String>(), ids(jobs))
    }

    @Test
    fun `FALLBACK waits for every screen of the station`() {
        val screens = listOf(t0 - 30_000, t0 + 5_000) // one dead, one alive
        val jobs = PrintJobs.pending(PrintMode.FALLBACK, screens, t0 + 10_000, listOf(task("a")), InMemoryPrintLedger())
        assertEquals(emptyList<String>(), ids(jobs))
    }

    @Test
    fun `FALLBACK after two missed heartbeats prints what fired in the gap, not what the screen already showed`() {
        val lastSeen = t0
        val tasks = listOf(
            task("before", firedAt = lastSeen - 60_000),   // was on the screen for a minute
            task("edge", firedAt = lastSeen - 4_000),      // within one heartbeat of the screen going quiet: may not have shown
            task("gap", firedAt = lastSeen + 3_000),
        )
        val jobs = PrintJobs.pending(PrintMode.FALLBACK, listOf(lastSeen), lastSeen + 10_000, tasks, InMemoryPrintLedger())
        assertEquals(listOf("edge", "gap"), ids(jobs))
    }

    @Test
    fun `FALLBACK with no screen at the station prints like ALWAYS`() {
        val jobs = PrintJobs.pending(PrintMode.FALLBACK, emptyList(), t0, listOf(task("a")), InMemoryPrintLedger())
        assertEquals(listOf("a"), ids(jobs))
    }

    @Test
    fun `FALLBACK prints within 5 s of the second missed heartbeat when ticked every second`() {
        val lastSeen = t0
        val ledger = InMemoryPrintLedger()
        var printedAt = -1L
        var now = lastSeen
        while (printedAt < 0 && now < lastSeen + 60_000) {
            now += 1_000
            if (PrintJobs.pending(PrintMode.FALLBACK, listOf(lastSeen), now, listOf(task("a", firedAt = lastSeen + 500)), ledger).isNotEmpty()) {
                printedAt = now
            }
        }
        val missedSecond = lastSeen + 2 * PrintJobs.HEARTBEAT_MS
        assertTrue("printed at $printedAt", printedAt >= missedSecond && printedAt - missedSecond < 5_000)
    }

    @Test
    fun `a recall raises the version and prints again, marked as a recall`() {
        val ledger = InMemoryPrintLedger()
        val first = PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0, listOf(task("a", version = 1)), ledger)
        assertFalse(first.single().recall)
        val again = PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0 + 1_000, listOf(task("a", version = 3)), ledger)
        assertTrue(again.single().recall)
        assertEquals(emptyList<String>(), ids(PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0 + 2_000, listOf(task("a", version = 3)), ledger)))
    }

    @Test
    fun `a print that failed is released and comes back on the next tick`() {
        val ledger = InMemoryPrintLedger()
        val first = PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0, listOf(task("a")), ledger).single()
        PrintJobs.release(first, ledger) // printer offline
        val again = PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0 + 1_000, listOf(task("a")), ledger)
        assertEquals(listOf("a"), ids(again))
        assertFalse(again.single().recall)
    }

    @Test
    fun `a failed recall reprint is still a recall when it comes back`() {
        val ledger = InMemoryPrintLedger()
        PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0, listOf(task("a", version = 1)), ledger)
        val recall = PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0, listOf(task("a", version = 2)), ledger).single()
        PrintJobs.release(recall, ledger)
        assertTrue(PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0 + 1_000, listOf(task("a", version = 2)), ledger).single().recall)
    }

    @Test
    fun `an older version arriving late never reprints`() {
        val ledger = InMemoryPrintLedger()
        PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0, listOf(task("a", version = 4)), ledger)
        assertEquals(emptyList<String>(), ids(PrintJobs.pending(PrintMode.ALWAYS, listOf(t0), t0, listOf(task("a", version = 2)), ledger)))
    }
}
