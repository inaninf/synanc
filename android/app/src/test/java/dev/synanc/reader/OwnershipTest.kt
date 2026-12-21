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
class OwnershipTest {
    @get:Rule val temp = TemporaryFolder()

    private inner class Reader(private val folder: String) {
        private val volume = temp.root.toPath().toRealPath()
        val root = volume.resolve(folder)

        // Reopen SQLite on every attempt, including retries after a failed transaction.
        fun sync(
            files: Map<String, String>,
            wrap: (Records) -> Records = { it },
            fetch: (String) -> Unit = {},
        ): Counts {
            val books = files.map { (name, text) -> book(name, text.toByteArray()) }
            return Index(RuntimeEnvironment.getApplication()).use { index ->
                val bound = index.bind(volume, folder, "lib")
                val destination = Destination(root, bound.stage, wrap(bound.records))
                val counts = destination.synchronize(Manifest("lib", books, emptySet()), false, {
                    fetch(it.path)
                    files.getValue(it.path).byteInputStream()
                }, {}, {})
                assertEquals(books.associate { it.path to it.sha256 }, bound.records.entries())
                assertNull(bound.records.pending)
                assertTrue(bound.records.plannedCreations().isEmpty())
                counts
            }
        }

        fun saveConflict(error: IllegalStateException, remaining: MutableMap<String, String>) {
            val name = remaining.keys.singleOrNull { error.message.orEmpty().contains(root.resolve(it).toString()) }
                ?: throw AssertionError("Expected a conflict at one of ${remaining.keys}", error)
            val path = root.resolve(name)
            assertEquals(remaining.remove(name), path.toFile().readText())
            Files.move(path, root.resolve("saved-$name"))
        }

        fun checkCleanup(files: Map<String, String>, notes: Map<String, String>) {
            val saved = notes.mapKeys { (name, _) -> "saved-$name" }
            assertEquals(files + saved, readerFiles(root))
            assertEquals(Counts(), sync(files))
            // Even an identical copy must survive a later removal of every managed book.
            sync(emptyMap())
            assertEquals(saved, readerFiles(root))
        }
    }

    @Test fun everyQueuedMoveProtectsItsTargetEvenIfALaterDownloadFails() {
        val batch = mapOf("b" to "story", "d" to "tale", "z" to "other")
        for (drop in listOf(false, true)) {
            for (b in listOf(null, "notes", "story")) for (d in listOf(null, "annotation", "tale")) {
                val reader = Reader("Books-$drop-$b-$d")
                reader.sync(mapOf("a" to "story", "c" to "tale"))
                val notes = buildMap {
                    if (b != null) put("b", b)
                    if (d != null) put("d", d)
                }
                val remaining = notes.toMutableMap()
                var first = true
                while (true) {
                    try {
                        reader.sync(batch) { path ->
                            assertEquals("z", path)
                            if (first) {
                                for ((name, text) in notes) reader.root.resolve(name).toFile().writeText(text)
                                if (drop) throw IOException("disconnected")
                            }
                        }
                        break
                    } catch (error: IOException) {
                        if (!first || !drop || error.message != "disconnected") throw error
                    } catch (error: IllegalStateException) {
                        reader.saveConflict(error, remaining)
                    }
                    first = false
                }
                assertTrue(remaining.isEmpty())
                reader.checkCleanup(batch, notes)
            }
        }
    }

    private fun Reader.resolveConflict(files: Map<String, String>, note: String): Counts {
        val path = root.resolve("new")
        repeat(2) {
            val conflict = assertThrows(IllegalStateException::class.java) {
                sync(files) { throw AssertionError("Download before conflict resolution") }
            }
            assertTrue(conflict.message.orEmpty().contains(path.toString()))
            assertEquals(note, path.toFile().readText())
        }
        Files.move(path, root.resolve("saved-new"))
        val counts = sync(files)
        checkCleanup(files, mapOf("new" to note))
        return counts
    }

    @Test fun interruptedReplanningProtectsTheTargetOnBothSidesOfCommit() {
        val renamed = mapOf("new" to "story")
        for (after in listOf(false, true)) for (text in listOf("story", "reader note")) {
            val reader = Reader("Books-$after-$text")
            reader.sync(mapOf("old" to "story"))
            assertThrows(IOException::class.java) { reader.sync(renamed, ::stopAfterIntent) }
            val failure = assertThrows(IOException::class.java) {
                reader.sync(renamed, { stopAtCommit(it, after) })
            }
            assertEquals(if (after) "after commit" else "before commit", failure.message)
            reader.root.resolve("new").toFile().writeText(text)
            assertEquals(Counts(moved = 1), reader.resolveConflict(renamed, text))
        }
    }

    @Test fun revertingToAMissingSourceProtectsItAcrossASecondInterruption() {
        val original = mapOf("new" to "story")
        val renamed = mapOf("other" to "story")
        val reader = Reader("Books")
        reader.sync(original)
        assertThrows(IOException::class.java) { reader.sync(renamed, ::stopAfterIntent) }
        val path = reader.root.resolve("new")
        Files.move(path, reader.root.resolve("aside"))
        assertThrows(IOException::class.java) {
            reader.sync(original, { stopAtCommit(it, after = true) })
        }
        path.toFile().writeText("reader note")
        assertThrows(IllegalStateException::class.java) { reader.sync(original) }
        assertEquals("reader note", path.toFile().readText())
        Files.move(path, reader.root.resolve("saved"))
        assertEquals(Counts(downloaded = 1), reader.sync(original))
        reader.sync(emptyMap())
        assertEquals(mapOf("aside" to "story", "saved" to "reader note"), readerFiles(reader.root))
    }

    @Test fun aFirstSyncReplacementCanStillResumeAfterAnInterruptedAddition() {
        val reader = Reader("Books")
        Files.createDirectory(reader.root)
        reader.root.resolve("edition").toFile().writeText("previous")
        reader.root.resolve("match").toFile().writeText("adopt")
        val files = mapOf("edition" to "revised", "match" to "adopt", "new" to "added")
        assertThrows(IOException::class.java) { reader.sync(files, ::stopAfterIntent) }
        assertEquals("previous", reader.root.resolve("edition").toFile().readText())
        assertEquals(Counts(downloaded = 2, adopted = 1), reader.sync(files))
        reader.checkCleanup(files, emptyMap())
    }

    private enum class Arrival { DURING_FETCH, FAILED_FETCH, AFTER_INTENT }

    @Test fun lateArrivalsAtAnEmptyDownloadTargetSurviveRetries() {
        val previous = mapOf("old" to "first")
        val files = previous + ("new" to "story")
        for (arrival in Arrival.entries) for (text in listOf("reader note", "story")) {
            val reader = Reader("Books-$arrival-$text")
            reader.sync(previous)
            val path = reader.root.resolve("new").toFile()
            when (arrival) {
                Arrival.DURING_FETCH -> assertThrows(IllegalStateException::class.java) {
                    reader.sync(files) { path.writeText(text) }
                }
                Arrival.FAILED_FETCH -> assertThrows(IOException::class.java) {
                    reader.sync(files) {
                        path.writeText(text)
                        throw IOException("disconnected")
                    }
                }
                Arrival.AFTER_INTENT -> {
                    assertThrows(IOException::class.java) { reader.sync(files, ::stopAfterIntent) }
                    path.writeText(text)
                }
            }
            assertEquals(text, path.readText())
            assertEquals(Counts(downloaded = 1), reader.resolveConflict(files, text))
        }
    }

    @Test fun changingTheLayoutBackDuringRecoveryDoesNotRelinquishTheTarget() {
        val renamed = mapOf("new" to "story")
        val stops = mapOf<String, (Records) -> Records>(
            "before commit" to { stopAtCommit(it, after = false) },
            "after commit" to { stopAtCommit(it, after = true) },
            "before record" to { index ->
                object : Records by index {
                    override fun record(book: Book) = throw IOException("before record")
                }
            },
        )
        for ((stop, wrap) in stops) {
            val reader = Reader("Books-$stop")
            reader.sync(mapOf("old" to "story"))
            assertThrows(IOException::class.java) {
                reader.sync(renamed, { index ->
                    object : Records by index {
                        override fun forget(path: String) = throw IOException("before forgetting source")
                    }
                })
            }
            val failure = assertThrows(IOException::class.java) {
                reader.sync(mapOf("new/title" to "story"), wrap)
            }
            assertEquals(stop, failure.message)
            reader.root.resolve("new").toFile().writeText("note")
            assertEquals(0, reader.resolveConflict(renamed, "note").downloaded)
        }
    }
}
