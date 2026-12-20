package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

internal fun historySeeds(defaultCount: Int): IntRange {
    val seed = System.getenv("SYNANC_TEST_SEED")?.toInt()
    val count = System.getenv("SYNANC_TEST_CASES")?.toInt() ?: if (seed == null) defaultCount else 1
    val first = seed ?: 0
    require(count > 0 && first in 0..(Int.MAX_VALUE - count)) { "Invalid history range" }
    return first until first + count
}

internal fun inTemporaryFolder(run: (Path) -> Unit) {
    val temp = TemporaryFolder()
    temp.create()
    try {
        run(temp.root.toPath())
    } finally {
        temp.delete()
    }
}

private val names = listOf(
    "A.epub", "B.epub", "Author/C.epub", "Author/Series/D.epub", "Part 2/#5.pdf", ".hidden",
)
private val editions = listOf("", "one", "two", "revised")

private data class Batch(
    val source: Map<String, String>,
    val ignored: Set<String>,
    val readerEdit: Pair<String, String?>?,
    val freshIndex: Boolean,
    val recheck: Boolean,
    val interruptAt: Int?,
)

private fun history(seed: Int): List<Batch> {
    val random = Random(seed)
    val faults = Random(seed.inv())
    val source = mutableMapOf<String, String>()
    val ignored = mutableSetOf<String>()
    return List(16) {
        repeat(random.nextInt(1, 6)) {
            val path = names.random(random)
            val other = source.keys.randomOrNull(random)
            when (random.nextInt(7)) {
                0 -> if (!ignored.add(path)) ignored.remove(path)
                1 -> if (other != null) source.remove(other)
                2 -> if (other != null) source[path] = source.remove(other)!!
                3 -> if (other != null && path in source) {
                    val previous = source.getValue(path)
                    source[path] = source.getValue(other)
                    source[other] = previous
                }
                else -> source[path] = editions.random(random)
            }
        }
        val edit = when (random.nextInt(5)) {
            0 -> names.random(random) to null
            1 -> names.random(random) to "bad"
            else -> null
        }
        val interruptAt = if (faults.nextInt(4) == 0) faults.nextInt((source.keys - ignored).size + 1) else null
        Batch(source.toMap(), ignored.toSet(), edit, freshIndex = random.nextInt(8) == 0,
            recheck = edit != null || random.nextInt(5) == 0, interruptAt = interruptAt)
    }
}

internal fun readerFiles(root: Path): Map<String, String> = Files.walk(root).use { paths ->
    paths.iterator().asSequence().filter { Files.isRegularFile(it) }
        .associate { root.relativize(it).toString() to it.toFile().readText() }
}

private fun put(root: Path, name: String, contents: String?) {
    val file = root.resolve(name)
    if (contents == null) {
        Files.deleteIfExists(file)
    } else {
        Files.createDirectories(file.parent)
        file.toFile().writeText(contents)
    }
}

// Count by content. Any of the intact retiring copies can supply any one empty new path.
private fun requiredTransfers(
    reader: Map<String, String>,
    managed: Map<String, String>,
    retired: Set<String>,
    wanted: Map<String, String>,
): List<String> {
    val available = retired.mapNotNull { name ->
        reader[name]?.takeIf { it == managed[name] }
    }.toMutableList()
    val downloads = mutableListOf<String>()
    for ((path, contents) in wanted) {
        if (reader[path] == contents) continue
        if (path !in reader && path !in managed && available.remove(contents)) continue
        downloads.add(contents)
    }
    return downloads.sorted()
}

private class Reader(private val root: Path) {
    private val reader = mutableMapOf("Author/C.sdr/notes" to "annotation", "A.epub" to "one")
    private var managed = emptyMap<String, String>()
    private var records = MemoryRecords()
    private val stage = Files.createTempDirectory(root, ".synanc-")

    init {
        for ((name, text) in reader) put(root, name, text)
    }

    fun sync(batch: Batch): Counts {
        if (batch.freshIndex) {
            records = MemoryRecords()
            managed = emptyMap()
        }
        batch.readerEdit?.let { (name, contents) ->
            put(root, name, contents)
            if (contents == null) reader.remove(name) else reader[name] = contents
        }

        val wanted = batch.source - batch.ignored
        val retired = managed.keys - wanted.keys - batch.ignored
        val expected = requiredTransfers(reader, managed, retired, wanted)
        val books = wanted.map { (name, text) -> book(name, text.toByteArray()) }
        val manifest = Manifest("lib", books, batch.ignored)
        val fetched = mutableListOf<String>()
        fun fetch(item: Book): InputStream {
            val text = wanted.getValue(item.path)
            fetched.add(text)
            return text.byteInputStream()
        }

        // One entry disappears on the laptop between listing and download. Only
        // successful downloads before that entry may have changed the card.
        if (batch.interruptAt != null) {
            val withdrawn = book("withdrawn", "unavailable".toByteArray())
            val stale = books.toMutableList().apply { add(batch.interruptAt, withdrawn) }
            val interim = reader.toMutableMap()
            val first = Destination(root, stage, records)
            class Withdrawn : IOException()
            assertThrows(Withdrawn::class.java) {
                first.synchronize(manifest.copy(files = stale), batch.recheck, { item ->
                    if (item == withdrawn) throw Withdrawn()
                    interim[item.path] = wanted.getValue(item.path)
                    fetch(item)
                }, {}, {})
            }
            assertEquals(interim, readerFiles(root))
        }

        for (name in retired) reader.remove(name)
        reader.putAll(wanted)
        managed = wanted
        val completed = fetched.size
        val destination = Destination(root, stage, records)
        val counts = destination.synchronize(manifest, batch.recheck, ::fetch, {}, {})
        assertEquals(expected, fetched.sorted())
        assertEquals(fetched.size, completed + counts.downloaded)
        assertEquals(reader, readerFiles(root))
        assertEquals(books.associate { it.path to it.sha256 }, records.entries())
        assertNull(records.pendingMove)

        val unchanged = destination.synchronize(manifest, false, { error("Repeated download: $it") }, {}, {})
        assertEquals(Counts(), unchanged)
        assertEquals(reader, readerFiles(root))
        return counts.copy(downloaded = fetched.size)
    }
}

// Batches are snapshots. Dropping an earlier batch always leaves a legal history.
private fun reduceHistory(history: List<Batch>, failure: AssertionError): List<Batch> {
    fun assertion(error: AssertionError) = error.stackTrace.firstOrNull { it.className == Reader::class.java.name }

    val reduced = history.toMutableList()
    for (index in history.lastIndex - 1 downTo 0) {
        val candidate = reduced.toMutableList().apply { removeAt(index) }
        var step = 0
        val replay = runCatching {
            inTemporaryFolder { root ->
                val reader = Reader(root)
                for (batch in candidate) {
                    reader.sync(batch)
                    step++
                }
            }
        }.exceptionOrNull()
        if (step == candidate.lastIndex && replay is AssertionError && replay.message == failure.message &&
            assertion(replay) == assertion(failure)) {
            reduced.removeAt(index)
        }
    }
    return reduced
}

class HistoryTest {
    @Test fun syncTracksOwnershipAcrossBatches() {
        val seeds = historySeeds(64)
        val totals = Counts()
        var interrupted = 0
        for (seed in seeds) inTemporaryFolder { root ->
            val reader = Reader(root)
            val batches = history(seed)
            for ((step, batch) in batches.withIndex()) {
                val result = try {
                    reader.sync(batch)
                } catch (failure: Throwable) {
                    val prefix = batches.take(step + 1)
                    val trace = if (failure is AssertionError) reduceHistory(prefix, failure) else prefix
                    throw AssertionError("SYNANC_TEST_SEED=$seed step $step\n" + trace.joinToString("\n"), failure)
                }
                if (batch.interruptAt != null) interrupted++
                totals.adopted += result.adopted
                totals.downloaded += result.downloaded
                totals.moved += result.moved
                totals.removed += result.removed
            }
        }
        println("Checked reader histories $seeds with $interrupted interruptions and $totals")
    }
}
