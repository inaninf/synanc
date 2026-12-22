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
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

// Ordinarily exercise process restarts. The compatibility runner can put a different
// reader or server build on either side of each restart, keeping the same files.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UpgradeTest {
    @get:Rule val temp = TemporaryFolder()

    private enum class Phase { SEED, INTERRUPT, RESUME }

    private fun workspace(phase: Phase?, directory: String?): Path {
        if (phase == null) return temp.root.toPath().toRealPath()
        val dir = File(requireNotNull(directory)).canonicalFile
        val marker = dir.resolve(".synanc-upgrade-test")
        require(marker.isFile && marker.readText() == phase.name) {
            "Split upgrade tests require the compatibility runner's temporary directory"
        }
        return dir.toPath()
    }

    @Test fun ordinaryRunsIgnoreAnInheritedDirectoryAndSplitRunsRequireTheRunner() {
        val unrelated = temp.newFolder("unrelated")
        assertEquals(temp.root.canonicalFile.toPath(), workspace(null, unrelated.path))
        assertThrows(IllegalArgumentException::class.java) { workspace(Phase.SEED, unrelated.path) }
        assertTrue(unrelated.listFiles()!!.isEmpty())
    }

    @Test fun resumePublishedAddition() {
        val exe = System.getenv("SYNANC_TEST_SERVER")
        assumeNotNull(exe)
        val phase = System.getenv("SYNANC_UPGRADE_PHASE")?.let(Phase::valueOf)
        val dir = workspace(phase, System.getenv("SYNANC_UPGRADE_DIR"))
        for (step in phase?.let { listOf(it) } ?: Phase.entries) {
            runPhase(dir, requireNotNull(exe), step)
        }
    }

    private fun runPhase(dir: Path, exe: String, phase: Phase) {
        val source = Files.createDirectories(dir.resolve("source"))
        val volume = Files.createDirectories(dir.resolve("volume"))
        val books = volume.resolve("Books")
        val state = Files.createDirectories(dir.resolve("state"))
        val code = dir.resolve("credential")
        val context = RuntimeEnvironment.getApplication()
        val database = context.getDatabasePath("index.sqlite3").toPath()
        val saved = dir.resolve("index.sqlite3")
        if (phase != Phase.SEED) {
            Files.createDirectories(database.parent)
            Files.copy(saved, database)
        }
        when (phase) {
            Phase.SEED -> {
                for (name in listOf("edit", "gone", "keep", "move")) source.resolve(name).toFile().writeText(name)
            }
            Phase.INTERRUPT -> {
                books.resolve("notes").toFile().writeText("mine")
                source.resolve(".synancignore").toFile().writeText("keep\n")
                source.resolve("add").toFile().writeText("added")
                source.resolve("edit").toFile().writeText("changed")
                Files.delete(source.resolve("gone"))
                Files.createDirectory(source.resolve("new"))
                Files.move(source.resolve("move"), source.resolve("new/moved"))
            }
            Phase.RESUME -> Files.delete(source.resolve("keep"))
        }

        Server(exe, source, state).use { server ->
            if (phase == Phase.SEED) code.toFile().writeText(server.pairing)
            val remote = server.remote(code.toFile().readText())
            val manifest = remote.manifest()
            Index(context).use { index ->
                val destination = index.bind(volume, "Books", manifest.library)
                when (phase) {
                    Phase.SEED -> {
                        val counts = destination.synchronize(manifest, false, remote::blob, {}, {})
                        assertEquals(Counts(downloaded = 4), counts)
                    }
                    Phase.INTERRUPT -> interrupt(destination, manifest, remote)
                    Phase.RESUME -> {
                        rejectIncompatible(server, code, manifest.library, destination)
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
        Files.move(database, saved, REPLACE_EXISTING)
    }

    private fun rejectIncompatible(server: Server, code: Path, library: String, destination: Destination) {
        // If treated as v1 this snapshot would retire every managed file, including the pending addition.
        val json = """{"version":2,"library":"$library","files":[],"ignored":[]}"""
        val credential = code.toFile().readText()
        val future = Remote(server.address, credential) { ManifestResponse(it, json) }
        val pending = requireNotNull(destination.records.pending)
        val entries = destination.records.entries()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            destination.synchronize(future.manifest(), false, future::blob, {}, {})
        }
        assertTrue(failure.message!!.startsWith("Update synanc on this reader"))
        assertEquals(pending, destination.records.pending)
        assertEquals(entries, destination.records.entries())
        assertTrue(credential == code.toFile().readText())
        assertEquals("added", destination.root.resolve("add").toFile().readText())
        assertEquals("gone", destination.root.resolve("gone").toFile().readText())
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
