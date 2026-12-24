package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal class MemoryRecords : Records {
    override var pending: PendingChange? = null
        set(value) {
            check(value == null || field == null)
            field = value
        }
    private val files = HashMap<String, String>()
    private val creations = mutableSetOf<String>()
    override fun transaction(update: () -> Unit) {
        val before = files.toMap()
        val plans = creations.toSet()
        val change = pending
        try {
            update()
        } catch (error: Throwable) {
            files.clear()
            files.putAll(before)
            creations.clear()
            creations.addAll(plans)
            pending = null
            pending = change
            throw error
        }
    }

    override fun plannedCreations() = creations.mapTo(HashSet()) { PlannedCreation(it) }
    override fun planCreations(paths: Collection<String>) { creations.addAll(paths) }
    override fun clearCreations() = creations.clear()
    override fun entries(): Map<String, String> = files.toMap()
    override fun invalidate(path: String) { files.replace(path, "") }
    override fun changeSpelling(from: String, to: String) {
        if (files.remove(from) != null) files[to] = ""
    }
    override fun restoreInvalidated(book: Book) { files.replace(book.path, "", book.sha256) }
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
        val disconnected = object : InputStream() {
            override fun read(): Int = throw IOException("disconnected")
        }
        val failure = assertThrows(IOException::class.java) {
            destination.synchronize(manifest, false, {
                SequenceInputStream("ne".byteInputStream(), disconnected)
            }, {}, {})
        }
        assertEquals("disconnected", failure.message)
        assertFalse(Files.exists(stage.resolve("partial")))
        assertEquals("old", root.resolve(old.path).toFile().readText())
        assertTrue(Files.exists(root.resolve(removed.path)))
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

    @Test fun ordinarySyncTrustsTheIndexUntilRecheck() {
        val library = mapOf("edited.epub" to "one", "missing.epub" to "other")
        val books = library.map { (name, text) -> book(name, text.toByteArray()) }
        val manifest = Manifest("lib", books, emptySet())
        val requested = mutableListOf<String>()
        fun download(item: Book): InputStream {
            requested.add(item.path)
            return library.getValue(item.path).byteInputStream()
        }
        destination.synchronize(manifest, false, ::download, {}, {})
        requested.clear()
        root.resolve("edited.epub").toFile().writeText("two")
        Files.delete(root.resolve("missing.epub"))

        val ordinary = destination.synchronize(manifest, false, ::download, {}, {})
        assertEquals(Counts(), ordinary)
        assertTrue(requested.isEmpty())
        assertEquals(mapOf("edited.epub" to "two"), readerFiles(root))

        val recheck = destination.synchronize(manifest, true, ::download, {}, {})
        assertEquals(Counts(downloaded = 2), recheck)
        assertEquals(library.keys, requested.toSet())
        assertEquals(library, readerFiles(root))
    }

    @Test fun retryRepairsMissingBookWithoutAnotherRecheck() = checkRepairRetry(existing = null)

    @Test fun retryRepairsSameSizeEditWithoutAnotherRecheck() = checkRepairRetry(existing = "bad!")

    private fun checkRepairRetry(existing: String?) {
        val item = book("book.epub", "good".toByteArray())
        val file = root.resolve(item.path).toFile()
        if (existing != null) file.writeText(existing)
        records.record(item)
        val manifest = Manifest("lib", listOf(item), emptySet())
        assertThrows(IOException::class.java) {
            destination.synchronize(manifest, true, { throw IOException("offline") }, {}, {})
        }
        assertEquals(existing, file.takeIf { it.exists() }?.readText())

        val retry = Destination(root, stage, records)
        val result = retry.synchronize(manifest, false, { "good".byteInputStream() }, {}, {})
        assertEquals(Counts(downloaded = 1), result)
        assertEquals("good", file.readText())
        assertEquals(item.sha256, records.entries()[item.path])
    }

    @Test fun overallProgressCountsEachOldPathOnceAcrossMovesAndCleanup() {
        val original = book("old.epub", "same".toByteArray())
        val moved = original.copy(path = "Shelf/new.epub")
        val added = book("added.epub", "new".toByteArray())
        val removed = book("removed.epub", "remove".toByteArray())
        records.record(original)
        records.record(removed)
        root.resolve(original.path).toFile().writeText("same")
        root.resolve(removed.path).toFile().writeText("remove")
        val progress = mutableListOf<Progress>()
        val result = destination.synchronize(Manifest("lib", listOf(moved, added), emptySet()), false, {
            assertEquals(added, it)
            "new".byteInputStream()
        }, {}, progress::add)
        assertEquals(Counts(downloaded = 1, moved = 1, removed = 1), result)
        assertEquals(listOf(
            SyncPhase.PATHS, SyncPhase.PATHS, SyncPhase.FILES, SyncPhase.FILES,
            SyncPhase.MOVES, SyncPhase.CLEANUP,
        ), progress.map { it.phase })
        assertEquals(listOf(0, 16, 33, 50, 66, 83), progress.map { it.overallPercent })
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
        assertEquals(listOf(
            Progress(SyncPhase.PATHS, 1, 1, added.path, overallPercent = 0),
            Progress(SyncPhase.FILES, 1, 1, added.path, added.size, 33),
        ), progress)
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
            false, { error("unexpected download") }, {}, {})
        assertEquals(Counts(moved = 1), counts)
        assertFalse(Files.exists(root.resolve(old.path)))
        assertArrayEquals(bytes, Files.readAllBytes(root.resolve(renamed.path)))
    }

    @Test fun everyTransitionBetweenThreeBookLibrariesMatchesTheLaptop() {
        val paths = listOf("a.epub", "Shelf/b.epub", "Shelf/Part 2/c.epub")
        val versions = listOf(null, "one", "two")
        val libraries = buildList {
            for (a in versions) for (b in versions) for (c in versions) add(listOf(a, b, c))
        }

        fun install(versions: List<String?>, context: String) {
            val contents = paths.zip(versions).toMap()
            val books = contents.mapNotNull { (path, text) -> text?.let { book(path, it.toByteArray()) } }
            destination.synchronize(Manifest("lib", books, emptySet()), false, {
                contents.getValue(it.path)!!.byteInputStream()
            }, {}, {})
            for ((path, expected) in contents) {
                val file = root.resolve(path).toFile()
                if (expected == null) assertFalse("$context: $path", file.exists())
                else assertEquals("$context: $path", expected, file.readText())
            }
            assertEquals(context, books.associate { it.path to it.sha256 }, records.entries())
        }

        // Includes swaps, duplicates, moves into a previously occupied path and reused names.
        for (before in libraries) for (after in libraries) {
            install(before, "Setting up $before")
            install(after, "$before to $after")
        }
    }

    @Test fun missingChangedAndIgnoredCopiesCannotSupplyAMove() {
        val cases = listOf("missing", "changed", "ignored")
        val renamed = cases.map { book("New/$it", it.toByteArray()) }
        for (path in cases) {
            records.record(book(path, path.toByteArray()))
        }
        root.resolve("changed").toFile().writeText("damaged")
        root.resolve("ignored").toFile().writeText("ignored")
        val manifest = Manifest("lib", renamed, setOf("ignored"))
        val result = destination.synchronize(manifest, false, {
            it.path.substringAfter('/').byteInputStream()
        }, {}, {})
        assertEquals(Counts(downloaded = 3, removed = 1), result)
        for (path in cases) assertEquals(path, root.resolve("New/$path").toFile().readText())
        assertEquals("ignored", root.resolve("ignored").toFile().readText())
        assertEquals(renamed.associate { it.path to it.sha256 }, records.entries())
    }

    @Test fun cleanupLeavesAReaderFileThatArrivedAtAMissingMoveSource() {
        val old = book("old", "story".toByteArray())
        records.record(old)
        val renamed = Manifest("lib", listOf(old.copy(path = "new")), emptySet())
        val counts = destination.synchronize(renamed, false, {
            root.resolve("old").toFile().writeText("reader note")
            "story".byteInputStream()
        }, {}, {})
        assertEquals(Counts(downloaded = 1), counts)
        assertEquals(mapOf("old" to "reader note", "new" to "story"), readerFiles(root))
        assertEquals(setOf("new"), records.entries().keys)
    }

    @Test fun moveTriesOtherCopiesWhenTheFirstCandidatesAreStale() {
        val moved = book("Shelf/new.epub", "copy".toByteArray())
        for (path in listOf("a.epub", "b.epub", "c.epub")) records.record(moved.copy(path = path))
        val (missing, changed, intact) = records.entries().keys.toList()
        root.resolve(changed).toFile().writeText("edit")
        root.resolve(intact).toFile().writeText("copy")

        val manifest = Manifest("lib", listOf(moved), emptySet())
        val result = destination.synchronize(manifest, false, { error("unexpected download") }, {}, {})
        assertEquals(Counts(moved = 1, removed = 1), result)
        assertEquals("copy", root.resolve(moved.path).toFile().readText())
        for (path in listOf(missing, changed, intact)) assertFalse(Files.exists(root.resolve(path)))
        assertEquals(mapOf(moved.path to moved.sha256), records.entries())
    }

    @Test fun aReaderFileCreatedDuringDownloadCannotBeOverwrittenByAPendingMove() {
        val old = book("old.epub", "one".toByteArray())
        val moved = old.copy(path = "new.epub")
        val added = book("other.epub", "two".toByteArray())
        root.resolve(old.path).toFile().writeText("one")
        records.record(old)
        val manifest = Manifest("lib", listOf(moved, added), emptySet())
        assertThrows(IllegalStateException::class.java) {
            destination.synchronize(manifest, false, {
                assertEquals(added, it)
                root.resolve(moved.path).toFile().writeText("reader copy")
                "two".byteInputStream()
            }, {}, {})
        }
        assertEquals("reader copy", root.resolve(moved.path).toFile().readText())
        assertEquals("one", root.resolve(old.path).toFile().readText())
        assertEquals(old.sha256, records.entries()[old.path])

        fun retry() = destination.synchronize(manifest, false, { throw AssertionError("unexpected transfer") }, {}, {})
        repeat(2) {
            val conflict = assertThrows(IllegalStateException::class.java) { retry() }
            assertTrue(conflict.message.orEmpty().contains(moved.path))
            assertEquals("reader copy", root.resolve(moved.path).toFile().readText())
            assertEquals("one", root.resolve(old.path).toFile().readText())
        }
        Files.move(root.resolve(moved.path), root.resolve("saved"))
        assertEquals(Counts(moved = 1), retry())
        assertEquals(Counts(), retry())
        val expected = mapOf("saved" to "reader copy", moved.path to "one", added.path to "two")
        assertEquals(expected, readerFiles(root))
    }

    @Test fun aPendingMoveCannotPublishBytesChangedDuringADownload() {
        val old = book("old.epub", "one".toByteArray())
        val moved = old.copy(path = "new.epub")
        val added = book("other.epub", "add".toByteArray())
        val path = root.resolve(old.path)
        path.toFile().writeText("one")
        val time = Files.getLastModifiedTime(path)
        records.record(old)
        val manifest = Manifest("lib", listOf(moved, added), emptySet())
        assertThrows(IllegalStateException::class.java) {
            destination.synchronize(manifest, false, {
                assertEquals(added, it)
                path.toFile().writeText("two")
                Files.setLastModifiedTime(path, time)
                "add".byteInputStream()
            }, {}, {})
        }
        assertFalse(Files.exists(root.resolve(moved.path)))
        assertEquals("two", path.toFile().readText())
        destination.synchronize(manifest, false, {
            assertEquals(moved, it)
            "one".byteInputStream()
        }, {}, {})
        assertEquals("one", root.resolve(moved.path).toFile().readText())
    }

    private fun interruptMoveBeforeIndexWrite(): Book {
        val old = book("old.epub", "one".toByteArray())
        val moved = old.copy(path = "new.epub")
        root.resolve(old.path).toFile().writeText("one")
        records.record(old)
        val interrupted = object : Records by records {
            override fun record(book: Book): Unit = throw IOException("index unavailable")
        }
        val manifest = Manifest("lib", listOf(moved), emptySet())
        assertThrows(IOException::class.java) {
            Destination(root, stage, interrupted).synchronize(manifest, false,
                { error("unexpected transfer") }, {}, {})
        }
        assertFalse(Files.exists(root.resolve(old.path)))
        assertEquals("one", root.resolve(moved.path).toFile().readText())
        assertNotEquals(old.sha256, records.entries()[old.path])
        return moved
    }

    @Test fun retryAfterMovingBeforeTheIndexWriteAdoptsTheMovedCopy() {
        val moved = interruptMoveBeforeIndexWrite()
        val manifest = Manifest("lib", listOf(moved), emptySet())
        val result = destination.synchronize(manifest, false, { error("unexpected transfer") }, {}, {})
        assertEquals(Counts(adopted = 1), result)
        assertEquals(mapOf(moved.path to moved.sha256), records.entries())
    }

    @Test fun aSecondRenameAfterAnInterruptedMoveDoesNotLeaveAnOrphan() {
        val moved = interruptMoveBeforeIndexWrite()
        val renamed = moved.copy(path = "third.epub")
        val manifest = Manifest("lib", listOf(renamed), emptySet())
        destination.synchronize(manifest, false, { "one".byteInputStream() }, {}, {})
        assertFalse(Files.exists(root.resolve(moved.path)))
        assertEquals("one", root.resolve(renamed.path).toFile().readText())
        assertEquals(mapOf(renamed.path to renamed.sha256), records.entries())
    }

    @Test fun pendingIntentAloneDoesNotGrantOwnershipOfAReaderFile() {
        val old = book("old.epub", "one".toByteArray())
        val moved = old.copy(path = "new.epub")
        records.record(old)
        records.invalidate(old.path)
        records.pending = PendingMove(old.path, moved)
        root.resolve(old.path).toFile().writeText("one")
        root.resolve(moved.path).toFile().writeText("one")
        val empty = Manifest("lib", emptyList(), emptySet())
        destination.synchronize(empty, false, { error("unexpected download") }, {}, {})
        assertEquals("one", root.resolve(moved.path).toFile().readText())
        assertFalse(Files.exists(root.resolve(old.path)))
        assertNull(records.pending)
        assertTrue(records.entries().isEmpty())
    }

    @Test fun failedMoveJournalWriteKeepsTheSourceAvailableForRetry() {
        val old = book("old.epub", "one".toByteArray())
        val moved = old.copy(path = "new.epub")
        root.resolve(old.path).toFile().writeText("one")
        records.record(old)
        val interrupted = object : Records by records {
            override var pending: PendingChange?
                get() = records.pending
                set(value) = throw IOException("index unavailable")
        }
        val manifest = Manifest("lib", listOf(moved), emptySet())
        assertThrows(IOException::class.java) {
            Destination(root, stage, interrupted).synchronize(manifest, false,
                { error("unexpected download") }, {}, {})
        }
        val result = destination.synchronize(manifest, false, { error("unexpected download") }, {}, {})
        assertEquals(Counts(moved = 1), result)
        assertEquals("one", root.resolve(moved.path).toFile().readText())
        assertFalse(Files.exists(root.resolve(old.path)))
    }

    @Test fun retryBeforeTheRenameReusesTheVerifiedSource() {
        val old = book("old.epub", "one".toByteArray())
        val moved = old.copy(path = "new.epub")
        root.resolve(old.path).toFile().writeText("one")
        records.record(old)
        records.invalidate(old.path)
        records.pending = PendingMove(old.path, moved)

        val manifest = Manifest("lib", listOf(moved), emptySet())
        val result = destination.synchronize(manifest, false, { error("unexpected download") }, {}, {})
        assertEquals(Counts(moved = 1), result)
        assertFalse(Files.exists(root.resolve(old.path)))
        assertEquals("one", root.resolve(moved.path).toFile().readText())
        assertEquals(mapOf(moved.path to moved.sha256), records.entries())
        assertNull(records.pending)
    }

    @Test fun aReplacedMoveTargetIsNotClaimedOnRecovery() {
        val moved = interruptMoveBeforeIndexWrite()
        root.resolve(moved.path).toFile().writeText("two")
        val requested = Manifest("lib", listOf(moved), emptySet())
        repeat(2) {
            assertThrows(IllegalStateException::class.java) {
                destination.synchronize(requested, false, { "one".byteInputStream() }, {}, {})
            }
            assertEquals("two", root.resolve(moved.path).toFile().readText())
        }
        val empty = Manifest("lib", emptyList(), emptySet())
        destination.synchronize(empty, false, { error("unexpected download") }, {}, {})
        assertEquals("two", root.resolve(moved.path).toFile().readText())
        assertNull(records.pending)
        assertTrue(records.entries().isEmpty())
    }

    @Test fun aReaderFileReusingTheOldNameSurvivesMoveRecovery() {
        val moved = interruptMoveBeforeIndexWrite()
        val reused = root.resolve("old.epub").toFile()
        reused.writeText("two")
        val empty = Manifest("lib", emptyList(), emptySet())
        destination.synchronize(empty, false, { error("unexpected download") }, {}, {})
        assertEquals("two", reused.readText())
        assertFalse(Files.exists(root.resolve(moved.path)))
        assertNull(records.pending)
        assertTrue(records.entries().isEmpty())
    }

    @Test fun aCompletedMoveCannotReclaimAnIdenticalReaderCopyAtTheOldPath() {
        val moved = book("new.epub", "one".toByteArray())
        val original = root.resolve("old.epub").toFile()
        original.writeText("one")
        root.resolve(moved.path).toFile().writeText("one")
        records.record(moved)
        // The old name was forgotten just before the app stopped.
        records.pending = PendingMove("old.epub", moved)

        destination.synchronize(Manifest("lib", emptyList(), emptySet()), false,
            { error("unexpected download") }, {}, {})
        assertEquals("one", original.readText())
        assertFalse(Files.exists(root.resolve(moved.path)))
        assertTrue(records.entries().isEmpty())
    }

    @Test fun legacyMoveWithBothIndexEntriesCannotReclaimEitherReplacement() {
        val item = book("new.epub", "one".toByteArray())
        records.record(item.copy(path = "old.epub"))
        records.invalidate("old.epub")
        records.record(item)
        records.pending = PendingMove("old.epub", item, direct = true)
        val replacements = mapOf("old.epub" to "one", "new.epub" to "two")
        for ((path, data) in replacements) root.resolve(path).toFile().writeText(data)

        destination.synchronize(Manifest("lib", emptyList(), emptySet()), false,
            { error("unexpected download") }, {}, {})
        assertEquals(replacements, readerFiles(root))
        assertTrue(records.entries().isEmpty())
    }

    @Test fun cancellationBetweenMovesResumesWithoutLosingDuplicateBooks() {
        val original = listOf("a.epub", "b.epub", "obsolete.epub")
        for (path in original) {
            root.resolve(path).toFile().writeText("copy")
            records.record(book(path, "copy".toByteArray()))
        }
        val first = book("Shelf/first.epub", "copy".toByteArray())
        val second = first.copy(path = "Shelf/second.epub")
        val manifest = Manifest("lib", listOf(first, second), emptySet())
        val progress = mutableListOf<Progress>()
        assertThrows(InterruptedIOException::class.java) {
            destination.synchronize(manifest, false, { error("unexpected transfer") }, {
                if (first.path in records.entries()) throw InterruptedIOException()
            }, { progress.add(it) })
        }
        assertEquals(Progress(SyncPhase.MOVES, 1, 2, first.path, first.size, 57), progress.last())
        assertEquals("copy", root.resolve(first.path).toFile().readText())
        assertFalse(Files.exists(root.resolve(second.path)))
        assertEquals(2, original.count { Files.exists(root.resolve(it)) })

        val retry = destination.synchronize(manifest, false, { error("unexpected transfer") }, {}, {})
        assertEquals(Counts(moved = 1, removed = 1), retry)
        for (path in original) assertFalse(Files.exists(root.resolve(path)))
        for (book in manifest.files) assertEquals("copy", root.resolve(book.path).toFile().readText())
    }

    @Test fun aFileCannotBeBothVisibleAndIgnored() {
        val item = book("Shelf/book.epub", "story".toByteArray())
        val manifest = Manifest("lib", listOf(item), setOf(item.path))
        assertThrows(IllegalArgumentException::class.java) {
            destination.synchronize(manifest, false, { error("Unexpected download") }, {}, {})
        }
        assertFalse(Files.exists(root.resolve("Shelf")))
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
