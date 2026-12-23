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
        for (first in listOf("add", "edit")) {
            val scenario = Files.createDirectories(dir.resolve("$first-first"))
            for (step in phase?.let { listOf(it) } ?: Phase.entries) {
                runPhase(scenario, requireNotNull(exe), step, first)
            }
        }
    }

    private fun runPhase(dir: Path, exe: String, phase: Phase, first: String) {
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
                    Phase.INTERRUPT -> {
                        val files = manifest.files.sortedBy { it.path != first }
                        interrupt(destination, manifest.copy(files = files), remote)
                    }
                    Phase.RESUME -> {
                        rejectIncompatible(server, code, manifest.library, destination)
                        val edited = books.resolve("edit").toFile().readText() == "changed"
                        val downloads = mutableListOf<String>()
                        destination.synchronize(manifest, false, {
                            downloads.add(it.path)
                            remote.blob(it)
                        }, {}, {})
                        assertEquals(if (edited) emptyList() else listOf("edit"), downloads)
                        assertNull(destination.records.pending)
                        assertTrue(destination.records.plannedCreations().isEmpty())
                        assertEquals("changed", books.resolve("edit").toFile().readText())
                        assertEquals("added", books.resolve("add").toFile().readText())
                        assertFalse(Files.exists(books.resolve("gone")))
                        assertFalse(Files.exists(books.resolve("move")))
                        assertEquals("move", books.resolve("new/moved").toFile().readText())
                        assertEquals("keep", books.resolve("keep").toFile().readText())
                        assertEquals("mine", books.resolve("notes").toFile().readText())
                        val expected = manifest.files.associate { it.path to it.sha256 }
                        assertEquals(setOf("edit", "add", "new/moved"), expected.keys)
                        assertEquals(expected, destination.records.entries())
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
        assertEquals("added", destination.root.resolve("add").toFile().readText())
        assertEquals("gone", destination.root.resolve("gone").toFile().readText())
    }

    private fun interrupt(destination: Destination, manifest: Manifest, remote: Remote) {
        val records = object : Records by destination.records {
            override fun record(book: Book) {
                if (book.path == "add") throw IOException("interrupted after publication")
                destination.records.record(book)
            }
        }
        val interrupted = Destination(destination.root, destination.stage, records)
        val failure = assertThrows(IOException::class.java) {
            interrupted.synchronize(manifest, false, remote::blob, {}, {})
        }
        assertEquals("interrupted after publication", failure.message)
        assertEquals(PendingAddition(manifest.files.single { it.path == "add" }), records.pending)
        assertFalse("add" in records.entries())
        assertEquals("added", destination.root.resolve("add").toFile().readText())
        assertEquals("gone", destination.root.resolve("gone").toFile().readText())
    }
}
