package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderProgressTest {
    private var time = 0L
    private val timings = SyncTimings()
    private val updates = mutableListOf<Pair<String, String>>()
    private val progress = ReaderProgress(RuntimeEnvironment.getApplication(), timings, 0, { time }) { text, path ->
        updates.add(text to path)
    }

    @Test fun estimatesUseCompletedItemsInThisPassAndResetImmediatelyBetweenPasses() {
        time = 30_000
        progress.begin(Progress(SyncPhase.PATHS, 1, 5000, "first"))
        assertEquals("Checking paths 1 of 5000\nElapsed 00:30" to "first", updates.single())
        time += 900
        progress.begin(Progress(SyncPhase.PATHS, 2, 5000, "second"))
        assertEquals(1, updates.size)
        time += 9100
        progress.begin(Progress(SyncPhase.PATHS, 11, 5000, "next"))
        assertEquals("Checking paths 11 of 5000\nAbout 1 h 24 min left in this step" to "next", updates.last())

        progress.begin(Progress(SyncPhase.FILES, 1, 15, "a", 1024))
        assertEquals("Syncing file 1 of 15\nElapsed 00:40" to "a", updates.last())
        time += 30_000
        progress.begin(Progress(SyncPhase.FILES, 4, 15, "b", 1024))
        assertTrue(updates.last().first.endsWith("About 2 min left in this step"))
        progress.begin(Progress(SyncPhase.MOVES, 1, 3, "c", 1024))
        assertTrue(updates.last().first.startsWith("Moving file 1 of 3\nElapsed"))
        progress.begin(Progress(SyncPhase.CLEANUP, 1, 2, "d"))
        assertTrue(updates.last().first.startsWith("Cleaning up 1 of 2\nElapsed"))
    }

    @Test fun aSlowReplacementSeparatesLocalReadsFromDownloadProgress() {
        timings.verifiedBytes = 4000
        timings.downloadedBytes = 2000
        progress.begin(Progress(SyncPhase.FILES, 1, 1, "new edition", 1000))
        timings.verifiedBytes += 250
        time = 10_000
        progress.refresh()
        assertTrue(updates.last().first.contains("Checking this file · 25%\nUnder 1 min"))
        timings.verifiedBytes += 750
        timings.downloadedBytes += 100
        time = 11_000
        progress.refresh()
        assertTrue(updates.last().first.contains("Downloading this file · 10%\nAbout 2 min"))
    }
}
