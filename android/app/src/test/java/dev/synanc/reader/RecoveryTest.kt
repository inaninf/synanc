package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.Path

private class Stopped : IOException()

// Fail on either side of one index write. The real filesystem and all earlier writes survive.
private class StopAtWrite(
    private val index: Records,
    private val target: String,
    private val after: Boolean,
) : Records by index {
    private fun write(name: String, action: () -> Unit) {
        if (name == target && !after) throw Stopped()
        action()
        if (name == target && after) throw Stopped()
    }

    override fun invalidate(path: String) = write("invalidate $path") { index.invalidate(path) }
    override fun record(book: Book) = write("record ${book.path}") { index.record(book) }
    override fun forget(path: String) = write("forget $path") { index.forget(path) }
    override fun restoreInvalidated(book: Book) = write("restore ${book.path}") {
        index.restoreInvalidated(book)
    }

    override var pendingMove: PendingMove?
        get() = index.pendingMove
        set(value) = write(if (value == null) "clear move" else "start move") { index.pendingMove = value }
}

private val original = mapOf("old" to "copy", "edit" to "one", "gone" to "gone", "ignored" to "keep")
private val update = mapOf("new" to "copy", "added" to "added", "edit" to "two")
private val extras = mapOf("ignored" to "keep", "note" to "reader only")

private fun manifest(files: Map<String, String>, ignored: Set<String> = emptySet()) =
    Manifest("lib", files.map { (path, text) -> book(path, text.toByteArray()) }, ignored)

private class Card(val root: Path) {
    val records = MemoryRecords()
    private val stage = Files.createTempDirectory(root, ".synanc-")

    fun open(index: Records = records) = Destination(root, stage, index)

    init {
        root.resolve("note").toFile().writeText(extras.getValue("note"))
        open().synchronize(manifest(original), false, { original.getValue(it.path).byteInputStream() }, {}, {})
    }

    fun interrupt(write: String, after: Boolean, recovering: Boolean = false) {
        val destination = open(StopAtWrite(records, write, after))
        assertThrows(Stopped::class.java) {
            destination.synchronize(manifest(update, setOf("ignored")), false, {
                assertNotEquals("new", it.path)
                update.getValue(it.path).byteInputStream()
            }, {}, {})
        }
        // Adding and replacing publish the file before recording its digest. A move
        // publishes the new name before either index entry is updated.
        val beforeEdit = original + extras + ("added" to "added")
        val beforeMove = beforeEdit + ("edit" to "two")
        val beforeRemoval = update + extras + ("gone" to "gone")
        val complete = update + extras
        val possible = when (write) {
            "record added", "invalidate edit" -> listOf(beforeEdit)
            "record edit", "start move", "invalidate old", "restore old" -> listOf(beforeMove)
            "clear move" -> if (recovering) listOf(beforeMove, beforeRemoval) else listOf(beforeRemoval)
            "record new", "forget old", "invalidate gone" -> listOf(beforeRemoval)
            // The index can return ignored and removed names in either order.
            "forget ignored" -> listOf(beforeRemoval, complete)
            "forget gone" -> listOf(complete)
            else -> error("Missing expectation for $write")
        }
        val files = readerFiles(root)
        assertTrue("Expected one of $possible, found $files", files in possible)
    }

    fun retry(latest: Map<String, String>, downloads: Collection<String>) {
        val requested = mutableListOf<String>()
        val batch = manifest(latest, setOf("ignored"))
        open().synchronize(batch, false, {
            requested.add(it.path)
            latest.getValue(it.path).byteInputStream()
        }, {}, {})
        assertEquals(downloads.sorted(), requested.sorted())
        assertEquals(latest + extras, readerFiles(root))
        assertEquals(batch.files.associate { it.path to it.sha256 }, records.entries())
        assertNull(records.pendingMove)
        val again = open().synchronize(batch, false, { error("Unexpected download: $it") }, {}, {})
        assertEquals(Counts(), again)
        assertEquals(latest + extras, readerFiles(root))
    }
}

private fun trial(description: String, run: (Card) -> Unit) {
    try {
        inTemporaryFolder { root -> run(Card(root)) }
    } catch (failure: Throwable) {
        throw AssertionError(description, failure)
    }
}

class RecoveryTest {
    @Test fun retryAcrossEveryIndexWrite() {
        val writes = listOf(
            "record added", "invalidate edit", "record edit",
            "start move", "invalidate old", "record new", "forget old", "clear move",
            "invalidate gone", "forget gone", "forget ignored",
        )
        val retries = listOf(
            update,
            mapOf("added" to "added", "third" to "copy", "edit" to "one"),
            mapOf("added" to "added", "edit" to "three", "gone" to "gone"),
        )
        for (write in writes) for (after in listOf(false, true)) for (latest in retries) {
            trial("Interrupt $write (after=$after), retry $latest") { card ->
                card.interrupt(write, after)
                val files = readerFiles(card.root)
                // The only local move always has exactly one intact copy, including mid-recovery.
                val missing = latest.filter { (path, text) -> text != "copy" && files[path] != text }
                card.retry(latest, missing.keys)
            }
        }
    }

    @Test fun interruptRecoveryItself() {
        for (moved in listOf(false, true)) {
            val recovery = if (moved) listOf("record new", "forget old") else listOf("restore old")
            for (write in recovery + "clear move") for (after in listOf(false, true)) {
                trial("Moved=$moved, interrupt recovery at $write (after=$after)") { card ->
                    if (moved) card.interrupt("record new", after = false)
                    else card.interrupt("invalidate old", after = true)
                    card.interrupt(write, after, recovering = true)
                    card.retry(update, emptyList())
                }
            }
        }
    }

    private enum class Fault { SHORT, LONG, CORRUPT, DISCONNECT, CANCEL }

    private fun brokenStream(fault: Fault, text: String, cancel: () -> Unit) = when (fault) {
        Fault.SHORT -> text.dropLast(1).byteInputStream()
        Fault.LONG -> (text + "!").byteInputStream()
        Fault.CORRUPT -> "xxx".byteInputStream()
        Fault.DISCONNECT, Fault.CANCEL -> object : ByteArrayInputStream(text.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos > 0) throw Stopped()
                if (fault == Fault.CANCEL) cancel()
                return super.read(b, off, 1)
            }
        }
    }

    @Test fun failedTransfersPreserveEarlierWorkAndCanRetryWithoutRecheck() {
        for (previous in listOf("one", "bad", null)) for (fault in Fault.entries) {
            for (changed in listOf(false, true)) {
                trial("Reader edit=$previous, fault=$fault, changed laptop=$changed") { card ->
                    val edit = card.root.resolve("edit")
                    if (previous == null) Files.delete(edit) else edit.toFile().writeText(previous)
                    // The same transfer can be an ordinary replacement or a repair found by Recheck.
                    val wanted = if (previous == "one") "two" else "one"
                    val batch = update + ("edit" to wanted)
                    val before = readerFiles(card.root)
                    var cancel = false
                    val failure = when (fault) {
                        Fault.CANCEL -> InterruptedIOException::class.java
                        Fault.DISCONNECT -> Stopped::class.java
                        else -> IllegalStateException::class.java
                    }
                    val requests = mutableListOf<String>()
                    assertThrows(failure) {
                        card.open().synchronize(manifest(batch, setOf("ignored")), previous != "one", { item ->
                            requests.add(item.path)
                            if (item.path == "added") "added".byteInputStream()
                            else brokenStream(fault, wanted) { cancel = true }
                        }, { if (cancel) throw InterruptedIOException() }, {})
                    }
                    assertEquals(listOf("added", "edit"), requests)
                    assertEquals(before + ("added" to "added"), readerFiles(card.root))
                    val latest = if (changed) {
                        mapOf("added" to "added", "other" to "copy", "edit" to "v3")
                    } else batch
                    card.retry(latest, listOf("edit"))
                }
            }
        }
    }

    @Test fun cancelDuringLocalVerification() {
        for (name in listOf("edit", "new")) {
            trial("Cancel while verifying $name") { card ->
                val wanted = mapOf(name to if (name == "edit") "one" else "copy")
                val before = readerFiles(card.root)
                var checks = 0
                var verifying = false
                assertThrows(InterruptedIOException::class.java) {
                    card.open().synchronize(manifest(wanted, setOf("ignored")), true,
                        { error("Unexpected download: $it") },
                        { if (verifying && ++checks == 2) throw InterruptedIOException() },
                        { verifying = true })
                }
                assertEquals(before, readerFiles(card.root))
                card.retry(wanted, emptyList())
            }
        }
    }
}
