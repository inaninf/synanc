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
