package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal class MemoryRecords : Records {
    private val files = HashMap<String, String>()
    override fun entries(): Map<String, String> = files.toMap()
    override fun invalidate(path: String) { files[path] = "" }
    override fun record(book: Book) { files[book.path] = book.sha256 }
    override fun forget(path: String) { files.remove(path) }
}

internal fun book(path: String, data: ByteArray) =
    Book(path, data.size.toLong(), hex(MessageDigest.getInstance("SHA-256").digest(data)))

class SyncTest {
    @get:Rule val temp = TemporaryFolder()
    private val records = MemoryRecords()
    private val root: Path by lazy { temp.newFolder("Books").toPath() }
    private val stage: Path by lazy { Files.createTempDirectory(root, ".synanc-") }
    private val destination by lazy { Destination(root, stage, records) }

    @Test fun adoptionReplacementRemovalAndIgnore() {
        val old = book("Shelf/book.epub", "old".toByteArray())
        val changed = book(old.path, "replacement".toByteArray())
        val note = book("note.pdf", "note".toByteArray())
        Files.createDirectory(root.resolve("Shelf"))
        root.resolve(old.path).toFile().writeText("old")
        root.resolve(note.path).toFile().writeText("note")
        root.resolve("reader.sdr").toFile().writeText("annotations")
        fun run(books: List<Book>, ignored: Set<String> = emptySet()): Counts =
            destination.synchronize(Manifest("lib", books, ignored), false, {
                check(it == changed)
                "replacement".byteInputStream()
            }, {}, {})

        assertEquals(2, run(listOf(old, note)).adopted)
        assertEquals(Counts(), run(listOf(old, note)))
        assertEquals(1, run(listOf(changed), setOf(note.path)).downloaded)
        assertEquals("replacement", root.resolve(old.path).toFile().readText())
        assertEquals(1, run(emptyList()).removed)
        assertFalse(Files.exists(root.resolve(old.path)))
        assertEquals("note", root.resolve(note.path).toFile().readText())
        assertEquals("annotations", root.resolve("reader.sdr").toFile().readText())
    }

    @Test fun interruptedOrCorruptCopyPreservesPreviousFilesAndCanRetry() {
        val old = book("old.epub", "old".toByteArray())
        val removed = book("removed.pdf", "obsolete".toByteArray())
        root.resolve(old.path).toFile().writeText("old")
        root.resolve(removed.path).toFile().writeText("obsolete")
        records.record(old)
        records.record(removed)
        val next = book(old.path, "new!".toByteArray())
        val manifest = Manifest("lib", listOf(next), emptySet())
        assertThrows(IOException::class.java) {
            destination.synchronize(manifest, false, { throw IOException("disconnected") }, {}, {})
        }
        assertThrows(IllegalStateException::class.java) {
            destination.synchronize(manifest, false, { "junk".byteInputStream() }, {}, {})
        }
        assertEquals("old", root.resolve(old.path).toFile().readText())
        assertTrue(Files.exists(root.resolve(removed.path)))
        assertEquals(old.sha256, records.entries()[old.path])
        assertFalse(Files.exists(stage.resolve("partial")))
        val retry = destination.synchronize(manifest, false, { "new!".byteInputStream() }, {}, {})
        assertEquals(Counts(downloaded = 1, removed = 1), retry)
    }

    @Test fun explicitVerificationRestoresAMissingManagedBook() {
        val item = book("book.epub", "copy".toByteArray())
        records.record(item)
        val result = destination.synchronize(Manifest("lib", listOf(item), emptySet()),
            true, { "copy".byteInputStream() }, {}, {})
        assertEquals(1, result.downloaded)
        assertEquals("copy", root.resolve(item.path).toFile().readText())
    }

    @Test fun cancellingAnAdditionReportsItsPositionAndSkipsPendingRemovals() {
        val unchanged = book("first.epub", byteArrayOf())
        val added = book("second.epub", "new".toByteArray())
        val removed = book("third.epub", "old".toByteArray())
        records.record(unchanged)
        records.record(removed)
        Files.createFile(root.resolve(unchanged.path))
        root.resolve(removed.path).toFile().writeText("old")
        val progress = mutableListOf<Progress>()
        var cancelled = false
        assertThrows(InterruptedIOException::class.java) {
            destination.synchronize(Manifest("lib", listOf(unchanged, added), emptySet()), false, {
                cancelled = true
                "new".byteInputStream()
            }, { if (cancelled) throw InterruptedIOException() }, { progress.add(it) })
        }
        assertEquals(listOf(Progress(2, added.path)), progress)
        assertFalse(Files.exists(stage.resolve("partial")))
        assertFalse(Files.exists(root.resolve(added.path)))
        assertEquals("old", root.resolve(removed.path).toFile().readText())
        assertEquals(removed.sha256, records.entries()[removed.path])
    }

    @Test fun retryAfterIndexFailureDoesNotTrustThePreviousEdition() {
        val original = book("book.epub", "one".toByteArray())
        val updated = book(original.path, "two".toByteArray())
        val path = root.resolve(original.path)
        val interrupted = object : Records by records {
            override fun record(book: Book): Unit = throw IOException("index unavailable")
            override fun forget(path: String): Unit = throw IOException("index unavailable")
        }
        for (next in listOf(listOf(updated), emptyList())) {
            Files.write(path, "one".toByteArray())
            records.record(original)
            assertThrows(IOException::class.java) {
                Destination(root, stage, interrupted).synchronize(Manifest("lib", next, emptySet()),
                    false, { "two".byteInputStream() }, {}, {})
            }
            if (next.isEmpty()) assertFalse(Files.exists(path))
            else assertEquals("two", path.toFile().readText())

            destination.synchronize(Manifest("lib", listOf(original), emptySet()),
                false, { "one".byteInputStream() }, {}, {})
            assertEquals("one", path.toFile().readText())
        }
    }

    @Test fun movingALaptopBookInstallsTheNewPathAndRemovesTheOldOne() {
        val bytes = "edition".toByteArray()
        val old = book("first.epub", bytes)
        root.resolve(old.path).toFile().writeBytes(bytes)
        records.record(old)
        val renamed = book("Shelf/renamed.epub", bytes)
        val counts = destination.synchronize(Manifest("lib", listOf(renamed), emptySet()),
            false, { bytes.inputStream() }, {}, {})
        assertEquals(1, counts.removed)
        assertFalse(Files.exists(root.resolve(old.path)))
        assertArrayEquals(bytes, Files.readAllBytes(root.resolve(renamed.path)))
    }

    @Test fun conflictingNamesFailBeforeAnyManagedRemoval() {
        val old = book("keep.epub", "old".toByteArray())
        root.resolve(old.path).toFile().writeText("old")
        records.record(old)
        val entries = listOf(book("A", byteArrayOf()), book("A/B", byteArrayOf()))
        assertThrows(IllegalArgumentException::class.java) {
            destination.synchronize(Manifest("lib", entries, emptySet()), false,
                { error("unexpected transfer") }, {}, {})
        }
        assertTrue(Files.exists(root.resolve(old.path)))
    }

    @Test fun adoptDecomposedMacNamesInAnExistingReaderTree() {
        val author = Files.createDirectory(root.resolve("Jose\u0301"))
        author.resolve("Cafe\u0301.epub").toFile().writeText("existing")
        val item = book("Jos\u00e9/Caf\u00e9.epub", "existing".toByteArray())
        val result = destination.synchronize(Manifest("lib", listOf(item), emptySet()),
            false, { error("unexpected download") }, {}, {})
        assertEquals(1, result.adopted)
    }

    @Test fun removingAnAdoptedMacNameCannotDeleteAReaderOnlyTwin() {
        val item = book("Caf\u00e9.epub", "existing".toByteArray())
        val original = root.resolve("Cafe\u0301.epub").toFile()
        val twin = root.resolve(item.path).toFile()
        original.writeText("existing")
        assumeFalse(twin.exists())
        fun sync(books: List<Book>) = destination.synchronize(
            Manifest("lib", books, emptySet()), false, { error("unexpected download") }, {}, {})

        assertEquals(1, sync(listOf(item)).adopted)
        twin.writeText("reader only")
        assertThrows(IllegalArgumentException::class.java) { sync(emptyList()) }
        assertEquals("reader only", twin.readText())
        assertEquals("existing", original.readText())
    }
}
