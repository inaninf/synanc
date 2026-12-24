package dev.synanc.reader

import android.content.Context
import android.os.SystemClock
import android.text.format.DateUtils
import kotlin.math.ceil

// Called on the sync worker. Keep file reads and network transfers off the UI thread.
internal class ReaderProgress(
    private val context: Context,
    private val timings: SyncTimings,
    private val started: Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val display: (String, String) -> Unit,
) {
    private var active: Progress? = null
    private var phaseStart = started
    private var lastUpdate = started
    private var verifiedBefore = 0L
    private var downloadedBefore = 0L

    fun begin(item: Progress) {
        val time = now()
        val newPhase = item.phase != active?.phase
        if (newPhase) phaseStart = time
        active = item
        verifiedBefore = timings.verifiedBytes
        downloadedBefore = timings.downloadedBytes
        if (newPhase || time - lastUpdate >= 1000) show(item, time)
    }

    // The worker checks for cancellation between chunks, even inside a single large file.
    fun refresh() {
        val item = active ?: return
        if (item.size == 0L) return
        if (timings.verifiedBytes == verifiedBefore && timings.downloadedBytes == downloadedBefore) return
        val time = now()
        if (time - lastUpdate >= 1000) show(item, time)
    }

    private fun show(item: Progress, time: Long) {
        lastUpdate = time
        val title = when (item.phase) {
            SyncPhase.PATHS -> R.string.checking_paths
            SyncPhase.FILES -> R.string.syncing_files
            SyncPhase.MOVES -> R.string.moving
            SyncPhase.CLEANUP -> R.string.cleaning_up
        }
        val lines = mutableListOf(context.getString(title, item.position, item.total))
        val received = timings.downloadedBytes - downloadedBefore
        val bytes = if (received > 0) received else timings.verifiedBytes - verifiedBefore
        val fraction = if (item.size > 0) (bytes.toDouble() / item.size).coerceIn(0.0, 1.0) else 0.0
        if (fraction > 0) {
            val action = if (received > 0) R.string.receiving_file else R.string.verifying_file
            lines.add(context.getString(action, (fraction * 100).toInt()))
        }

        // Work per path varies widely. Estimate only this pass, once it has a useful sample.
        val elapsed = time - phaseStart
        val done = item.position - 1 + fraction
        if (elapsed >= 5000 && (done >= 3 || item.total == 1 && done > 0)) {
            val remaining = elapsed * (item.total - done) / done
            val minutes = ceil(remaining / 60_000).toLong()
            lines.add(when {
                minutes <= 1 -> context.getString(R.string.under_minute)
                minutes < 60 -> context.getString(R.string.minutes_left, minutes)
                else -> context.getString(R.string.hours_left, minutes / 60, minutes % 60)
            })
        } else {
            lines.add(context.getString(R.string.elapsed, DateUtils.formatElapsedTime((time - started) / 1000)))
        }
        display(lines.joinToString("\n"), item.path)
    }
}
