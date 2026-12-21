package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IndexTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume get() = temp.root.toPath().toRealPath()

    private fun sync(folder: String, files: Map<String, String>, library: String = "original"): Counts {
        val books = files.map { (path, text) -> book(path, text.toByteArray()) }
        return Index(RuntimeEnvironment.getApplication()).use { index ->
            val destination = index.bind(volume, folder, library)
            destination.synchronize(Manifest(library, books, emptySet()), false, {
                files.getValue(it.path).byteInputStream()
            }, {}, {})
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
            it.bind(volume, "Books", "original").stage
        }
        Files.move(stage, volume.resolve("old-stage"))
        assertEquals(Counts(adopted = 1), sync("Books", files))
        assertEquals(Counts(), sync("Books", files))
    }
}
