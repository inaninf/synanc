package dev.synanc.reader

import android.content.Context
import android.os.SystemClock
import android.text.format.DateUtils
import com.google.gson.JsonObject
import kotlin.math.ceil

// The laptop needs the same estimate, without the current path or any exception text.
internal data class SyncReport(
    val phase: String,
    val elapsedMillis: Long,
    val position: Int = 0,
    val total: Int = 0,
    val remainingMinutes: Long? = null,
    val percent: Int? = null,
    val overallPercent: Int? = null,
) {
    fun header() = JsonObject().apply {
        // Give recovery its own clock and reporting interval, but use v1's one-file step on the wire.
        addProperty("phase", if (phase == "recovery") "files" else phase)
        addProperty("elapsed_ms", elapsedMillis)
        if (total > 0) {
            addProperty("position", position)
            addProperty("total", total)
        }
        remainingMinutes?.let { addProperty("remaining_minutes", it) }
        percent?.let { addProperty("percent", it) }
    }.toString()
}

// Called on the sync worker. Keep file reads and network transfers off the UI thread.
internal class ReaderProgress(
    private val context: Context,
    private val timings: SyncTimings,
    private val started: Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val report: (SyncReport) -> Unit = {},
    private val display: (String, Progress) -> Unit,
) {
    private var active: Progress? = null
    private var phaseStart = started
    private var itemStart = started
    private var lastUpdate = started

    fun begin(item: Progress) {
        val time = now()
        val newPhase = item.phase != active?.phase
        if (newPhase) phaseStart = time
        active = item
        itemStart = time
        if (newPhase || time - lastUpdate >= 1000) show(item, time)
    }

    // The worker checks for cancellation between chunks, even inside a single large file.
    fun refresh() {
        val item = active ?: return
        if (item.size == 0L) return
        val time = now()
        if (time - lastUpdate < 1000) return
        val transfer = timings.transfer() ?: return
        // A quick read can straddle a screen refresh or be waiting for its final EOF.
        if (transfer.elapsedMillis < 1000 || transfer.bytes >= item.size) return
        show(item, time, transfer)
    }

    private fun estimate(item: Progress, transfer: Transfer?): Long? {
        val completed = item.position - 1
        val elapsed = itemStart - phaseStart
        val average = if (completed > 0 && elapsed >= 5000 && (completed >= 3 || item.total <= 3)) {
            elapsed.toDouble() / completed
        } else null

        // Estimate this file from its own speed. Only the later files use the pass average.
        val later = item.total - item.position
        val afterThisFile = if (later == 0) 0.0 else later * (average ?: return null)
        val current = if (transfer != null && transfer.elapsedMillis >= 5000) {
            transfer.elapsedMillis.toDouble() * (item.size - transfer.bytes) / transfer.bytes
        } else average ?: return null
        return ceil((current + afterThisFile) / 60_000).toLong()
    }

    private fun show(item: Progress, time: Long, transfer: Transfer? = null) {
        lastUpdate = time
        val title = when (item.phase) {
            SyncPhase.RECOVERY -> R.string.recovering
            SyncPhase.PATHS -> R.string.checking_paths
            SyncPhase.FILES -> R.string.syncing_files
            SyncPhase.MOVES -> R.string.moving
            SyncPhase.CLEANUP -> R.string.cleaning_up
        }
        val lines = mutableListOf(context.getString(title, item.position, item.total))
        val percent = transfer?.let { (it.bytes.toDouble() * 100 / item.size).toInt() }
        if (transfer != null) {
            val action = if (transfer.downloading) R.string.receiving_file else R.string.verifying_file
            lines.add(context.getString(action, percent))
        }

        val minutes = estimate(item, transfer)
        lines.add(when {
            minutes == null -> context.getString(R.string.elapsed, DateUtils.formatElapsedTime((time - started) / 1000))
            minutes <= 1 -> context.getString(R.string.under_minute)
            minutes < 60 -> context.getString(R.string.minutes_left, minutes)
            else -> context.getString(R.string.hours_left, minutes / 60, minutes % 60)
        })
        display(lines.joinToString("\n"), item)
        report(SyncReport(
            item.phase.name.lowercase(), time - started, item.position, item.total,
            minutes, percent, item.overallPercent,
        ))
    }
}
