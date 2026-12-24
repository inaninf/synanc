package dev.synanc.reader

internal enum class Step { MANIFEST, VERIFY, DOWNLOAD, FILES, INDEX }

internal data class Transfer(val bytes: Long, val elapsedMillis: Long, val downloading: Boolean)

// One worker, one sync. Switch the active clock so a transaction and its
// individual writes cannot both charge the same time to the index.
internal class SyncTimings(private val now: () -> Long = System::nanoTime) {
    private val elapsed = LongArray(Step.entries.size)
    private var active: Step? = null
    private var started = 0L
    private var initialBytes = 0L
    var verifiedBytes = 0L
    var downloadedBytes = 0L

    fun millis(step: Step) = elapsed[step.ordinal] / 1_000_000

    // A replacement can read the old copy, then download the new one at a different speed.
    fun transfer(): Transfer? {
        val bytes = when (active) {
            Step.VERIFY -> verifiedBytes
            Step.DOWNLOAD -> downloadedBytes
            else -> return null
        } - initialBytes
        if (bytes == 0L) return null
        return Transfer(bytes, (now() - started) / 1_000_000, active == Step.DOWNLOAD)
    }

    fun switchTo(step: Step?): Step? {
        val previous = active
        val time = now()
        if (previous != null) elapsed[previous.ordinal] += time - started
        started = time
        if (step == Step.VERIFY) initialBytes = verifiedBytes
        if (step == Step.DOWNLOAD) initialBytes = downloadedBytes
        active = step
        return previous
    }
}

internal inline fun <T> SyncTimings?.measure(step: Step, work: () -> T): T {
    if (this == null) return work()
    val previous = switchTo(step)
    try {
        return work()
    } finally {
        switchTo(previous)
    }
}

internal class TimedRecords(private val records: Records, private val timings: SyncTimings) : Records {
    private inline fun <T> timed(work: () -> T) = timings.measure(Step.INDEX, work)

    override var pending: PendingChange?
        get() = timed { records.pending }
        set(value) = timed { records.pending = value }

    override fun transaction(update: () -> Unit) = timed { records.transaction(update) }
    override fun plannedCreations() = timed { records.plannedCreations() }
    override fun planCreations(paths: Collection<String>) = timed { records.planCreations(paths) }
    override fun clearCreations() = timed { records.clearCreations() }
    override fun entries() = timed { records.entries() }
    override fun invalidate(path: String) = timed { records.invalidate(path) }
    override fun changeSpelling(from: String, to: String) = timed { records.changeSpelling(from, to) }
    override fun restoreInvalidated(book: Book) = timed { records.restoreInvalidated(book) }
    override fun record(book: Book) = timed { records.record(book) }
    override fun forget(path: String) = timed { records.forget(path) }
}
