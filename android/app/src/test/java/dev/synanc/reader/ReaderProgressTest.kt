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
    private val timings = SyncTimings { time * 1_000_000 }
    private val updates = mutableListOf<Pair<String, String>>()
    private val reports = mutableListOf<SyncReport>()
    private val progress = ReaderProgress(RuntimeEnvironment.getApplication(), timings, 0, { time }, reports::add) {
        text, item -> updates.add(text to item.path)
    }

    @Test fun theDashboardGetsTheSameEstimateAtTheMeasuredSpeedWithoutPaths() {
        for (secondsPerFile in listOf(1L, 4L)) {
            time = 0
            val samples = mutableListOf<SyncReport>()
            val reader = ReaderProgress(RuntimeEnvironment.getApplication(), timings, 0, { time }, samples::add) {
                text, item -> updates.add(text to item.path)
            }
            for (i in 1..11) {
                time = (i - 1) * secondsPerFile * 1000
                reader.begin(Progress(SyncPhase.FILES, i, 250, "Private shelf/Title $i", 1024, (i - 1) * 100 / 250))
            }
            assertNull(samples.first().remainingMinutes)
            val expectedMinutes = 4L * secondsPerFile
            val last = samples.last()
            assertEquals(expectedMinutes, last.remainingMinutes)
            assertEquals(4, last.overallPercent)
            assertTrue(updates.last().first.endsWith("About $expectedMinutes min left in this step"))
            assertFalse(last.header().contains("Private shelf"))
            assertFalse(last.header().contains("Title"))
        }
    }

    @Test fun estimatesUseCompletedItemsInThisPassAndResetImmediatelyBetweenPasses() {
        time = 30_000
        progress.begin(Progress(SyncPhase.PATHS, 1, 5000, "first", overallPercent = 0))
        assertEquals("Checking paths 1 of 5000\nElapsed 00:30" to "first", updates.single())
        time += 900
        progress.begin(Progress(SyncPhase.PATHS, 2, 5000, "second", overallPercent = 0))
        assertEquals(1, updates.size)
        time += 9100
        progress.begin(Progress(SyncPhase.PATHS, 11, 5000, "next", overallPercent = 0))
        assertEquals("Checking paths 11 of 5000\nAbout 1 h 24 min left in this step" to "next", updates.last())

        progress.begin(Progress(SyncPhase.FILES, 1, 15, "a", 1024, 50))
        assertEquals("Syncing file 1 of 15\nElapsed 00:40" to "a", updates.last())
        time += 30_000
        progress.begin(Progress(SyncPhase.FILES, 4, 15, "b", 1024, 60))
        assertTrue(updates.last().first.endsWith("About 2 min left in this step"))
        progress.begin(Progress(SyncPhase.MOVES, 1, 3, "c", 1024, 80))
        assertTrue(updates.last().first.startsWith("Moving file 1 of 3\nElapsed"))
        progress.begin(Progress(SyncPhase.CLEANUP, 1, 2, "d", overallPercent = 90))
        assertTrue(updates.last().first.startsWith("Cleaning up 1 of 2\nElapsed"))
    }

    @Test fun quickFilesDoNotFlashASecondPercentageAtTheRefreshBoundary() {
        progress.begin(Progress(SyncPhase.FILES, 1, 100, "first", 1024, 0))
        time = 990
        progress.begin(Progress(SyncPhase.FILES, 2, 100, "second", 1024, 1))
        timings.switchTo(Step.VERIFY)
        timings.verifiedBytes = 512
        time = 1000
        progress.refresh()
        timings.verifiedBytes = 1024
        time = 2100
        progress.refresh()
        timings.switchTo(Step.FILES)
        progress.begin(Progress(SyncPhase.FILES, 3, 100, "third", 1024, 2))
        assertEquals(listOf("first", "third"), updates.map { it.second })
        assertTrue(reports.all { it.percent == null })
        assertEquals(2, reports.last().overallPercent)
    }

    @Test fun aSlowReplacementSeparatesLocalReadsFromDownloadProgress() {
        timings.verifiedBytes = 4000
        timings.downloadedBytes = 2000
        progress.begin(Progress(SyncPhase.FILES, 1, 1, "new edition", 1000, 50))
        timings.switchTo(Step.VERIFY)
        timings.verifiedBytes += 250
        time = 10_000
        progress.refresh()
        assertTrue(updates.last().first.contains("Checking this file · 25%\nUnder 1 min"))
        timings.verifiedBytes += 750
        timings.switchTo(Step.DOWNLOAD)
        timings.downloadedBytes += 100
        time = 11_000
        progress.refresh()
        assertTrue(updates.last().first.contains("Downloading this file · 10%\nElapsed"))
        time = 16_000
        progress.refresh()
        assertTrue(updates.last().first.contains("Downloading this file · 10%\nUnder 1 min"))
        assertEquals(listOf(null, 25, 10, 10), reports.map { it.percent })
        assertEquals(setOf(50), reports.map { it.overallPercent }.toSet())
    }

    @Test fun theFinalLargeBookUsesItsOwnRateAfterManySmallBooks() {
        progress.begin(Progress(SyncPhase.FILES, 1, 100, "small", 5, 0))
        time = 10_000
        progress.begin(Progress(SyncPhase.FILES, 100, 100, "large", 100_000_000, 99))
        timings.switchTo(Step.DOWNLOAD)
        timings.downloadedBytes += 10_000_000
        time += 60_000
        progress.refresh()
        assertTrue(updates.last().first.endsWith("About 9 min left in this step"))
    }
}
