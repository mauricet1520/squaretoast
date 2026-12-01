package com.squaretoast.pos.kitchen

/*
 * K7b (docs/plans/kds-ops.md §10.9): which kitchen tasks the hub prints, and when. Pure: the clock is a number and
 * the ledger is an interface, so a fake clock tests timing and a Room table (after K2b) keeps it across restarts.
 */

/** Per printer: print every fire, print only when the station's screens are down, or never. */
enum class PrintMode { ALWAYS, FALLBACK, OFF }

/** A station task as the hub sees it. [version] rises on every change; a recall raises it too. */
data class PrintTask(
    val taskId: String,
    val version: Long,
    val firedAtMs: Long,
    val bumped: Boolean = false,
    val voided: Boolean = false,
    val held: Boolean = false,
)

data class PrintJob(val task: PrintTask, val recall: Boolean)

/** The newest version of each task already printed. */
interface PrintLedger {
    fun lastPrinted(taskId: String): Long?
    fun record(taskId: String, version: Long)
}

class InMemoryPrintLedger : PrintLedger {
    private val printed = HashMap<String, Long>()
    override fun lastPrinted(taskId: String): Long? = printed[taskId]
    override fun record(taskId: String, version: Long) {
        printed[taskId] = version
    }
}

object PrintJobs {
    /** KDS screens heartbeat every 5 s; two missed (10 s of silence) means the station is down. */
    const val HEARTBEAT_MS = 5_000L
    private const val DOWN_AFTER_MS = 2 * HEARTBEAT_MS

    /**
     * Tasks to print now, each claimed in [ledger] so it never prints twice. [screensLastSeenMs] is when each of the
     * station's screens was last heard from; a station with none is down. When FALLBACK finds the station down it
     * back-prints what fired since one heartbeat before the last screen went quiet (that may never have shown).
     */
    fun pending(mode: PrintMode, screensLastSeenMs: Collection<Long>, nowMs: Long, tasks: List<PrintTask>,
                ledger: PrintLedger): List<PrintJob> {
        val since = when (mode) {
            PrintMode.OFF -> return emptyList()
            PrintMode.ALWAYS -> Long.MIN_VALUE
            PrintMode.FALLBACK -> {
                val lastSeen = screensLastSeenMs.maxOrNull()
                when {
                    lastSeen == null -> Long.MIN_VALUE
                    nowMs - lastSeen < DOWN_AFTER_MS -> return emptyList()
                    else -> lastSeen - HEARTBEAT_MS
                }
            }
        }
        val jobs = ArrayList<PrintJob>()
        for (t in tasks) {
            if (t.bumped || t.voided || t.held || t.firedAtMs < since) continue
            val before = ledger.lastPrinted(t.taskId)
            if (before != null && t.version <= before) continue
            ledger.record(t.taskId, t.version)
            jobs += PrintJob(t, recall = before != null)
        }
        return jobs
    }
}
