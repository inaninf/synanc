package dev.synanc.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

private const val MIB = 1024 * 1024

private class Update(val root: Path) {
    private val old = "old".toByteArray()
    private val replacement = ByteArray(MIB) { 42 }
    private val added = "added".toByteArray()
    private val first = book("New/new.epub", added)
    private val next = book("Shelf/book.epub", replacement)
    private val removed = book("other.epub", old)
    private val records = MemoryRecords()
    val stage: Path = Files.createDirectory(root.resolve(".stage"))
    val target: Path = root.resolve(next.path)
    val downloads = mutableListOf<Book>()
    val stream = replacement.inputStream()

    init {
        Files.createDirectory(target.parent)
        Files.write(target, old)
        Files.write(root.resolve(removed.path), old)
        root.resolve("Shelf/book.sdr").toFile().writeText("notes")
        records.record(book(next.path, old))
        records.record(removed)
    }

    fun run(staging: Path = stage, name: String = first.path, checkRunning: () -> Unit = {}) {
        val manifest = Manifest("lib", listOf(first.copy(path = name), next), emptySet())
        Destination(root, staging, records).synchronize(manifest, false, { book ->
            downloads.add(book)
            if (book.path == name) added.inputStream() else stream
        }, checkRunning, {})
    }

    fun retry(firstInstalled: Boolean) {
        check(Files.readAllBytes(target).contentEquals(old))
        check(Files.readAllBytes(root.resolve(removed.path)).contentEquals(old))
        check(root.resolve("Shelf/book.sdr").toFile().readText() == "notes")
        if (firstInstalled) check(Files.readAllBytes(root.resolve(first.path)).contentEquals(added))
        else check(Files.notExists(root.resolve(first.path)))
        downloads.clear()
        stream.reset()
        run()
        check(downloads == if (firstInstalled) listOf(next) else listOf(first, next))
        check(Files.readAllBytes(target).contentEquals(replacement))
        check(Files.readAllBytes(root.resolve(first.path)).contentEquals(added))
        check(Files.notExists(root.resolve(removed.path)))
        check(root.resolve("Shelf/book.sdr").toFile().readText() == "notes")
        check(records.entries() == mapOf(first.path to first.sha256, next.path to next.sha256))
        check(records.pending == null && records.plannedCreations().isEmpty())
        check(Files.list(stage).use { it.findAny().isEmpty })
    }
}

class StorageFailureTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun destinationDisappearsDuringReplacement() {
        val update = Update(temp.newFolder("Books").toPath())
        val away = update.root.resolveSibling("offline")
        assertThrows(NoSuchFileException::class.java) {
            update.run {
                if (update.stream.available() in 1 until MIB && Files.exists(update.root)) {
                    Files.move(update.root, away)
                }
            }
        }
        check(Files.size(away.resolve(".stage/partial")) == MIB.toLong())
        Files.move(away, update.root)
        update.retry(firstInstalled = true)
    }

    @Test fun oversizedComponentFailsBeforePublishingOrRetiring() {
        val update = Update(temp.newFolder("Books").toPath())
        assertThrows(FileSystemException::class.java) {
            update.run(name = "Shelf/" + "x".repeat(300))
        }
        update.retry(firstInstalled = false)
    }

    @Test fun readerFileBlocksCreationOfParentDirectory() {
        val update = Update(temp.newFolder("Books").toPath())
        val conflict = update.root.resolve("New")
        conflict.toFile().writeText("bookmark")
        assertThrows(IllegalArgumentException::class.java) { update.run() }
        val saved = Files.move(conflict, update.root.resolve("saved"))
        assertEquals("bookmark", saved.toFile().readText())
        update.retry(firstInstalled = false)
        assertEquals("bookmark", saved.toFile().readText())
    }

    @Test fun linuxVolumeFailures() {
        assumeTrue(System.getenv("SYNANC_STORAGE_TESTS") == "1")
        // Only the child sees the tiny mount. Never fill a host disk, even on a failed setup.
        val command = mutableListOf(
            "bwrap", "--unshare-all", "--die-with-parent", "--new-session", "--clearenv",
            "--ro-bind", "/usr", "/usr", "--ro-bind", "/lib", "/lib", "--ro-bind-try", "/lib64", "/lib64",
            "--ro-bind", "/etc", "/etc", "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp",
            "--size", (2 * MIB).toString(), "--tmpfs", "/card", "--chdir", "/card",
            "--tmpfs", "/foreign", "--tmpfs", "/readonly", "--remount-ro", "/readonly",
        )
        val classes = listOf(Update::class, Destination::class, Unit::class).mapIndexed { i, type ->
            val source = Path.of(type.java.protectionDomain.codeSource.location.toURI())
            val path = "/lib$i" + if (Files.isDirectory(source)) "" else ".jar"
            command.addAll(listOf("--ro-bind", source.toString(), path))
            path
        }
        command.addAll(listOf("/usr/bin/java", "-cp", classes.joinToString(":"), VolumeChecks::class.java.name))
        assertEquals(0, ProcessBuilder(command).inheritIO().start().waitFor())
    }
}

private object VolumeChecks {
    @JvmStatic fun main(args: Array<String>) {
        val card = Path.of("/card")
        val store = Files.getFileStore(card)
        check(store.type() == "tmpfs" && store.totalSpace <= 2 * MIB)
        val full = Update(Files.createDirectory(card.resolve("full")))
        val ballast = Files.write(card.resolve("ballast"), ByteArray(MIB + MIB / 2))
        val failed = runCatching { full.run() }.exceptionOrNull()
        check(failed is IOException && failed.message == "No space left on device") { "Expected ENOSPC, got $failed" }
        check(full.stream.available() in 1 until MIB)
        check(Files.notExists(full.stage.resolve("partial")))
        Files.delete(ballast)
        full.retry(firstInstalled = true)

        val locked = Update(Files.createDirectory(Path.of("/tmp/locked")))
        val denied = runCatching { locked.run(Path.of("/readonly")) }.exceptionOrNull()
        check(denied is FileSystemException && denied.reason == "Read-only file system") {
            "Expected EROFS, got $denied"
        }
        locked.retry(firstInstalled = false)

        val split = Update(Files.createDirectory(Path.of("/tmp/split")))
        val foreign = Path.of("/foreign")
        val failedMove = runCatching { split.run(foreign) }.exceptionOrNull()
        check(failedMove is AtomicMoveNotSupportedException) { "Expected EXDEV, got $failedMove" }
        check(Files.size(foreign.resolve("partial")) == MIB.toLong())
        // Restore staging on the same volume without losing the failed publication.
        Files.move(foreign.resolve("partial"), split.stage.resolve("partial"))
        split.retry(firstInstalled = true)
        check(Files.list(foreign).use { it.findAny().isEmpty })
    }
}
