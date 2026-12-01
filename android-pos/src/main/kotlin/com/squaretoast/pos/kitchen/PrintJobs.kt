package com.squaretoast.pos.kitchen

/*
 * K7b (docs/plans/kds-ops.md §10.9): which kitchen tasks the hub prints, and when. Pure: the clock is a number and
 * the ledger is an interface, so a fake clock tests timing and a Room table (after K2b) keeps it across restarts.
 */

/** Per printer: print every fire, print only when the station's screens are down, or never. */
enum class PrintMode { ALWAYS, FALLBACK, OFF }

/**
 * A station task as the hub sees it. [version] is the print version: 1 when first fired, and one more for each recall
 * (the hub's recall count + 1), so ordinary moves such as starting to cook never reprint.
 */
data class PrintTask(
    val taskId: String,
    val version: Long,
    val firedAtMs: Long,
    val bumped: Boolean = false,
    val voided: Boolean = false,
    val held: Boolean = false,
)

/** [previous] is what the ledger held before this job claimed the task, so a failed print can be released. */
data class PrintJob(val task: PrintTask, val recall: Boolean, val previous: Long? = null)

/** The newest version of each task already printed. */
interface PrintLedger {
    fun lastPrinted(taskId: String): Long?
    fun record(taskId: String, version: Long)
    fun forget(taskId: String)
}

class InMemoryPrintLedger : PrintLedger {
    private val printed = HashMap<String, Long>()
    override fun lastPrinted(taskId: String): Long? = printed[taskId]
    override fun record(taskId: String, version: Long) {
        printed[taskId] = version
    }
    override fun forget(taskId: String) {
        printed.remove(taskId)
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
            jobs += PrintJob(t, recall = before != null, previous = before)
        }
        return jobs
    }

    /** The job's print failed (printer offline): undo its claim so the next tick tries it again. */
    fun release(job: PrintJob, ledger: PrintLedger) {
        if (ledger.lastPrinted(job.task.taskId) != job.task.version) return // a newer claim won meanwhile
        val previous = job.previous
        if (previous == null) ledger.forget(job.task.taskId) else ledger.record(job.task.taskId, previous)
    }
}
