package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

// Ordinarily exercise process restarts. The compatibility runner can put a different
// reader or server build on either side of each restart, keeping the same files.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UpgradeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun resumePublishedAddition() {
        val exe = System.getenv("SYNANC_TEST_SERVER")
        assumeNotNull(exe)
        val dir = System.getenv("SYNANC_UPGRADE_DIR")?.let { java.io.File(it).toPath() } ?: temp.root.toPath()
        val phase = System.getenv("SYNANC_UPGRADE_PHASE")
        for (step in phase?.let { listOf(it) } ?: listOf("seed", "interrupt", "resume")) {
            runPhase(dir.toRealPath(), requireNotNull(exe), step)
        }
    }

    private fun runPhase(dir: Path, exe: String, phase: String) {
        val source = Files.createDirectories(dir.resolve("source"))
        val volume = Files.createDirectories(dir.resolve("volume"))
        val books = volume.resolve("Books")
        val state = Files.createDirectories(dir.resolve("state"))
        val code = dir.resolve("credential")
        val context = RuntimeEnvironment.getApplication()
        val database = context.getDatabasePath("index.sqlite3").toPath()
        val saved = dir.resolve("index.sqlite3")
        if (phase != "seed") {
            Files.createDirectories(database.parent)
            Files.copy(saved, database)
        }
        when (phase) {
            "seed" -> {
                for (name in listOf("edit", "gone", "keep", "move")) source.resolve(name).toFile().writeText(name)
            }
            "interrupt" -> {
                books.resolve("notes").toFile().writeText("mine")
                source.resolve(".synancignore").toFile().writeText("keep\n")
                source.resolve("add").toFile().writeText("added")
                source.resolve("edit").toFile().writeText("changed")
                Files.delete(source.resolve("gone"))
                Files.createDirectory(source.resolve("new"))
                Files.move(source.resolve("move"), source.resolve("new/moved"))
            }
            "resume" -> Files.delete(source.resolve("keep"))
            else -> error("Unknown upgrade phase $phase")
        }

        Server(exe, source, state).use { server ->
            if (phase == "seed") code.toFile().writeText(server.pairing)
            val remote = server.remote(code.toFile().readText())
            val manifest = remote.manifest()
            Index(context).use { index ->
                val destination = index.bind(volume, "Books", manifest.library)
                when (phase) {
                    "seed" -> {
                        val counts = destination.synchronize(manifest, false, remote::blob, {}, {})
                        assertEquals(Counts(downloaded = 4), counts)
                    }
                    "interrupt" -> interrupt(destination, manifest, remote)
                    "resume" -> {
                        assertNotNull(destination.records.pending)
                        val counts = destination.synchronize(manifest, false, {
                            assertEquals("edit", it.path)
                            remote.blob(it)
                        }, {}, {})
                        assertEquals(Counts(downloaded = 1, adopted = 1, removed = 1, moved = 1), counts)
                        assertNull(destination.records.pending)
                        assertEquals("changed", books.resolve("edit").toFile().readText())
                        assertEquals("added", books.resolve("add").toFile().readText())
                        assertFalse(Files.exists(books.resolve("gone")))
                        assertFalse(Files.exists(books.resolve("move")))
                        assertEquals("move", books.resolve("new/moved").toFile().readText())
                        assertEquals("keep", books.resolve("keep").toFile().readText())
                        assertEquals("mine", books.resolve("notes").toFile().readText())
                        assertEquals(setOf("edit", "add", "new/moved"), destination.records.entries().keys)
                    }
                }
            }
        }
        // A closed SQLite database must be fully checkpointed before moving it between JVMs.
        assertEquals(0L, context.getDatabasePath("index.sqlite3-wal").length())
        Files.move(database, saved, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    private fun interrupt(destination: Destination, manifest: Manifest, remote: Remote) {
        val records = object : Records by destination.records {
            override fun record(book: Book) {
                assertEquals("add", book.path)
                throw IOException("interrupted after publication")
            }
        }
        val interrupted = Destination(destination.root, destination.stage, records)
        val failure = assertThrows(IOException::class.java) {
            interrupted.synchronize(manifest, false, remote::blob, {}, {})
        }
        assertEquals("interrupted after publication", failure.message)
        assertNotNull(records.pending)
        assertEquals("added", destination.root.resolve("add").toFile().readText())
        assertEquals("gone", destination.root.resolve("gone").toFile().readText())
    }
}
