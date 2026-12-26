package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.FileSystemException
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ReaderNamesTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("Books").toPath() }
    private val stage by lazy { Files.createTempDirectory(root, ".synanc-") }
    private val records = MemoryRecords()
    private val downloads = mutableListOf<String>()
    private val source = "Shelf: 1/Title: One?.epub"
    private val local = "Shelf\uff1a 1/Title\uff1a One\uff1f.epub"

    private fun put(name: String, text: String) {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }

    private fun sync(
        files: Map<String, String>,
        ignored: Set<String> = emptySet(),
        recheck: Boolean = false,
    ): Counts {
        val books = files.map { (name, data) -> book(name, data.toByteArray()) }
        downloads.clear()
        return Destination(root, stage, records).synchronize(Manifest("library", books, ignored), recheck, {
            downloads.add(it.path)
            files.getValue(it.path).byteInputStream()
        }, {}, {})
    }

    @Test fun translatedPathsSurviveUpdatesMovesIgnoresAndRemoval() {
        val files = mapOf(source to "one")
        assertEquals(Counts(downloaded = 1), sync(files))
        assertEquals(listOf(source), downloads)
        assertEquals(mapOf(local to "one"), readerFiles(root))
        assertEquals(Counts(), sync(files))
        assertEquals(Counts(), sync(files, recheck = true))
        assertEquals(Counts(downloaded = 1), sync(mapOf(source to "two")))
        assertEquals("two", root.resolve(local).readText())
        val moved = mapOf("New*/Other|.epub" to "two")
        assertEquals(Counts(moved = 1), sync(moved))
        assertEquals(Counts(), sync(emptyMap(), moved.keys))
        assertEquals(mapOf("New\uff0a/Other\uff5c.epub" to "two"), readerFiles(root))
        assertEquals(Counts(adopted = 1), sync(moved))
        assertEquals(Counts(removed = 1), sync(emptyMap()))
        assertTrue(readerFiles(root).isEmpty())
    }

    @Test fun allRestrictedCharactersHaveDistinctReadableReplacementsInEitherComponent() {
        val punctuation = "\"*:<>?\\|".zip("\uff02\uff0a\uff1a\uff1c\uff1e\uff1f\uff3c\uff5c")
        val controls = ('\u0001'..'\u001f').zip('\u2401'..'\u241f') + ('\u007f' to '\u2421')
        val cases = punctuation + controls + ('!' to '!') + ('%' to '%') + ('\u65e5' to '\u65e5')
        val files = cases.associate { (c, _) -> "Shelf$c/Title$c.epub" to c.code.toString() }
        val expected = cases.associate { (c, safe) -> "Shelf$safe/Title$safe.epub" to c.code.toString() }
        assertEquals(cases.size, sync(files).downloaded)
        assertEquals(expected, readerFiles(root))
        assertEquals(Counts(), sync(files))
    }

    @Test fun collisionsFailBeforeRecoveryEvenForDifferentBooksInTwoMappedFolders() {
        val interrupted = PendingAddition(book("old", "data".toByteArray()))
        records.pending = interrupted
        stage.resolve("partial").writeText("data")
        for ((a, b) in listOf(
            source to local,
            "Shelf:/One" to "Shelf\uff1a/Two",
            "Part:" to "Part\uff1a/Two",
        )) {
            for (names in listOf(listOf(a, b), listOf(b, a))) {
                val files = (listOf("first") + names).associateWith { "book" }
                assertThrows(IllegalArgumentException::class.java) { sync(files) }
                assertTrue(downloads.isEmpty())
                assertEquals(interrupted, records.pending)
                assertEquals("data", stage.resolve("partial").readText())
            }
        }
    }

    @Test fun cannotUseAnIgnoredNameAsAnotherBooksTranslation() {
        for ((listed, ignored) in listOf(source to local, local to source)) {
            assertThrows(IllegalArgumentException::class.java) { sync(mapOf(listed to "a"), setOf(ignored)) }
            assertTrue(downloads.isEmpty())
        }
    }

    @Test fun preexistingTranslationMustMatchBeforeAnyDownloads() {
        put(local, "different")
        val files = mapOf("first" to "first", source to "new bytes")
        val problem = assertThrows(IllegalStateException::class.java) { sync(files) }
        assertTrue(problem.message.orEmpty().contains(local))
        assertTrue(downloads.isEmpty())
        assertEquals(mapOf(local to "different"), readerFiles(root))
        assertTrue(records.entries().isEmpty())
        put(local, "new bytes")
        assertEquals(Counts(adopted = 1, downloaded = 1), sync(files))
        assertEquals(listOf("first"), downloads)
    }

    @Test fun checkUtf8BytesAfterTranslationBeforeStartingAnyTransfer() {
        val fits = ":".repeat(85)
        val tooLong = fits + "x"
        assertThrows(FileSystemException::class.java) {
            sync(mapOf("first" to "1", "$tooLong/book" to "2"))
        }
        assertTrue(downloads.isEmpty())
        assertEquals(Counts(downloaded = 1), sync(mapOf(fits to "story")))
        assertEquals("story", root.resolve("\uff1a".repeat(85)).readText())
    }
}
