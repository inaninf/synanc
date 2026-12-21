package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class SyncTimingsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun nestedFailureChargesElapsedTimeExactlyOnce() {
        var ms = 0L
        val timings = SyncTimings { ms * 1_000_000 }
        timings.measure(Step.FILES) {
            ms += 3
            assertThrows(IOException::class.java) {
                timings.measure(Step.INDEX) {
                    ms += 7
                    timings.measure(Step.INDEX) { ms += 4 }
                    throw IOException("failed commit")
                }
            }
            ms += 2
        }
        ms += 10
        timings.measure(Step.MANIFEST) { ms += 8 }
        assertEquals(5L, timings.millis(Step.FILES))
        assertEquals(11L, timings.millis(Step.INDEX))
        assertEquals(8L, timings.millis(Step.MANIFEST))
    }

    @Test fun countActualReadsAcrossAdoptionWarmSyncAndStoppedDownload() {
        val root = temp.root.toPath()
        val stage = Files.createDirectory(root.resolve(".stage"))
        val records = MemoryRecords()
        val file = book("existing.epub", "old".toByteArray())
        val added = book("added.epub", "whole".toByteArray())
        root.resolve(file.path).toFile().writeText("old")
        var ticks = 0L
        fun run(books: List<Book>, download: (Book) -> InputStream): SyncTimings {
            val timings = SyncTimings { ++ticks * 1_000_000 }
            val destination = Destination(root, stage, records, timings)
            destination.synchronize(Manifest("lib", books, emptySet()), false, download, {}, {})
            return timings
        }

        val first = run(listOf(file)) { error("unexpected transfer") }
        assertEquals(file.size, first.verifiedBytes)
        assertEquals(0L, first.downloadedBytes)
        assertTrue(first.millis(Step.VERIFY) > 0)
        assertTrue(first.millis(Step.INDEX) > 0)
        assertTrue(first.millis(Step.FILES) > 0)

        val warm = run(listOf(file)) { error("unexpected transfer") }
        assertEquals(0L, warm.verifiedBytes)
        assertEquals(0L, warm.downloadedBytes)

        val stopped = SyncTimings { ++ticks * 1_000_000 }
        val books = listOf(file, added)
        assertThrows(IllegalStateException::class.java) {
            Destination(root, stage, records, stopped).synchronize(
                Manifest("lib", books, emptySet()), false, { "wh".byteInputStream() }, {}, {},
            )
        }
        assertEquals(2L, stopped.downloadedBytes)
        assertTrue(stopped.millis(Step.DOWNLOAD) > 0)

        val retry = run(books) { "whole".byteInputStream() }
        assertEquals(0L, retry.verifiedBytes)
        assertEquals(added.size, retry.downloadedBytes)
        assertEquals("whole", root.resolve(added.path).toFile().readText())
    }
}
