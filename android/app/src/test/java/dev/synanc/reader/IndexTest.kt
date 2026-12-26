package dev.synanc.reader

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files

internal fun stopAfterIntent(index: Records) = object : Records by index {
    override var pending: PendingChange?
        get() = index.pending
        set(value) {
            index.pending = value
            if (value != null) throw IOException("after intent")
        }
}

internal fun stopAtCommit(index: Records, after: Boolean) = object : Records by index {
    override fun transaction(update: () -> Unit) {
        index.transaction {
            update()
            if (!after) throw IOException("before commit")
        }
        throw IOException("after commit")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IndexTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume get() = temp.root.toPath().toRealPath()

    @Test fun aStagedMoveShowsVerificationProgressAndSurvivesAnotherInterruption() {
        val bytes = ByteArray(1024 * 1024) { it.toByte() }
        val file = book("renamed.epub", bytes)
        val move = PendingMove("old.epub", file)
        val manifest = Manifest("original", listOf(file), emptySet())
        val context = RuntimeEnvironment.getApplication()
        var time = 0L
        val timings = SyncTimings { time * 1_000_000 }
        val reports = mutableListOf<SyncReport>()
        val messages = mutableListOf<String>()
        val progress = ReaderProgress(context, timings, 0, { time }, reports::add) { text, item ->
            assertEquals(file.path, item.path)
            messages.add(text)
        }

        Index(context).use { index ->
            val destination = index.bind(volume, "Books", manifest.library, timings)
            destination.records.pending = move
            Files.write(destination.moving, bytes)
            assertThrows(InterruptedIOException::class.java) {
                destination.synchronize(manifest, false, { error("Unexpected download") }, {
                    if (timings.verifiedBytes > 0) {
                        time = 10_000
                        progress.refresh()
                        throw InterruptedIOException()
                    }
                }, progress::begin)
            }
            assertArrayEquals(bytes, Files.readAllBytes(destination.moving))
            assertFalse(Files.exists(destination.root.resolve(file.path)))
        }

        val percent = (timings.verifiedBytes * 100 / file.size).toInt()
        assertTrue(messages.first().startsWith("Recovering interrupted sync"))
        assertTrue(messages.last().contains("Checking this file · $percent%"))
        val report = reports.last()
        assertEquals(percent, report.percent)
        assertEquals(0, report.overallPercent)
        assertNotNull(report.remainingMinutes)
        val header = JsonParser.parseString(report.header()).asJsonObject
        assertEquals("files", header.get("phase").asString)
        assertEquals(1, header.get("position").asInt)
        assertEquals(1, header.get("total").asInt)
        assertFalse(report.header().contains(file.path))

        Index(context).use { index ->
            val destination = index.bind(volume, "Books", manifest.library)
            assertEquals(move, destination.records.pending)
            val counts = destination.synchronize(manifest, false, { error("Unexpected download") }, {}, {})
            assertEquals(Counts(adopted = 1), counts)
            assertNull(destination.records.pending)
            assertEquals(mapOf(file.path to file.sha256), destination.records.entries())
            assertArrayEquals(bytes, Files.readAllBytes(destination.root.resolve(file.path)))
        }
    }

    @Test fun interruptedFirstAdoptionResumesFromCommittedFilesAfterReopeningSQLite() {
        val files = linkedMapOf(
            "Shelf/a.epub" to "first",
            "Shelf/b.epub" to "x".repeat(256 * 1024),
            "Shelf/c.epub" to "last",
        )
        val books = files.map { (path, text) -> book(path, text.toByteArray()) }
        val manifest = Manifest("original", books, emptySet())
        val before = files + ("Shelf/a.sdr/notes" to "reader only")
        val root = volume.resolve("Books")
        for ((path, text) in before) {
            val target = root.resolve(path)
            Files.createDirectories(target.parent)
            target.toFile().writeText(text)
        }
        val context = RuntimeEnvironment.getApplication()
        val first = books.first()
        val interrupted = SyncTimings()
        Index(context).use { index ->
            val destination = index.bind(volume, "Books", manifest.library, interrupted)
            assertThrows(InterruptedIOException::class.java) {
                destination.synchronize(manifest, false, { error("Unexpected download") }, {
                    if (interrupted.verifiedBytes > first.size) throw InterruptedIOException()
                }, {})
            }
        }
        assertTrue(interrupted.verifiedBytes in (first.size + 1) until (first.size + books[1].size))
        assertEquals(before, readerFiles(root))

        val resumed = SyncTimings()
        val events = mutableListOf<Progress>()
        Index(context).use { index ->
            val destination = index.bind(volume, "Books", manifest.library, resumed)
            assertEquals(mapOf(first.path to first.sha256), destination.records.entries())
            val counts = destination.synchronize(manifest, false, { error("Unexpected download") }, {}, events::add)
            assertEquals(Counts(adopted = 2), counts)
            assertEquals(books.associate { it.path to it.sha256 }, destination.records.entries())
        }
        assertEquals(books[1].size + books[2].size, resumed.verifiedBytes)
        assertEquals(listOf(
            Progress(SyncPhase.PATHS, 1, 2, books[1].path, overallPercent = 0),
            Progress(SyncPhase.PATHS, 2, 2, books[2].path, overallPercent = 25),
            Progress(SyncPhase.FILES, 1, 2, books[1].path, books[1].size, 50),
            Progress(SyncPhase.FILES, 2, 2, books[2].path, books[2].size, 75),
        ), events)
        assertEquals(before, readerFiles(root))
    }

    @Test fun timedSyncCommitsToTheSameIndexAsAnOrdinarySync() {
        val file = book("one", "original".toByteArray())
        var ticks = 0L
        val timings = SyncTimings { ++ticks * 1_000_000 }
        Index(RuntimeEnvironment.getApplication()).use { index ->
            val destination = index.bind(volume, "Books", "original", timings)
            val setup = timings.millis(Step.INDEX)
            assertTrue(setup > 0)
            val counts = destination.synchronize(Manifest("original", listOf(file), emptySet()), false,
                { "original".byteInputStream() }, {}, {})
            assertEquals(Counts(downloaded = 1), counts)
            assertTrue(timings.millis(Step.INDEX) > setup)
            assertEquals(file.size, timings.downloadedBytes)
        }
        assertEquals(Counts(), sync("Books", mapOf("one" to "original")))
    }

    private fun sync(
        folder: String,
        files: Map<String, String>,
        library: String = "original",
        ignored: Set<String> = emptySet(),
        wrap: (Records) -> Records = { it },
    ): Counts {
        val books = files.map { (path, text) -> book(path, text.toByteArray()) }
        return Index(RuntimeEnvironment.getApplication()).use { index ->
            val bound = index.bind(volume, folder, library)
            val destination = Destination(bound.root, bound.stage, wrap(bound.records))
            destination.synchronize(Manifest(library, books, ignored), false, {
                files.getValue(it.path).byteInputStream()
            }, {}, {})
        }
    }

    @Test fun upgradeAfterRejectedRenameSkipsAdoptedFilesAndRetriesWithTheTranslatedName() {
        val adopted = book("first.epub", "first".toByteArray())
        val source = book("Shelf:/Book:.epub", "last".toByteArray())
        val local = "Shelf\uff1a/Book\uff1a.epub"
        val context = RuntimeEnvironment.getApplication()
        Index(context).use { index ->
            val dest = index.bind(volume, "Books", "lib")
            Files.write(dest.root.resolve(adopted.path), "first".toByteArray())
            dest.records.record(adopted)
            dest.records.planCreations(listOf(source.path))
            Files.write(dest.partial, "last".toByteArray())
            dest.records.pending = PendingAddition(source)
        }
        val timings = SyncTimings()
        Index(context).use { index ->
            val dest = index.bind(volume, "Books", "lib", timings)
            val manifest = Manifest("lib", listOf(adopted, source), emptySet())
            val counts = dest.synchronize(manifest, false, {
                assertEquals(source, it)
                "last".byteInputStream()
            }, {}, {})
            assertEquals(Counts(downloaded = 1), counts)
            assertEquals(0L, timings.verifiedBytes)
            assertEquals(setOf(adopted.path, local), dest.records.entries().keys)
            assertNull(dest.records.pending)
            assertTrue(dest.records.plannedCreations().isEmpty())
            assertEquals(mapOf(adopted.path to "first", local to "last"), readerFiles(dest.root))
        }
        assertEquals(Counts(), sync("Books", mapOf(adopted.path to "first", source.path to "last"), "lib"))
    }

    @Test fun migrationCanResumeOnEitherSideOfTheMoveIntoStaging() {
        val name = "What?.epub"
        val files = mapOf(name to "one")
        for (afterStaging in listOf(false, true)) {
            val folder = "Books-$afterStaging"
            val root = Files.createDirectory(volume.resolve(folder))
            Files.write(root.resolve(name), "one".toByteArray())
            val failure = assertThrows(IOException::class.java) {
                sync(folder, files) { records ->
                    object : Records by records {
                        override fun invalidate(path: String) {
                            if (!afterStaging) throw IOException("before staging")
                            records.invalidate(path)
                        }

                        override fun forget(path: String) {
                            if (afterStaging) throw IOException("after staging")
                            records.forget(path)
                        }
                    }
                }
            }
            assertEquals(if (afterStaging) "after staging" else "before staging", failure.message)
            val resumed = sync(folder, files)
            assertEquals(0, resumed.downloaded)
            assertEquals(mapOf("What\uff1f.epub" to "one"), readerFiles(root))
            assertEquals(Counts(), sync(folder, files))
        }
    }

    @Test fun ignoringAStagedMigrationPreservesTheBookThroughRepeatedRecovery() {
        val folder = "Books"
        val root = Files.createDirectory(volume.resolve(folder))
        val original = "What?.epub"
        val translated = "What\uff1f.epub"
        Files.write(root.resolve(original), "story".toByteArray())
        assertThrows(IOException::class.java) {
            sync(folder, mapOf(original to "story")) { records ->
                object : Records by records {
                    override fun forget(path: String) = throw IOException("after staging")
                }
            }
        }
        val ignored = setOf(original)
        val other = mapOf("other" to "story")
        val occupied = root.resolve(translated)
        Files.write(occupied, "reader note".toByteArray())
        assertThrows(IllegalStateException::class.java) { sync(folder, other, ignored = ignored) }
        assertEquals("reader note", occupied.toFile().readText())
        Files.move(occupied, volume.resolve("saved"))

        // Another book has the same digest. It must not take the ignored copy.
        assertThrows(IOException::class.java) {
            sync(folder, other, ignored = ignored) { records ->
                object : Records by records {
                    override fun record(book: Book) = throw IOException("after publication")
                }
            }
        }
        assertEquals(Counts(downloaded = 1), sync(folder, other, ignored = ignored))
        assertEquals(other + (translated to "story"), readerFiles(root))
        assertEquals(Counts(removed = 1), sync(folder, emptyMap(), ignored = ignored))
        assertEquals(mapOf(translated to "story"), readerFiles(root))
    }

    @Test fun interruptedMigrationCannotRetireAnEditedOriginalUnderALaterSnapshot() {
        val folder = "Books"
        val original = "What?.epub"
        val translated = "What\uff1f.epub"
        Index(RuntimeEnvironment.getApplication()).use { index ->
            val dest = index.bind(volume, folder, "original")
            dest.records.record(book(original, "old".toByteArray()))
            Files.write(dest.root.resolve(original), "new".toByteArray())
        }
        assertThrows(IOException::class.java) {
            sync(folder, mapOf(original to "old")) { records ->
                object : Records by records {
                    override fun record(book: Book) {
                        records.record(book)
                        throw IOException("after recording the translated path")
                    }
                }
            }
        }
        val next = mapOf(translated to "old")
        val root = volume.resolve(folder)
        assertEquals(Counts(adopted = 1), sync(folder, next))
        assertEquals(next + (original to "new"), readerFiles(root))
        assertEquals(Counts(removed = 1), sync(folder, emptyMap()))
        assertEquals(mapOf(original to "new"), readerFiles(root))
    }

    @Test fun anUnrelatedFailedTransferCannotExposeLegacyEditsToCleanup() {
        val original = "What?.epub"
        val local = "What\uff1f.epub"
        for (before in listOf(true, false)) {
            val folder = "Books-$before"
            val root = volume.resolve(folder)
            val file = root.resolve(original)
            Index(RuntimeEnvironment.getApplication()).use { index ->
                val dest = index.bind(volume, folder, "original")
                dest.records.record(book(original, "old".toByteArray()))
                Files.write(file, (if (before) "new" else "old").toByteArray())
                val other = if (before) "A" else "Z"
                val books = listOf(other, original).sorted().map { book(it, "old".toByteArray()) }
                assertThrows(IOException::class.java) {
                    dest.synchronize(Manifest("original", books, emptySet()), false, {
                        assertEquals(other, it.path)
                        Files.write(file, "new".toByteArray())
                        throw IOException("offline")
                    }, {}, {})
                }
            }
            sync(folder, mapOf(local to "old"))
            assertEquals(mapOf(original to "new", local to "old"), readerFiles(root))
            assertEquals(Counts(removed = 1), sync(folder, emptyMap()))
            assertEquals(mapOf(original to "new"), readerFiles(root))
        }
    }

    @Test fun retryRepairsTheOldEditionAfterAnInterruptedSyncAndLaptopRollback() {
        val original = mapOf("book" to "good")
        val changes = listOf(book("book", "next".toByteArray()), book("moved", "good".toByteArray()))
        val repairs = listOf(null to false, null to true, "oops" to true)
        for (change in changes) for ((local, recheck) in repairs) {
            val folder = "${change.path}-$local-$recheck"
            sync(folder, original)
            val path = volume.resolve(folder).resolve("book")
            if (local == null) Files.delete(path) else path.toFile().writeText(local)

            Index(RuntimeEnvironment.getApplication()).use { index ->
                val destination = index.bind(volume, folder, "original")
                val manifest = Manifest("original", listOf(change), emptySet())
                val offline = IOException("offline")
                val failure = assertThrows(IOException::class.java) {
                    destination.synchronize(manifest, recheck, { throw offline }, {}, {})
                }
                assertSame(offline, failure)
            }

            assertEquals(folder, Counts(downloaded = 1), sync(folder, original))
            assertEquals(original, readerFiles(volume.resolve(folder)))
            assertEquals(Counts(), sync(folder, original))
        }
    }

    @Test fun retryCannotClaimAReaderFileAfterDiscoveringAMissingCopy() {
        val original = mapOf("book" to "good")
        val repair = book("book", "good".toByteArray())
        val rename = repair.copy(path = "moved")
        for (change in listOf(repair, rename)) {
            val folder = "Missing-${change.path}"
            val path = volume.resolve(folder).resolve("book")
            sync(folder, original)
            Files.delete(path)
            Index(RuntimeEnvironment.getApplication()).use { index ->
                val destination = index.bind(volume, folder, "original")
                assertThrows(IOException::class.java) {
                    destination.synchronize(Manifest("original", listOf(change), emptySet()), true,
                        { throw IOException("offline") }, {}, {})
                }
            }
            path.toFile().writeText("reader note")
            val retry = runCatching { sync(folder, original) }
            assertEquals("reader note", path.toFile().readText())
            assertTrue(retry.exceptionOrNull() is IllegalStateException)
            Files.move(path, path.resolveSibling("aside"))
            assertEquals(Counts(downloaded = 1), sync(folder, original))
        }
    }

    @Test fun aSecondBindingCannotOverwriteOrDeleteBooksInAnExistingTree() {
        val books = mapOf("a" to "Y", "Shelf/a" to "X")
        for ((first, other) in listOf("Books" to "Books/Shelf", "More/Shelf" to "More")) {
            assertEquals(Counts(downloaded = 2), sync(first, books))
            val before = readerFiles(volume)
            for (library in listOf("original", "different")) {
                assertThrows(IllegalArgumentException::class.java) { sync(other, books, library) }
                assertEquals(before, readerFiles(volume))
                assertEquals(Counts(), sync(first, books))
            }
        }
        assertThrows(IllegalArgumentException::class.java) { sync("Books", emptyMap(), "different") }
        assertEquals(Counts(downloaded = 2), sync("Bookshelf", books, "different"))
        assertEquals("X", volume.resolve("Books/Shelf/a").toFile().readText())
        assertThrows(IllegalArgumentException::class.java) { sync("Books/new", emptyMap()) }
        assertFalse(Files.exists(volume.resolve("Books/new")))
    }

    @Test fun bindingSurvivesReopeningAndAnAbsentStageForcesFreshAdoption() {
        val files = mapOf("a" to "copy")
        assertEquals(Counts(downloaded = 1), sync("Books", files))
        val stage = Index(RuntimeEnvironment.getApplication()).use {
            val destination = it.bind(volume, "Books", "original")
            destination.records.planCreations(listOf("a"))
            destination.stage
        }
        Files.move(stage, volume.resolve("old-stage"))
        assertEquals(Counts(adopted = 1), sync("Books", files))
        assertEquals(Counts(), sync("Books", files))
    }

    private fun stopAfterInvalidation(index: Records) = object : Records by index {
        override fun invalidate(path: String) {
            index.invalidate(path)
            throw IOException("before staging")
        }
    }

    @Test fun interruptedCleanupAcceptsAFileWhereTheOldFolderWas() {
        val original = mapOf("Shelf/book" to "story")
        val latest = mapOf("Shelf" to "new edition")
        val actions = listOf("Move" to mapOf("other" to "story"), "Remove" to emptyMap())
        for ((action, next) in actions) for (blocked in listOf(false, true)) {
            val folder = "$action-$blocked"
            sync(folder, original)
            assertThrows(IOException::class.java) { sync(folder, next, wrap = ::stopAfterIntent) }
            val root = volume.resolve(folder)
            val saved = mutableMapOf("aside/book" to "story")
            if (blocked) {
                root.resolve("Shelf/notes").toFile().writeText("reader note")
                assertThrows(IllegalArgumentException::class.java) { sync(folder, latest) }
                assertEquals(original + ("Shelf/notes" to "reader note"), readerFiles(root))
                saved["aside/notes"] = "reader note"
            }
            Files.move(root.resolve("Shelf"), root.resolve("aside"))
            root.resolve("Shelf").toFile().writeText("new edition")
            assertEquals(Counts(adopted = 1), sync(folder, latest))
            assertEquals(Counts(), sync(folder, latest))
            assertEquals(latest + saved, readerFiles(root))
        }
    }

    @Test fun revertingAnInterruptedLayoutChangeCannotReplaceANewReaderFile() {
        for ((old, next) in listOf("Shelf" to "Shelf/book", "Shelf/book" to "Shelf")) {
            for (pending in listOf(true, false)) {
                val folder = "Layout-${old.length}-$pending"
                val original = mapOf(old to "story")
                sync(folder, original)
                if (pending) {
                    assertThrows(IOException::class.java) {
                        sync(folder, emptyMap(), wrap = ::stopAfterIntent)
                    }
                }
                val root = volume.resolve(folder)
                Files.move(root.resolve("Shelf"), root.resolve("aside"))
                // Stop after retiring the old layout but before creating the new one.
                val changed = mapOf("unrelated" to "other", next to "new")
                val ignored = if (old == "Shelf/book") setOf(old) else emptySet()
                val failure = assertThrows(IOException::class.java) {
                    sync(folder, changed, ignored = ignored, wrap = ::stopAfterIntent)
                }
                assertEquals("after intent", failure.message)
                val note = root.resolve(old)
                Files.createDirectories(note.parent)
                note.toFile().writeText("reader note")
                repeat(2) {
                    assertThrows(IllegalStateException::class.java) { sync(folder, original) }
                    assertEquals("reader note", note.toFile().readText())
                }
                Files.move(note, root.resolve("saved"))
                assertEquals(Counts(downloaded = 1), sync(folder, original))
                assertEquals(Counts(), sync(folder, original))
                assertEquals("reader note", root.resolve("saved").toFile().readText())
            }
        }
    }

    @Test fun aMissingRetiredBookStaysReservedIfFinalCleanupFails() {
        val original = mapOf("old" to "story")
        sync("Books", original)
        val old = volume.resolve("Books/old")
        Files.delete(old)
        val failure = assertThrows(IOException::class.java) {
            sync("Books", mapOf("new" to "other")) { records ->
                object : Records by records {
                    override fun clearCreations() = throw IOException("before completing sync")
                }
            }
        }
        assertEquals("before completing sync", failure.message)
        old.toFile().writeText("reader note")
        assertThrows(IllegalStateException::class.java) { sync("Books", original) }
        assertEquals("reader note", old.toFile().readText())
        Files.delete(old)
        assertEquals(Counts(downloaded = 1, removed = 1), sync("Books", original))
    }

    @Test fun publishedAdditionCannotBypassARealDirectoryConflict() {
        val root = volume.resolve("Books")
        assertThrows(IOException::class.java) {
            sync("Books", mapOf("Shelf/book" to "story")) { index ->
                object : Records by index {
                    override fun record(book: Book) = throw IOException("before recording book")
                }
            }
        }
        root.resolve("Shelf/notes").toFile().writeText("reader note")
        val latest = mapOf("Shelf" to "new edition")
        assertThrows(IllegalArgumentException::class.java) { sync("Books", latest) }
        Files.move(root.resolve("Shelf"), root.resolve("aside"))
        root.resolve("Shelf").toFile().writeText("new edition")
        assertEquals(Counts(adopted = 1), sync("Books", latest))
        assertEquals(Counts(), sync("Books", latest))
        val saved = mapOf("aside/book" to "story", "aside/notes" to "reader note")
        assertEquals(latest + saved, readerFiles(root))
    }

    @Test fun aRevertedMoveOrRemovalCannotTrustAMissingSource() {
        val original = mapOf("old" to "story")
        for ((folder, next) in listOf("Move" to mapOf("new" to "story"), "Remove" to emptyMap())) {
            sync(folder, original)
            val failure = assertThrows(IOException::class.java) {
                sync(folder, next, wrap = ::stopAfterIntent)
            }
            assertEquals("after intent", failure.message)
            val root = volume.resolve(folder)
            Files.move(root.resolve("old"), root.resolve("aside"))
            assertEquals(Counts(downloaded = 1), sync(folder, original))
            assertEquals(Counts(), sync(folder, original))
            assertEquals(original + ("aside" to "story"), readerFiles(root))
        }
    }

    @Test fun aRevertedMoveOrRemovalCannotReplaceAReaderNoteAtTheSource() {
        val original = mapOf("old" to "story")
        for ((folder, next) in listOf("Move" to mapOf("new" to "story"), "Remove" to emptyMap())) {
            sync(folder, original)
            assertThrows(IOException::class.java) { sync(folder, next, wrap = ::stopAfterIntent) }
            val root = volume.resolve(folder)
            Files.move(root.resolve("old"), root.resolve("aside"))
            root.resolve("old").toFile().writeText("reader note")
            repeat(2) {
                assertThrows(IllegalStateException::class.java) { sync(folder, original) }
                assertEquals(mapOf("aside" to "story", "old" to "reader note"), readerFiles(root))
            }
            Files.move(root.resolve("old"), root.resolve("saved"))
            assertEquals(Counts(downloaded = 1), sync(folder, original))
            assertEquals(Counts(), sync(folder, original))
            assertEquals(original + ("aside" to "story") + ("saved" to "reader note"), readerFiles(root))
        }
    }

    @Test fun failedRecoveryKeepsTheVacatedNameProtectedUntilSyncCompletes() {
        val original = mapOf("old" to "story")
        for ((folder, next) in listOf("Move" to mapOf("new" to "story"), "Remove" to emptyMap())) {
            sync(folder, original)
            assertThrows(IOException::class.java) { sync(folder, next, wrap = ::stopAfterIntent) }
            val root = volume.resolve(folder)
            Files.move(root.resolve("old"), root.resolve("aside"))
            root.resolve("old").toFile().writeText("reader note")

            Index(RuntimeEnvironment.getApplication()).use { index ->
                val destination = index.bind(volume, folder, "original")
                val added = book("other", "new".toByteArray())
                assertThrows(IOException::class.java) {
                    destination.synchronize(Manifest("original", listOf(added), emptySet()), false,
                        { throw IOException("offline") }, {}, {})
                }
                assertNull(destination.records.pending)
            }

            repeat(2) {
                assertThrows(IllegalStateException::class.java) { sync(folder, original) }
                assertEquals("reader note", root.resolve("old").toFile().readText())
            }
            Files.move(root.resolve("old"), root.resolve("notes"))
            assertEquals(Counts(downloaded = 1), sync(folder, original))
            assertEquals(original + ("aside" to "story") + ("notes" to "reader note"), readerFiles(root))
        }
    }

    @Test fun aCompletedMoveKeepsItsOldNameProtectedUntilTheBatchCompletes() {
        sync("Books", mapOf("old" to "story", "gone" to "older"))
        assertThrows(IOException::class.java) {
            sync("Books", mapOf("new" to "story")) { index ->
                object : Records by index {
                    override var pending: PendingChange?
                        get() = index.pending
                        set(value) {
                            if (value is PendingRemoval) throw IOException("before cleanup")
                            index.pending = value
                        }
                }
            }
        }
        val root = volume.resolve("Books")
        assertEquals("story", root.resolve("new").toFile().readText())
        root.resolve("old").toFile().writeText("reader note")
        assertThrows(IllegalStateException::class.java) { sync("Books", mapOf("old" to "story")) }
        assertEquals("reader note", root.resolve("old").toFile().readText())
    }

    @Test fun aCompletedRemovalKeepsItsOldNameProtectedUntilTheBatchCompletes() {
        sync("Books", mapOf("first" to "one", "second" to "two"))
        var removals = 0
        assertThrows(IOException::class.java) {
            sync("Books", emptyMap()) { index ->
                object : Records by index {
                    override var pending: PendingChange?
                        get() = index.pending
                        set(value) {
                            if (value is PendingRemoval && ++removals == 2) {
                                throw IOException("before second cleanup")
                            }
                            index.pending = value
                        }
                }
            }
        }
        val root = volume.resolve("Books")
        val removed = listOf("first", "second").single { !Files.exists(root.resolve(it)) }
        root.resolve(removed).toFile().writeText("reader note")
        val original = if (removed == "first") "one" else "two"
        assertThrows(IllegalStateException::class.java) { sync("Books", mapOf(removed to original)) }
        assertEquals("reader note", root.resolve(removed).toFile().readText())
    }

    @Test fun aDroppedMoveTargetDoesNotBlockTheCurrentLibrary() {
        interruptStagedMove("Books", "new")
        val root = volume.resolve("Books")
        root.resolve("new").toFile().writeText("reader note")
        val latest = mapOf("shelf/story" to "story")

        assertEquals(Counts(moved = 1), sync("Books", latest))
        assertEquals(Counts(), sync("Books", latest))
        assertEquals(latest + ("new" to "reader note"), readerFiles(root))
    }

    @Test fun interruptedRecoveryCannotClaimEitherReplacementBeforeStaging() {
        sync("Books", mapOf("old" to "story"))
        assertThrows(IOException::class.java) {
            sync("Books", mapOf("new" to "story"), wrap = ::stopAfterInvalidation)
        }
        val root = volume.resolve("Books")
        Files.move(root.resolve("old"), root.resolve("aside"))
        root.resolve("old").toFile().writeText("reader note")
        root.resolve("new").toFile().writeText("story")
        val expected = mapOf("aside" to "story", "old" to "reader note", "new" to "story")
        assertThrows(IOException::class.java) {
            sync("Books", emptyMap()) { index ->
                object : Records by index {
                    override fun forget(path: String) {
                        index.forget(path)
                        throw IOException("after forget")
                    }
                }
            }
        }
        assertEquals(expected, readerFiles(root))
        repeat(2) {
            assertEquals(Counts(), sync("Books", emptyMap()))
            assertEquals(expected, readerFiles(root))
        }
    }

    @Test fun retryNeverDeletesAReplacementAtAnAlreadyRemovedName() {
        for (replacement in listOf("reader only", "original")) {
            val folder = "Books-$replacement"
            sync(folder, mapOf("old" to "original"))
            assertThrows(IOException::class.java) {
                sync(folder, emptyMap()) { index ->
                    object : Records by index {
                        override fun forget(path: String) = throw IOException("index unavailable")
                    }
                }
            }
            val path = volume.resolve(folder).resolve("old")
            assertFalse(Files.exists(path))
            path.toFile().writeText(replacement)
            repeat(2) { assertEquals(Counts(), sync(folder, emptyMap())) }
            assertEquals(replacement, path.toFile().readText())
        }
    }

    @Test fun retryCanMoveAnAdditionPublishedJustBeforeAnIndexFailure() {
        assertThrows(IOException::class.java) {
            sync("Books", mapOf("old" to "story")) { index ->
                object : Records by index {
                    override fun record(book: Book) = throw IOException("index unavailable")
                }
            }
        }
        assertEquals("story", volume.resolve("Books/old").toFile().readText())
        assertEquals(Counts(moved = 1), sync("Books", mapOf("new" to "story")))
        assertEquals(mapOf("Books/new" to "story"), readerFiles(volume))
    }

    @Test fun aConflictingMoveTargetSurvivesReopeningBeforeStaging() {
        val rename = mapOf("new" to "story")
        for ((folder, stop) in listOf("Intent" to ::stopAfterIntent, "Invalidated" to ::stopAfterInvalidation)) {
            sync(folder, mapOf("old" to "story"))
            assertThrows(IOException::class.java) { sync(folder, rename, wrap = stop) }
            val root = volume.resolve(folder)
            root.resolve("new").toFile().writeText("reader note")
            for (latest in listOf(rename, mapOf("new" to "revised"))) {
                assertThrows(IllegalStateException::class.java) { sync(folder, latest) }
                assertEquals(mapOf("old" to "story", "new" to "reader note"), readerFiles(root))
            }
            Files.move(root.resolve("new"), root.resolve("saved"))
            assertEquals(Counts(moved = 1), sync(folder, rename))
            assertEquals(Counts(), sync(folder, rename))
            assertEquals(rename + ("saved" to "reader note"), readerFiles(root))
        }
    }

    @Test fun aFreshBindingStillReplacesADifferingBook() {
        val root = Files.createDirectory(volume.resolve("Books"))
        root.resolve("new").toFile().writeText("older edition")
        val latest = mapOf("new" to "revised")
        assertEquals(Counts(downloaded = 1), sync("Books", latest))
        assertEquals(latest, readerFiles(root))
    }

    private fun interruptStagedMove(folder: String, target: String, afterForget: Boolean = false) {
        sync(folder, mapOf("old" to "story"))
        assertThrows(IOException::class.java) {
            sync(folder, mapOf(target to "story")) { index ->
                object : Records by index {
                    override fun forget(path: String) {
                        if (afterForget) index.forget(path)
                        throw IOException("index unavailable")
                    }
                }
            }
        }
    }

    @Test fun stagedMoveFollowsTheCurrentLayoutEvenIfRecoveryIsInterrupted() {
        for ((first, next) in listOf("Shelf" to "Shelf/title", "Shelf/title" to "Shelf")) {
            for (afterForget in listOf(false, true)) {
                val folder = "Books-${first.length}-$afterForget"
                val root = volume.resolve(folder)
                interruptStagedMove(folder, first, afterForget)
                val shelf = root.resolve("Shelf")
                if (first == "Shelf") shelf.toFile().writeText("notes")
                else shelf.resolve("notes").toFile().writeText("notes")
                val latest = mapOf(next to "story")
                val conflict = assertThrows(RuntimeException::class.java) { sync(folder, latest) }
                assertTrue(conflict.message.orEmpty().contains("Shelf"))
                Files.move(shelf, root.resolve("saved"))
                root.resolve("old").toFile().writeText("reader copy")
                assertThrows(IOException::class.java) {
                    sync(folder, latest) { index ->
                        object : Records by index {
                            override fun record(book: Book) = throw IOException("index unavailable")
                        }
                    }
                }
                assertEquals(0, sync(folder, latest).downloaded)
                assertEquals(Counts(), sync(folder, latest))
                val saved = if (first == "Shelf") "saved" else "saved/notes"
                assertEquals(latest + (saved to "notes") + ("old" to "reader copy"), readerFiles(root))
            }
        }
    }

    @Test fun ignoredMoveTargetStaysUntouchedAcrossAnotherInterruption() {
        val latest = mapOf("third" to "story")
        val ignored = setOf("new")
        for (hasNote in listOf(false, true)) {
            val folder = "Books-$hasNote"
            interruptStagedMove(folder, "new")
            val root = volume.resolve(folder)
            val extra = if (hasNote) mapOf("new" to "notes") else emptyMap()
            if (hasNote) root.resolve("new").toFile().writeText("notes")
            assertThrows(IOException::class.java) {
                sync(folder, latest, ignored = ignored) { index ->
                    object : Records by index {
                        override fun record(book: Book) = throw IOException("before recording staged copy")
                    }
                }
            }
            assertEquals(Counts(moved = 1), sync(folder, latest, ignored = ignored))
            Index(RuntimeEnvironment.getApplication()).use { index ->
                val records = index.bind(volume, folder, "original").records
                assertEquals(mapOf("third" to book("third", "story".toByteArray()).sha256), records.entries())
                assertNull(records.pending)
                assertTrue(records.plannedCreations().isEmpty())
            }
            assertEquals(Counts(), sync(folder, latest, ignored = ignored))
            assertEquals(latest + extra, readerFiles(root))
            sync(folder, emptyMap())
            assertEquals(extra, readerFiles(root))
        }
    }

    @Test fun stagedMoveSurvivesReopeningWithBothNamesReused() {
        interruptStagedMove("Books", "new")
        val root = volume.resolve("Books")
        val old = root.resolve("old")
        val target = root.resolve("new")
        assertFalse(Files.exists(old))
        assertFalse(Files.exists(target))
        old.toFile().writeText("story")
        target.toFile().writeText("reader note")
        assertThrows(IllegalStateException::class.java) { sync("Books", mapOf("new" to "story")) }
        assertEquals("story", old.toFile().readText())
        assertEquals("reader note", target.toFile().readText())
        assertEquals(Counts(moved = 1), sync("Books", mapOf("shelf/story" to "story")))
        assertEquals(Counts(), sync("Books", mapOf("shelf/story" to "story")))
        assertEquals(mapOf("old" to "story", "new" to "reader note", "shelf/story" to "story"),
            readerFiles(root))
    }

    private enum class LegacyMove { NONE, INTENT, INVALIDATED, BOTH_NAMES, RECORDED }

    @Test fun upgradeFromTheOriginalIndexRetainsTrustedBooks() = upgrade(1, LegacyMove.NONE)

    @Test fun upgradeResumesAnInterruptedMoveAndProtectsReusedNames() = upgrade(2, LegacyMove.INVALIDATED)

    @Test fun upgradePreservesBothCopiesWhenTheOldJournalCannotIdentifyTheOwner() =
        upgrade(2, LegacyMove.BOTH_NAMES)

    @Test fun upgradeRecognizesDirectRenamesInTheCombinedJournal() = upgrade(3, LegacyMove.BOTH_NAMES)

    @Test fun upgradeCannotClaimAnUnpublishedTargetAfterItsSourceDisappears() =
        upgrade(2, LegacyMove.INTENT)

    @Test fun upgradeReusesTheRecordedTargetOfACompletedMove() = upgrade(2, LegacyMove.RECORDED)

    @Test fun versionFourCannotClaimAnUnpublishedAddition() {
        val root = Files.createDirectory(volume.resolve("Books"))
        val stage = Files.createTempDirectory(root, ".synanc-")
        val key = root.toString()
        val item = book("new", "story".toByteArray())
        stage.resolve("partial").toFile().writeText("story")
        root.resolve("new").toFile().writeText("story")
        RuntimeEnvironment.getApplication().openOrCreateDatabase("index.sqlite3", 0, null).use { db ->
            db.execSQL("CREATE TABLE folders (root TEXT PRIMARY KEY, library TEXT NOT NULL, stage TEXT NOT NULL)")
            db.execSQL("CREATE TABLE books (root TEXT, path TEXT, sha256 TEXT NOT NULL, PRIMARY KEY (root, path))")
            db.execSQL("CREATE TABLE pending (root TEXT PRIMARY KEY, source TEXT, target TEXT, " +
                "size INTEGER, sha256 TEXT, direct_move INTEGER NOT NULL DEFAULT 0, " +
                "CHECK (source IS NOT NULL OR target IS NOT NULL))")
            db.execSQL("INSERT INTO folders VALUES (?, 'original', ?)", arrayOf(key, stage.fileName.toString()))
            db.execSQL("INSERT INTO pending VALUES (?, NULL, 'new', 5, ?, 0)", arrayOf(key, item.sha256))
            db.version = 4
        }
        val files = mapOf("new" to "story")
        repeat(2) { assertThrows(IllegalStateException::class.java) { sync("Books", files) } }
        Files.move(root.resolve("new"), root.resolve("saved"))
        assertEquals(Counts(downloaded = 1), sync("Books", files))
        sync("Books", emptyMap())
        assertEquals(mapOf("saved" to "story"), readerFiles(root))
    }

    @Test fun recoveryOfAnOlderJournalCanItselfBeInterrupted() =
        upgrade(2, LegacyMove.INTENT, interrupt = true)

    @Test fun recoveringAnOlderRecordedMoveSurvivesASecondInterruption() =
        upgrade(2, LegacyMove.RECORDED, interrupt = true)

    private fun upgrade(version: Int, move: LegacyMove, interrupt: Boolean = false) {
        val context = RuntimeEnvironment.getApplication()
        val root = Files.createDirectory(volume.resolve("Books"))
        val stage = Files.createTempDirectory(root, ".synanc-")
        val target = book("new", "story".toByteArray())
        root.resolve("keep").toFile().writeText("story")
        root.resolve("gone").toFile().writeText("reader only")
        context.openOrCreateDatabase("index.sqlite3", 0, null).use { db ->
            db.execSQL("CREATE TABLE folders (root TEXT PRIMARY KEY, library TEXT NOT NULL, stage TEXT NOT NULL)")
            db.execSQL("CREATE TABLE books (root TEXT, path TEXT, sha256 TEXT NOT NULL, PRIMARY KEY (root, path))")
            val key = root.toString()
            db.execSQL("INSERT INTO folders VALUES (?, 'original', ?)", arrayOf(key, stage.fileName.toString()))
            db.execSQL("INSERT INTO books VALUES (?, 'keep', ?)", arrayOf(key, target.sha256))
            if (version < 3) db.execSQL("INSERT INTO books VALUES (?, 'gone', '')", arrayOf(key))
            if (version >= 2) {
                if (move == LegacyMove.BOTH_NAMES || move == LegacyMove.INVALIDATED) {
                    root.resolve("old").toFile().writeText("story")
                }
                if (move != LegacyMove.INVALIDATED) root.resolve("new").toFile().writeText("story")
                val oldDigest = if (move == LegacyMove.INTENT) target.sha256 else ""
                db.execSQL("INSERT INTO books VALUES (?, 'old', ?)", arrayOf(key, oldDigest))
                val values = arrayOf(key, target.sha256)
                if (move == LegacyMove.RECORDED) db.execSQL("INSERT INTO books VALUES (?, 'new', ?)", values)
                if (version == 2) {
                    db.execSQL("CREATE TABLE moves (root TEXT PRIMARY KEY, source TEXT NOT NULL, " +
                        "target TEXT NOT NULL, size INTEGER NOT NULL, sha256 TEXT NOT NULL)")
                    db.execSQL("INSERT INTO moves VALUES (?, 'old', 'new', 5, ?)", values)
                } else {
                    db.execSQL("CREATE TABLE pending (root TEXT PRIMARY KEY, source TEXT, target TEXT, " +
                        "size INTEGER, sha256 TEXT, CHECK (source IS NOT NULL OR target IS NOT NULL))")
                    db.execSQL("INSERT INTO pending VALUES (?, 'old', 'new', 5, ?)", values)
                }
            }
            db.version = version
        }
        val books = mutableMapOf("keep" to "story")
        val finishMove = move == LegacyMove.INVALIDATED || move == LegacyMove.RECORDED
        if (move == LegacyMove.INVALIDATED) books["new"] = "story"
        if (move == LegacyMove.RECORDED) books["third"] = "story"
        if (interrupt) {
            for (after in listOf(false, true)) {
                val failure = assertThrows(IOException::class.java) {
                    sync("Books", books) { stopAtCommit(it, after) }
                }
                assertEquals(if (after) "after commit" else "before commit", failure.message)
            }
        }
        assertEquals(if (finishMove) Counts(moved = 1) else Counts(), sync("Books", books))
        assertEquals(Counts(), sync("Books", books))
        val copies = when (move) {
            LegacyMove.BOTH_NAMES -> mapOf("old" to "story", "new" to "story")
            LegacyMove.INTENT -> mapOf("new" to "story")
            else -> emptyMap()
        }
        assertEquals(books + copies + ("gone" to "reader only"), readerFiles(root))
    }

    @Test fun bothIndexesRequireExistingRowsAndOnePendingChange() {
        Index(RuntimeEnvironment.getApplication()).use { index ->
            val destination = index.bind(volume, "Books", "original")
            val item = book("book", "story".toByteArray())
            for (records in listOf(MemoryRecords(), destination.records)) {
                records.invalidate(item.path)
                records.restoreInvalidated(item)
                assertTrue(records.entries().isEmpty())
                for (change in listOf(PendingRemoval(item.path), PendingMove("old", item), PendingAddition(item))) {
                    records.pending = change
                    assertThrows(RuntimeException::class.java) { records.pending = PendingRemoval("other") }
                    assertEquals(change, records.pending)
                    records.pending = null
                    assertNull(records.pending)
                }
            }
        }
    }
}
