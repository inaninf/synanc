package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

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

    override var pending: PendingChange?
        get() = index.pending
        set(value) {
            val operation = when (value ?: index.pending) {
                is PendingMove -> "move"
                is PendingAddition -> "addition"
                is PendingRemoval -> "removal"
                null -> error("No change to clear")
            }
            val action = if (value == null) "clear" else "start"
            write("$action $operation") { index.pending = value }
        }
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

    fun interrupt(write: String, after: Boolean, recoveringFrom: String? = null) {
        val destination = open(StopAtWrite(records, write, after))
        assertThrows(Stopped::class.java) {
            destination.synchronize(manifest(update, setOf("ignored")), false, {
                assertNotEquals("new", it.path)
                update.getValue(it.path).byteInputStream()
            }, {}, {})
        }
        // A move keeps the only copy in staging while forgetting its old name.
        val beforeEdit = original + extras + ("added" to "added")
        val beforeMove = beforeEdit + ("edit" to "two")
        val beforeRemoval = update + extras + ("gone" to "gone")
        val complete = update + extras
        val possible = when (write) {
            "start addition" -> listOf(original + extras)
            "record added", "clear addition", "invalidate edit" -> listOf(beforeEdit)
            "record edit", "start move", "invalidate old", "restore old" -> listOf(beforeMove)
            "clear move" -> if (recoveringFrom == "invalidate old") listOf(beforeMove) else listOf(beforeRemoval)
            "forget old" -> if (recoveringFrom == "record new") listOf(beforeRemoval) else {
                assertEquals("copy", destination.moving.toFile().readText())
                listOf(beforeMove - "old")
            }
            "record new", "start removal" -> listOf(beforeRemoval)
            // The index can return ignored and removed names in either order.
            "forget ignored" -> listOf(beforeRemoval, complete)
            "forget gone", "clear removal" -> listOf(complete)
            else -> error("Missing expectation for $write")
        }
        val files = readerFiles(root).filterKeys { !root.resolve(it).startsWith(stage) }
        assertTrue("Expected one of $possible, found $files", files in possible)
    }

    fun retry(
        latest: Map<String, String>,
        downloads: Collection<String>,
        ignored: Set<String> = setOf("ignored"),
        preserved: Map<String, String> = extras,
    ) {
        val requested = mutableListOf<String>()
        val batch = manifest(latest, ignored)
        open().synchronize(batch, false, {
            requested.add(it.path)
            latest.getValue(it.path).byteInputStream()
        }, {}, {})
        assertEquals(downloads.sorted(), requested.sorted())
        assertEquals(latest + preserved, readerFiles(root))
        assertEquals(batch.files.associate { it.path to it.sha256 }, records.entries())
        assertNull(records.pending)
        assertTrue(records.plannedCreations().isEmpty())
        val again = open().synchronize(batch, false, { error("Unexpected download: $it") }, {}, {})
        assertEquals(Counts(), again)
        assertEquals(latest + preserved, readerFiles(root))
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
    @Test fun fileAndDirectoryChangesResumeAfterMovingTheConflictAside() {
        for (seed in historySeeds(64)) inTemporaryFolder { root ->
            val random = Random(seed)
            val index = MemoryRecords()
            val stage = Files.createTempDirectory(root, ".synanc-")
            val name = listOf("Shelf", "Author/Series", "A/B/Title").random(random)
            val saved = mutableMapOf<String, String>()
            fun sync(files: Map<String, String>, records: Records = index): Counts {
                return Destination(root, stage, records).synchronize(manifest(files), false, {
                    files.getValue(it.path).byteInputStream()
                }, {}, {})
            }
            fun layout(directory: Boolean): Map<String, String> {
                val paths = if (directory) listOf("$name/a", "$name/More/b") else listOf(name)
                return paths.associateWith { listOf("one", "two", "").random(random) }
            }

            var directory = random.nextBoolean()
            var current = layout(directory)
            sync(current)
            repeat(4) { step ->
                val next = layout(!directory)
                val context = "SYNANC_TEST_SEED=$seed step $step: $current -> $next"
                val old = current.toMutableMap()
                if (directory) {
                    old["$name/notes"] = "reader only"
                    root.resolve("$name/notes").toFile().writeText("reader only")
                }
                assertThrows(context, IllegalArgumentException::class.java) { sync(next) }
                assertEquals(context, saved + old, readerFiles(root))
                Files.move(root.resolve(name), root.resolve("saved-$step"))
                for ((path, text) in old) saved["saved-$step" + path.removePrefix(name)] = text

                val stop = "record ${next.keys.first()}"
                assertThrows(context, Stopped::class.java) {
                    sync(next, StopAtWrite(index, stop, random.nextBoolean()))
                }
                sync(next)
                assertEquals(context, saved + next, readerFiles(root))
                assertEquals(context, manifest(next).files.associate { it.path to it.sha256 }, index.entries())
                assertNull(context, index.pending)
                assertEquals(context, Counts(), sync(next))
                directory = !directory
                current = next
            }
        }
    }

    @Test fun retryAcrossEveryIndexWrite() {
        val writes = listOf(
            "start addition", "record added", "clear addition", "invalidate edit", "record edit",
            "start move", "invalidate old", "record new", "forget old", "clear move",
            "start removal", "forget gone", "clear removal", "forget ignored",
        )
        val retries = listOf(
            update,
            update - "added",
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
        for (stop in listOf("invalidate old", "forget old", "record new")) {
            val recovery = if (stop == "invalidate old") listOf("restore old") else listOf("forget old", "record new")
            for (write in recovery + "clear move") for (after in listOf(false, true)) {
                trial("Stopped at $stop, interrupt recovery at $write (after=$after)") { card ->
                    card.interrupt(stop, after = stop == "invalidate old")
                    card.interrupt(write, after, recoveringFrom = stop)
                    card.retry(update, emptyList())
                }
            }
        }
    }

    private enum class MoveStop(val write: String) {
        AT_SOURCE("invalidate old"), STAGED("forget old"), PUBLISHED("record new")
    }

    @Test fun readerEditsAndLaptopUpdatesBetweenMoveAndRetry() {
        val seeds = historySeeds(64)
        val stops = mutableMapOf<MoveStop, Int>()
        var conflicts = 0
        var reshaped = 0
        var reused = 0
        var reverted = 0
        for (seed in seeds) {
            val random = Random(seed)
            val stop = MoveStop.entries.random(random)
            val after = random.nextBoolean()
            val target = listOf("new", "new/title", "Author/Series/next", null, "old").random(random)
            val edition = if (random.nextBoolean()) "copy" else "revised"
            val conflictingTarget = target == "new" && random.nextBoolean()
            val description = "SYNANC_TEST_SEED=$seed stop=$stop after=$after target=$target edition=$edition"
            trial(description) { card ->
                card.interrupt(stop.write, after)
                val old = card.root.resolve("old")
                val new = card.root.resolve("new")
                val preserved = extras.toMutableMap()
                val ignored = mutableSetOf("ignored")
                val latest = mutableMapOf("edit" to listOf("one", "two", "three").random(random))
                val downloads = mutableListOf<String>()
                if (latest["edit"] != "two") downloads.add("edit")
                if (target != null) latest[target] = edition
                if (target == "new/title" || (stop == MoveStop.STAGED && target != "new" && random.nextBoolean())) {
                    ignored.add("new")
                }
                for (name in listOf("added", "gone")) {
                    if (random.nextBoolean()) {
                        ignored.add(name)
                        preserved[name] = name
                    }
                }

                // Only the original book can supply a local move. A reader copy at
                // a vacated name is independent even when its contents are identical.
                var available = true
                if (stop == MoveStop.AT_SOURCE && random.nextBoolean()) {
                    Files.move(old, card.root.resolve("saved"))
                    preserved["saved"] = "copy"
                    available = false
                }
                if (stop != MoveStop.AT_SOURCE || !available) {
                    val text = if (stop == MoveStop.AT_SOURCE || random.nextBoolean()) "note" else "copy"
                    old.toFile().writeText(text)
                    preserved["old"] = text
                }
                if (stop == MoveStop.PUBLISHED && (conflictingTarget || target == "new/title")) {
                    Files.move(new, card.root.resolve("saved"))
                    preserved["saved"] = "copy"
                    available = false
                }
                if (conflictingTarget) {
                    val note = if (stop == MoveStop.PUBLISHED || random.nextBoolean()) "reader note" else edition
                    new.toFile().writeText(note)
                    preserved["new"] = note
                }
                if (target != null && target in preserved) {
                    val path = card.root.resolve(target)
                    val text = preserved.getValue(target)
                    repeat(2) {
                        assertThrows(IllegalStateException::class.java) {
                            card.open().synchronize(manifest(latest, ignored), false, {
                                throw AssertionError("Downloaded before resolving the conflict")
                            }, {}, {})
                        }
                        assertEquals(text, path.toFile().readText())
                    }
                    Files.move(path, card.root.resolve("notes"))
                    preserved.remove(target)
                    preserved["notes"] = text
                    conflicts++
                }

                if (target != null && (!available || edition != "copy")) downloads.add(target)
                card.retry(latest, downloads, ignored, preserved)
                card.retry(emptyMap(), emptyList(), emptySet(), preserved)
                stops[stop] = (stops[stop] ?: 0) + 1
                if (target == "old") reverted++
                if (target == "new/title") reshaped++
                if (target != null && available && edition == "copy") reused++
            }
        }
        println("Checked move histories $seeds: $stops, conflicts=$conflicts, " +
            "reverted=$reverted, reshaped=$reshaped, reused=$reused")
    }

    @Test fun aStagedBookSurvivesAnUnavailableEditionInANewDirectory() {
        for (after in listOf(false, true)) {
            trial("Reshape a staged target after forget=$after") { card ->
                card.interrupt("forget old", after)
                val revised = manifest(mapOf("new/title" to "revised"), setOf("ignored", "new"))
                val interrupted = StopAtWrite(card.records, "clear move", after)
                assertThrows(Stopped::class.java) {
                    card.open(interrupted).synchronize(revised, false, { error("unexpected transfer") }, {}, {})
                }
                assertThrows(Stopped::class.java) {
                    card.open().synchronize(revised, false, { throw Stopped() }, {}, {})
                }
                assertTrue(Files.isDirectory(card.root.resolve("new")))
                card.retry(mapOf("new/title" to "copy"), emptyList())
            }
        }
    }

    @Test fun retryNeverDeletesAnIdenticalReaderCopyAtTheOldMoveName() {
        for (write in listOf("forget old", "record new")) for (after in listOf(false, true)) {
            trial("Reuse the move source at $write (after=$after)") { card ->
                card.interrupt(write, after)
                card.root.resolve("old").toFile().writeText("copy")
                val empty = manifest(emptyMap(), setOf("ignored"))
                repeat(2) {
                    card.open().synchronize(empty, false, { error("unexpected transfer") }, {}, {})
                    assertEquals(extras + ("old" to "copy"), readerFiles(card.root))
                    assertTrue(card.records.entries().isEmpty())
                    assertNull(card.records.pending)
                }
            }
        }
    }

    @Test fun reuseNamesBetweenInterruptionsAndRetryWithANewManifest() {
        for (after in listOf(false, true)) {
            for (replacement in listOf("gone", "reader only")) {
                trial("Reuse a removed name after forget=$after") { card ->
                    card.interrupt("forget gone", after)
                    card.root.resolve("gone").toFile().writeText(replacement)
                    assertThrows(IllegalStateException::class.java) {
                        card.open().synchronize(manifest(original), false,
                            { throw AssertionError("Overwriting replacement") }, {}, {})
                    }
                    assertEquals(replacement, card.root.resolve("gone").toFile().readText())
                    val stopping = StopAtWrite(card.records, "clear removal", after)
                    assertThrows(Stopped::class.java) {
                        card.open(stopping).synchronize(manifest(emptyMap()), false,
                            { error("unexpected transfer") }, {}, {})
                    }
                    assertEquals(update + extras + ("gone" to replacement), readerFiles(card.root))
                    repeat(2) {
                        card.open().synchronize(manifest(emptyMap(), setOf("ignored")), false,
                            { error("unexpected transfer") }, {}, {})
                        assertEquals(extras + ("gone" to replacement), readerFiles(card.root))
                    }
                }
            }
            trial("Reader file before publication, after intent=$after") { card ->
                card.interrupt("start addition", after)
                card.root.resolve("added").toFile().writeText("added")
                card.open().synchronize(manifest(emptyMap(), setOf("ignored")), false,
                    { error("unexpected transfer") }, {}, {})
                assertEquals(extras + ("added" to "added"), readerFiles(card.root))
            }
            trial("Interrupt publication recovery after record=$after") { card ->
                card.interrupt("record added", after = false)
                card.interrupt("record added", after)
                card.root.resolve("added").toFile().writeText("reader only")
                assertThrows(IllegalStateException::class.java) {
                    card.open().synchronize(manifest(update), false, {
                        update.getValue(it.path).byteInputStream()
                    }, {}, {})
                }
                assertEquals("reader only", card.root.resolve("added").toFile().readText())
                card.open().synchronize(manifest(emptyMap(), setOf("ignored")), false,
                    { error("unexpected transfer") }, {}, {})
                assertEquals(extras + ("added" to "reader only"), readerFiles(card.root))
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
                        { verifying = it.phase == SyncPhase.FILES })
                }
                assertEquals(before, readerFiles(card.root))
                card.retry(wanted, emptyList())
            }
        }
    }
}
