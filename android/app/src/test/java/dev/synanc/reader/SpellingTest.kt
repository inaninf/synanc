package dev.synanc.reader

import com.google.common.jimfs.Configuration
import com.google.common.jimfs.Jimfs
import com.google.common.jimfs.PathNormalization.CASE_FOLD_ASCII
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlin.io.path.readText

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SpellingTest {
    private fun onCard(insensitive: Boolean = true, test: (Path) -> Unit) {
        val config = Configuration.unix().toBuilder()
        if (insensitive) config.setNameCanonicalNormalization(CASE_FOLD_ASCII)
        Jimfs.newFileSystem(config.build()).use { fs -> test(Files.createDirectory(fs.getPath("/card"))) }
    }

    private fun Path.openIndex(use: (Destination) -> Unit) {
        Index(RuntimeEnvironment.getApplication()).use { use(it.bind(this, "Books", "library")) }
    }

    private fun Path.sync(name: String, text: String, interrupt: Boolean = false) {
        val item = book(name, text.toByteArray())
        val manifest = Manifest("library", listOf(item), emptySet())
        openIndex { bound ->
            val records = object : Records by bound.records {
                override fun record(book: Book) {
                    bound.records.record(book)
                    if (interrupt && book == item) throw IOException("after publication")
                }
            }
            val destination = Destination(bound.root, bound.stage, records)
            fun run() = destination.synchronize(manifest, false, { text.byteInputStream() }, {}, {})
            if (interrupt) {
                val failure = assertThrows(IOException::class.java) { run() }
                assertEquals("after publication", failure.message)
            } else run()
            assertEquals(text, bound.root.resolve(name).readText())
        }
    }

    private fun Path.interruptAddition(name: String) = openIndex { bound ->
        val item = book(name, "story".toByteArray())
        val destination = Destination(bound.root, bound.stage, stopAfterIntent(bound.records))
        val failure = assertThrows(IOException::class.java) {
            destination.synchronize(Manifest("library", listOf(item), emptySet()), false,
                { "story".byteInputStream() }, {}, {})
        }
        assertEquals("after intent", failure.message)
    }

    @Test fun translatedNamesAlsoRespectTheCardsCaseRules() = onCard { card ->
        val files = listOf("Shelf:/one", "shelf\uff1a/two").map { book(it, byteArrayOf()) }
        card.openIndex { destination ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                destination.synchronize(Manifest("library", files, emptySet()), false,
                    { error("unexpected download") }, {}, {})
            }
            assertTrue(error.message.orEmpty().contains("Shelf:"))
            assertTrue(error.message.orEmpty().contains("shelf\uff1a"))
            assertTrue(destination.records.plannedCreations().isEmpty())
        }
    }

    @Test fun migrationRecognizesTheIndexedOriginalAfterACaseChange() = onCard { card ->
        val original = "Book?"
        val bytes = "story".toByteArray()
        card.openIndex { destination ->
            Files.write(destination.root.resolve(original), bytes)
            destination.records.record(book(original, bytes))
        }
        card.openIndex { destination ->
            val request = Manifest("library", listOf(book("book?", bytes)), emptySet())
            val counts = destination.synchronize(request, false, { error("unexpected download") }, {}, {})
            assertEquals(Counts(moved = 1), counts)
            assertFalse(Files.exists(destination.root.resolve(original)))
            assertEquals("story", destination.root.resolve("book\uff1f").readText())
            assertEquals(setOf("book\uff1f"), destination.records.entries().keys)
        }
    }

    @Test fun retryAndRollbackAfterCaseOnlyRenames() {
        for (interruptFirst in listOf(false, true)) for (rollback in listOf(false, true)) {
            onCard { card ->
                val old = "A/Book.epub"
                val new = "a/book.epub"
                card.sync(old, "old", interruptFirst)
                val note = Files.write(card.resolve("Books/A/notes"), "mine".toByteArray())
                card.sync(new, "new", interrupt = true)
                val (name, text) = if (rollback) old to "old" else new to "new"
                card.sync(name, text)
                card.openIndex { destination ->
                    destination.synchronize(Manifest("library", emptyList(), emptySet()), false,
                        { error("unexpected download") }, {}, {})
                    assertFalse(Files.exists(destination.root.resolve(name)))
                    assertTrue(destination.records.entries().isEmpty())
                    assertTrue(destination.records.plannedCreations().isEmpty())
                }
                assertEquals("mine", note.readText())
            }
        }
    }

    @Test fun bothSpellingsFromAnOlderIndexRequireVerificationBeforeReuse() = onCard { card ->
        card.sync("Book", "old")
        card.openIndex { destination ->
            Files.write(destination.root.resolve("book"), "new".toByteArray())
            destination.records.record(book("book", "new".toByteArray()))
        }
        card.sync("Book", "old")
        card.sync("book", "new")
    }

    @Test fun anInterruptedReleaseCannotLeaveAnOlderAliasOwningANewFile() {
        for (next in listOf("Book", "Book/chapter")) for (restore in listOf(false, true)) {
            onCard { card ->
                card.sync("Book", "story")
                card.openIndex { bound ->
                    bound.records.record(book("book", "earlier".toByteArray()))
                    Files.delete(bound.root.resolve("Book"))
                    val stopped = stopAtCommit(bound.records, after = true)
                    val destination = Destination(bound.root, bound.stage, stopped)
                    val change = Manifest("library", listOf(book(next, "new".toByteArray())), emptySet())
                    val failure = assertThrows(IOException::class.java) {
                        destination.synchronize(change, false, { error("unexpected download") }, {}, {})
                    }
                    assertEquals("after commit", failure.message)
                }
                val note = Files.write(card.resolve("Books/Book"), "mine".toByteArray(), CREATE_NEW)
                if (restore) {
                    assertThrows(IllegalStateException::class.java) { card.sync("Book", "story") }
                    assertEquals("mine", note.readText())
                }
                card.openIndex { bound ->
                    val empty = Manifest("library", emptyList(), emptySet())
                    val counts = bound.synchronize(empty, false, { error("unexpected download") }, {}, {})
                    assertEquals(Counts(), counts)
                    assertEquals("mine", note.readText())
                    assertTrue(bound.records.entries().isEmpty())
                }
            }
        }
    }

    @Test fun aStagedRemovalFromAnOlderIndexCanLeaveAnotherSpellingBehind() = onCard { card ->
        card.sync("Book", "old")
        card.openIndex { destination ->
            destination.records.record(book("book", "new".toByteArray()))
            destination.records.pending = PendingRemoval("Book")
            Files.move(destination.root.resolve("Book"), destination.retired)
        }
        card.sync("book", "new")
    }

    @Test fun equivalentUnicodeCaseKeysCanStillBeSeparateFiles() = onCard { card ->
        card.sync("Stra\u00dfe", "old")
        card.sync("Strasse", "new", interrupt = true)
        assertEquals("old", card.resolve("Books/Stra\u00dfe").readText())
        card.sync("Strasse", "new")
        assertFalse(Files.exists(card.resolve("Books/Stra\u00dfe")))
    }

    @Test fun aMissingIndexedBookIsRestoredBesideADistinctSpelling() = onCard { card ->
        val old = "Stra\u00dfe"
        val current = "Strasse"
        card.sync(old, "old")
        card.openIndex { it.records.record(book(current, "new".toByteArray())) }
        card.sync(current, "new")
        assertFalse(Files.exists(card.resolve("Books/$old")))
    }

    @Test fun retiringTwoAliasesBesideADistinctSpellingCannotDeleteAReaderFile() = onCard { card ->
        val source = "Stra\u00dfe"
        val other = "Strasse"
        card.sync(source, "old")
        card.openIndex { bound ->
            bound.records.record(book("stra\u00dfe", "earlier".toByteArray()))
            val records = object : Records by bound.records {
                override var pending: PendingChange?
                    get() = bound.records.pending
                    set(value) {
                        val removed = pending is PendingRemoval && value == null
                        bound.records.pending = value
                        if (removed) throw IOException("after removal")
                    }
            }
            val destination = Destination(bound.root, bound.stage, records)
            val manifest = Manifest("library", listOf(book(other, "new".toByteArray())), emptySet())
            val failure = assertThrows(IOException::class.java) {
                destination.synchronize(manifest, false, { "new".byteInputStream() }, {}, {})
            }
            assertEquals("after removal", failure.message)
        }
        val note = Files.write(card.resolve("Books/$source"), "mine".toByteArray(), CREATE_NEW)
        repeat(2) { card.sync(other, "new") }
        assertEquals("mine", note.readText())
        card.openIndex { assertEquals(setOf(other), it.records.entries().keys) }
    }

    @Test fun staleAliasesCannotRetireAReaderFileAtAVacatedName() {
        val moved = book("other", "old".toByteArray())
        for (moving in listOf(false, true)) for (forgotSource in listOf(false, true)) {
            onCard { card ->
                card.sync("Book", "old")
                card.openIndex { destination ->
                    val records = destination.records
                    records.record(book("book", "earlier".toByteArray()))
                    records.pending = if (moving) PendingMove("Book", moved) else PendingRemoval("Book")
                    val source = destination.root.resolve("Book")
                    Files.move(source, if (moving) destination.moving else destination.retired)
                    if (forgotSource) records.forget("Book")
                    Files.write(source, "reader-only".toByteArray())
                }
                val files = if (moving) listOf(moved) else emptyList()
                repeat(2) {
                    card.openIndex { destination ->
                        destination.synchronize(Manifest("library", files, emptySet()), false,
                            { error("unexpected download") }, {}, {})
                        assertEquals("reader-only", destination.root.resolve("book").readText())
                        if (moving) assertEquals("old", destination.root.resolve("other").readText())
                    }
                }
            }
        }
    }

    @Test fun recoveryKeepsOwnershipOfADistinctFileWithTheSameCaseKey() = onCard { card ->
        val source = "Stra\u00dfe"
        val other = "Strasse"
        card.sync(source, "old")
        card.openIndex { destination ->
            Files.write(destination.root.resolve(other), "other".toByteArray())
            destination.records.record(book(other, "other".toByteArray()))
            destination.records.pending = PendingRemoval(source)
            Files.move(destination.root.resolve(source), destination.retired)
            Files.write(destination.root.resolve(source), "mine".toByteArray())
        }
        card.openIndex { destination ->
            destination.synchronize(Manifest("library", emptyList(), emptySet()), false,
                { error("unexpected download") }, {}, {})
            assertEquals("mine", destination.root.resolve(source).readText())
            assertFalse(Files.exists(destination.root.resolve(other)))
        }
    }

    @Test fun finishingARemovalDoesNotBlockAnAlreadyInstalledDistinctSpelling() = onCard { card ->
        val source = "Stra\u00dfe"
        val other = "Strasse"
        card.sync(source, "old")
        card.openIndex { destination ->
            Files.write(destination.root.resolve(other), "new".toByteArray())
            destination.records.record(book(other, "new".toByteArray()))
            destination.records.pending = PendingRemoval(source)
            Files.move(destination.root.resolve(source), destination.retired)
        }
        card.sync(other, "new")
        assertFalse(Files.exists(card.resolve("Books/$source")))
    }

    @Test fun anInterruptedAdditionDoesNotBlockAdoptingADistinctExistingBook() = onCard { card ->
        val other = book("Strasse", "existing".toByteArray())
        card.openIndex { Files.write(it.root.resolve(other.path), "existing".toByteArray()) }
        card.interruptAddition("Stra\u00dfe")
        card.openIndex { bound ->
            val counts = bound.synchronize(Manifest("library", listOf(other), emptySet()), false,
                { error("should adopt the existing book") }, {}, {})
            assertEquals(Counts(adopted = 1), counts)
            assertEquals(setOf(other.path), bound.records.entries().keys)
        }
    }

    @Test fun eachDistinctVacancyStaysProtectedThroughRepeatedFailures() = onCard { card ->
        card.interruptAddition("Stra\u00dfe")
        card.interruptAddition("Strasse")
        val note = Files.write(card.resolve("Books/Strasse"), "mine".toByteArray())
        assertThrows(IllegalStateException::class.java) { card.sync("Strasse", "new") }
        assertEquals("mine", note.readText())
    }

    @Test fun aDistinctParentCanBeAFileWhileTheOtherSpellingIsADirectory() {
        val folder = "Stra\u00dfe/book"
        val file = "Strasse"
        for ((old, next) in listOf(folder to file, file to folder)) {
            onCard { card ->
                card.sync(old, "original")
                card.interruptAddition(next)
                card.sync(old, "original")
                card.sync(next, "replacement")
                assertFalse(Files.exists(card.resolve("Books/$old")))
                card.openIndex { assertEquals(setOf(next), it.records.entries().keys) }
            }
        }
    }

    @Test fun aRealFolderConflictStillStopsSyncUnderAnotherSpelling() {
        for ((old, next) in listOf("Book" to "book/chapter", "Book/chapter" to "book")) {
            onCard { card ->
                card.sync(old, "story")
                assertThrows(IllegalArgumentException::class.java) { card.sync(next, "replacement") }
                assertEquals("story", card.resolve("Books/$old").readText())
                card.openIndex { assertEquals(setOf(old), it.records.entries().keys) }
            }
        }
    }

    @Test fun aFileBlockingAnObsoleteReservationDoesNotBlockADistinctBook() = onCard { card ->
        card.interruptAddition("Stra\u00dfe/book")
        val parent = card.resolve("Books/Stra\u00dfe")
        Files.delete(parent)
        Files.write(parent, "reader note".toByteArray())
        val folder = Files.createDirectory(card.resolve("Books/Strasse"))
        Files.write(folder.resolve("book"), "existing".toByteArray())
        card.sync("Strasse/book", "existing")
        assertEquals("reader note", parent.readText())
    }

    @Test fun anUpgradeKeepsAnOlderReservationForTheWholeCaseGroup() = onCard { card ->
        val root = Files.createDirectory(card.resolve("Books"))
        val stage = Files.createTempDirectory(root, ".synanc-")
        val key = root.toString()
        RuntimeEnvironment.getApplication().openOrCreateDatabase("index.sqlite3", 0, null).use { db ->
            db.execSQL("CREATE TABLE folders (root TEXT PRIMARY KEY, library TEXT NOT NULL, stage TEXT NOT NULL)")
            db.execSQL("CREATE TABLE books (root TEXT, path TEXT, sha256 TEXT NOT NULL, PRIMARY KEY (root, path))")
            db.execSQL("CREATE TABLE pending (root TEXT PRIMARY KEY, source TEXT, target TEXT, " +
                "size INTEGER, sha256 TEXT, direct_move INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE creations (root TEXT, path TEXT, PRIMARY KEY (root, path))")
            db.execSQL("INSERT INTO folders VALUES (?, 'library', ?)", arrayOf(key, stage.fileName.toString()))
            db.execSQL("INSERT INTO creations VALUES (?, ?)", arrayOf(key, "Stra\u00dfe"))
            db.version = 5
        }
        val note = Files.write(root.resolve("Strasse"), "mine".toByteArray())
        repeat(2) { assertThrows(IllegalStateException::class.java) { card.sync("Strasse", "new") } }
        assertEquals("mine", note.readText())
        Files.move(note, root.resolve("saved"))
        card.sync("Strasse", "new")
        card.openIndex { assertTrue(it.records.plannedCreations().isEmpty()) }
    }

    @Test fun aStagedMoveCanBypassAnOccupiedDistinctOldSpelling() = onCard { card ->
        card.sync("old", "story")
        val target = book("Stra\u00dfe", "story".toByteArray())
        card.openIndex { bound ->
            val records = object : Records by bound.records {
                override fun forget(path: String) = throw IOException("after staging")
            }
            val destination = Destination(bound.root, bound.stage, records)
            val failure = assertThrows(IOException::class.java) {
                destination.synchronize(Manifest("library", listOf(target), emptySet()), false,
                    { error("unexpected download") }, {}, {})
            }
            assertEquals("after staging", failure.message)
        }
        val note = Files.write(card.resolve("Books/${target.path}"), "mine".toByteArray(), CREATE_NEW)
        card.openIndex { bound ->
            val latest = Manifest("library", listOf(target.copy(path = "Strasse")), emptySet())
            val counts = bound.synchronize(latest, false, { error("unexpected download") }, {}, {})
            assertEquals(Counts(moved = 1), counts)
            assertEquals("story", bound.root.resolve("Strasse").readText())
            assertEquals("mine", note.readText())
        }
    }

    @Test fun aPlannedCreationCannotClaimAnUnrelatedFileUnderAnotherSpelling() = onCard { card ->
        card.openIndex { it.records.planCreations(listOf("Book")) }
        val note = Files.write(card.resolve("Books/Book"), "mine".toByteArray())
        assertThrows(IllegalStateException::class.java) { card.sync("book", "new") }
        assertEquals("mine", note.readText())
    }

    @Test fun distinctNamesRemainIndependentOnCaseSensitiveStorage() = onCard(insensitive = false) { card ->
        card.sync("Book", "old")
        card.sync("book", "new", interrupt = true)
        assertEquals("old", card.resolve("Books/Book").readText())
        card.sync("Book", "old")
        assertFalse(Files.exists(card.resolve("Books/book")))
    }
}
