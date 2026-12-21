package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IndexTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume get() = temp.root.toPath().toRealPath()

    private fun sync(
        folder: String,
        files: Map<String, String>,
        library: String = "original",
        wrap: (Records) -> Records = { it },
    ): Counts {
        val books = files.map { (path, text) -> book(path, text.toByteArray()) }
        return Index(RuntimeEnvironment.getApplication()).use { index ->
            val bound = index.bind(volume, folder, library)
            val destination = Destination(bound.root, bound.stage, wrap(bound.records))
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

    @Test fun upgradeFromTheOriginalIndexRetainsTrustedBooks() = upgrade(1)

    @Test fun upgradeResumesAnInterruptedMoveAndProtectsReusedNames() = upgrade(2)

    private fun upgrade(version: Int) {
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
            db.execSQL("INSERT INTO books VALUES (?, 'gone', '')", arrayOf(key))
            if (version == 2) {
                root.resolve("old").toFile().writeText("story")
                db.execSQL("CREATE TABLE moves (root TEXT PRIMARY KEY, source TEXT NOT NULL, " +
                    "target TEXT NOT NULL, size INTEGER NOT NULL, sha256 TEXT NOT NULL)")
                db.execSQL("INSERT INTO books VALUES (?, 'old', '')", arrayOf(key))
                db.execSQL("INSERT INTO moves VALUES (?, 'old', 'new', 5, ?)", arrayOf(key, target.sha256))
            }
            db.version = version
        }
        val books = mutableMapOf("keep" to "story")
        if (version == 2) books["new"] = "story"
        assertEquals(Counts(moved = version - 1), sync("Books", books))
        assertEquals(Counts(), sync("Books", books))
        assertEquals(books + ("gone" to "reader only"), readerFiles(root))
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
