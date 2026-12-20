package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
)

private fun history(seed: Int): List<Batch> {
    val random = Random(seed)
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
        Batch(source.toMap(), ignored.toSet(), edit, freshIndex = random.nextInt(8) == 0,
            recheck = edit != null || random.nextInt(5) == 0)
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
        for (name in retired) reader.remove(name)
        reader.putAll(wanted)
        managed = wanted

        val books = wanted.map { (name, text) -> book(name, text.toByteArray()) }
        val manifest = Manifest("lib", books, batch.ignored)
        val destination = Destination(root, stage, records)
        val fetched = mutableListOf<String>()
        val counts = destination.synchronize(manifest, batch.recheck, { item ->
            val text = wanted.getValue(item.path)
            fetched.add(text)
            text.byteInputStream()
        }, {}, {})
        assertEquals(expected, fetched.sorted())
        assertEquals(fetched.size, counts.downloaded)
        assertEquals(reader, readerFiles(root))
        assertEquals(books.associate { it.path to it.sha256 }, records.entries())
        assertNull(records.pendingMove)

        val unchanged = destination.synchronize(manifest, false, { error("Repeated download: $it") }, {}, {})
        assertEquals(Counts(), unchanged)
        assertEquals(reader, readerFiles(root))
        return counts
    }
}

class HistoryTest {
    @Test fun syncTracksOwnershipAcrossBatches() {
        val seeds = historySeeds(64)
        val totals = Counts()
        for (seed in seeds) inTemporaryFolder { root ->
            val reader = Reader(root)
            val batches = history(seed)
            for ((step, batch) in batches.withIndex()) {
                val result = try {
                    reader.sync(batch)
                } catch (failure: Throwable) {
                    val trace = batches.take(step + 1).joinToString("\n")
                    throw AssertionError("SYNANC_TEST_SEED=$seed step $step\n$trace", failure)
                }
                totals.adopted += result.adopted
                totals.downloaded += result.downloaded
                totals.moved += result.moved
                totals.removed += result.removed
            }
        }
        println("Checked reader histories $seeds with $totals")
    }
}
