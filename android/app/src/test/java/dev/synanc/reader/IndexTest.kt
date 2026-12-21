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

    @Test fun stagedMoveSurvivesReopeningWithBothNamesReused() {
        sync("Books", mapOf("old" to "story"))
        assertThrows(IOException::class.java) {
            sync("Books", mapOf("new" to "story")) { index ->
                object : Records by index {
                    override fun forget(path: String) = throw IOException("index unavailable")
                }
            }
        }
        val root = volume.resolve("Books")
        val old = root.resolve("old")
        val target = root.resolve("new")
        assertFalse(Files.exists(old))
        assertFalse(Files.exists(target))
        old.toFile().writeText("story")
        target.toFile().writeText("reader note")
        assertThrows(IllegalStateException::class.java) { sync("Books", emptyMap()) }
        assertEquals("story", old.toFile().readText())
        assertEquals("reader note", target.toFile().readText())
        Files.move(target, root.resolve("saved"))
        assertEquals(Counts(moved = 1), sync("Books", mapOf("shelf/story" to "story")))
        assertEquals(Counts(), sync("Books", mapOf("shelf/story" to "story")))
        assertEquals(mapOf("old" to "story", "saved" to "reader note", "shelf/story" to "story"),
            readerFiles(root))
    }

    @Test fun upgradeFromTheOriginalIndexRetainsTrustedBooks() = upgrade(1)

    @Test fun upgradeResumesAnInterruptedMoveAndProtectsReusedNames() = upgrade(2)

    @Test fun upgradePreservesBothCopiesWhenTheOldJournalCannotIdentifyTheOwner() =
        upgrade(2, bothNames = true)

    @Test fun upgradeRecognizesDirectRenamesInTheCombinedJournal() = upgrade(3, bothNames = true)

    private fun upgrade(version: Int, bothNames: Boolean = false) {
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
                root.resolve("old").toFile().writeText("story")
                if (bothNames) root.resolve("new").toFile().writeText("story")
                db.execSQL("INSERT INTO books VALUES (?, 'old', '')", arrayOf(key))
                val values = arrayOf(key, target.sha256)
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
        val finishMove = version >= 2 && !bothNames
        if (finishMove) books["new"] = "story"
        assertEquals(if (finishMove) Counts(moved = 1) else Counts(), sync("Books", books))
        assertEquals(Counts(), sync("Books", books))
        val copies = if (bothNames) mapOf("old" to "story", "new" to "story") else emptyMap()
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
