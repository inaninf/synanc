package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.FileSystemException
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ReaderNamesTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("Books").toPath() }
    private val stage by lazy { Files.createTempDirectory(root, ".synanc-") }
    private val records = MemoryRecords()
    private val downloads = mutableListOf<String>()
    private val source = "Shelf: 1/Title: One?.epub"
    private val local = "Shelf\uff1a 1/Title\uff1a One\uff1f.epub"

    private fun put(name: String, text: String) {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        file.writeText(text)
    }

    private fun sync(
        files: Map<String, String>,
        ignored: Set<String> = emptySet(),
        recheck: Boolean = false,
    ): Counts {
        val books = files.map { (name, data) -> book(name, data.toByteArray()) }
        downloads.clear()
        return Destination(root, stage, records).synchronize(Manifest("library", books, ignored), recheck, {
            downloads.add(it.path)
            files.getValue(it.path).byteInputStream()
        }, {}, {})
    }

    @Test fun translatedPathsSurviveUpdatesMovesIgnoresAndRemoval() {
        val files = mapOf(source to "one")
        assertEquals(Counts(downloaded = 1), sync(files))
        assertEquals(listOf(source), downloads)
        assertEquals(mapOf(local to "one"), readerFiles(root))
        assertEquals(Counts(), sync(files))
        assertEquals(Counts(), sync(files, recheck = true))
        assertEquals(Counts(downloaded = 1), sync(mapOf(source to "two")))
        assertEquals("two", root.resolve(local).readText())
        val moved = mapOf("New*/Other|.epub" to "two")
        assertEquals(Counts(moved = 1), sync(moved))
        assertEquals(Counts(), sync(emptyMap(), moved.keys))
        assertEquals(mapOf("New\uff0a/Other\uff5c.epub" to "two"), readerFiles(root))
        assertEquals(Counts(adopted = 1), sync(moved))
        assertEquals(Counts(removed = 1), sync(emptyMap()))
        assertTrue(readerFiles(root).isEmpty())
    }

    @Test fun allRestrictedCharactersHaveDistinctReadableReplacementsInEitherComponent() {
        val punctuation = "\"*:<>?\\|".zip("\uff02\uff0a\uff1a\uff1c\uff1e\uff1f\uff3c\uff5c")
        val controls = ('\u0001'..'\u001f').zip('\u2401'..'\u241f') + ('\u007f' to '\u2421')
        val cases = punctuation + controls + ('!' to '!') + ('%' to '%') + ('\u65e5' to '\u65e5')
        val files = cases.associate { (c, _) -> "Shelf$c/Title$c.epub" to c.code.toString() }
        val expected = cases.associate { (c, safe) -> "Shelf$safe/Title$safe.epub" to c.code.toString() }
        assertEquals(cases.size, sync(files).downloaded)
        assertEquals(expected, readerFiles(root))
        assertEquals(Counts(), sync(files))
    }

    @Test fun trailingDotsAndSpacesCannotMakeNamesDisappearOrMerge() {
        val files = mapOf("A./B " to "a", "A/B" to "b", "A ./B. " to "c", "A.B/One Two" to "d")
        assertEquals(Counts(downloaded = files.size), sync(files))
        assertEquals(mapOf(
            "A\uff0e/B\u2420" to "a", "A/B" to "b", "A\u2420\uff0e/B\uff0e\u2420" to "c",
            "A.B/One Two" to "d",
        ), readerFiles(root))
        assertEquals(Counts(), sync(files))
    }

    @Test fun aTrailingDotAliasCannotSupplyOrRetireThePlainName() {
        // Simulate a volume where both lookups return the same file.
        put("plain", "story")
        Files.createLink(root.resolve("plain."), root.resolve("plain"))
        val files = mapOf("plain." to "story")
        assertEquals(Counts(downloaded = 1), sync(files))
        assertEquals("story", root.resolve("plain.").readText())
        assertEquals("story", root.resolve("plain\uff0e").readText())
        records.record(book("plain.", "story".toByteArray()))
        assertEquals(Counts(), sync(files))
        assertEquals("story", root.resolve("plain.").readText())
        assertEquals(setOf("plain\uff0e"), records.entries().keys)
    }

    @Test fun collisionsFailBeforeRecoveryEvenForDifferentBooksInTwoMappedFolders() {
        val interrupted = PendingAddition(book("old", "data".toByteArray()))
        records.pending = interrupted
        stage.resolve("partial").writeText("data")
        for ((a, b) in listOf(
            source to local,
            "Shelf:/One" to "Shelf\uff1a/Two",
            "Part:" to "Part\uff1a/Two",
        )) {
            for (names in listOf(listOf(a, b), listOf(b, a))) {
                val files = (listOf("first") + names).associateWith { "book" }
                assertThrows(IllegalArgumentException::class.java) { sync(files) }
                assertTrue(downloads.isEmpty())
                assertEquals(interrupted, records.pending)
                assertEquals("data", stage.resolve("partial").readText())
            }
        }
    }

    @Test fun cannotUseAnIgnoredNameAsAnotherBooksTranslation() {
        for ((listed, ignored) in listOf(source to local, local to source)) {
            assertThrows(IllegalArgumentException::class.java) { sync(mapOf(listed to "a"), setOf(ignored)) }
            assertTrue(downloads.isEmpty())
        }
    }

    @Test fun preexistingTranslationMustMatchBeforeAnyDownloads() {
        put(local, "different")
        val files = mapOf("first" to "first", source to "new bytes")
        val problem = assertThrows(IllegalStateException::class.java) { sync(files) }
        assertTrue(problem.message.orEmpty().contains(local))
        assertTrue(downloads.isEmpty())
        assertEquals(mapOf(local to "different"), readerFiles(root))
        assertTrue(records.entries().isEmpty())
        put(local, "new bytes")
        assertEquals(Counts(adopted = 1, downloaded = 1), sync(files))
        assertEquals(listOf("first"), downloads)
    }

    @Test fun anOccupiedTranslationFromAnEarlierPlanStopsTheRetryBeforeDownloads() {
        val files = mapOf("first" to "first", source to "story")
        val books = files.map { (name, data) -> book(name, data.toByteArray()) }
        assertThrows(IOException::class.java) {
            Destination(root, stage, records).synchronize(Manifest("lib", books, emptySet()), false,
                { throw IOException("offline") }, {}, {})
        }
        put(local, "reader file")
        assertThrows(IllegalStateException::class.java) { sync(files) }
        assertTrue(downloads.isEmpty())
        assertEquals(mapOf(local to "reader file"), readerFiles(root))
        Files.move(root.resolve(local), root.resolve("saved"))
        assertEquals(Counts(downloaded = 2), sync(files))
        assertEquals("reader file", root.resolve("saved").readText())
    }

    @Test fun resolvingATranslatedConflictCanStillReuseTheIndexedOriginal() {
        val files = mapOf(source to "book")
        put(source, "book")
        records.record(book(source, "book".toByteArray()))
        put(local, "note")
        assertThrows(IllegalStateException::class.java) { sync(files) }
        Files.move(root.resolve(local), root.resolve("saved"))
        assertEquals(Counts(moved = 1), sync(files))
        assertTrue(downloads.isEmpty())
        assertEquals(mapOf(local to "book", "saved" to "note"), readerFiles(root))
    }

    @Test fun movesOnlyVerifiedOriginalsAndLeavesTheirSidecarsInPlace() {
        val note = "$source.sdr/notes"
        val changed = "Two:.epub"
        put(note, "annotation")
        put(source, "one")
        put(changed, "old")
        val files = mapOf(source to "one", changed to "new")
        assertEquals(Counts(moved = 1, downloaded = 1), sync(files))
        assertEquals(listOf(changed), downloads)
        assertEquals(mapOf(
            note to "annotation", local to "one", changed to "old", "Two\uff1a.epub" to "new"
        ), readerFiles(root))
        assertEquals(Counts(), sync(files))
        assertEquals(Counts(removed = 2), sync(emptyMap()))
        assertEquals(mapOf(note to "annotation", changed to "old"), readerFiles(root))
    }

    @Test fun oldReservationPreventsMovingAnUnclaimedOriginalEvenWithTheRightBytes() {
        records.planCreations(listOf(source))
        put(source, "one")
        assertEquals(Counts(downloaded = 1), sync(mapOf(source to "one")))
        assertEquals(mapOf(source to "one", local to "one"), readerFiles(root))
    }

    @Test fun recheckingAMissingTranslationReusesAnIdenticalOriginal() {
        val files = mapOf(source to "story")
        sync(files)
        Files.createDirectories(root.resolve(source).parent)
        Files.move(root.resolve(local), root.resolve(source))
        assertEquals(Counts(moved = 1), sync(files, recheck = true))
        assertTrue(downloads.isEmpty())
        assertEquals(mapOf(local to "story"), readerFiles(root))
        assertEquals(Counts(), sync(files))
    }

    @Test fun interruptedDownloadDoesNotClaimTheOriginalBeforeTheMove() {
        put(source, "one")
        val names = listOf(source, "second")
        val files = names.map { book(it, "one".toByteArray()) }
        assertThrows(IOException::class.java) {
            Destination(root, stage, records).synchronize(Manifest("lib", files, emptySet()), false, {
                assertEquals("second", it.path)
                throw IOException("disconnected")
            }, {}, {})
        }
        assertEquals(mapOf(source to "one"), readerFiles(root))
        put(source, "new")
        assertEquals(Counts(downloaded = 1), sync(mapOf(source to "one")))
        assertEquals(mapOf(source to "new", local to "one"), readerFiles(root))
    }

    @Test fun changeBetweenVerificationAndMoveCannotRetireAnUnrelatedCopy() {
        put(source, "one")
        val files = listOf(source, "second").map { book(it, "one".toByteArray()) }
        val events = mutableListOf<Progress>()
        assertThrows(IllegalStateException::class.java) {
            Destination(root, stage, records).synchronize(Manifest("lib", files, emptySet()), false, {
                put(source, "two")
                "one".byteInputStream()
            }, {}, events::add)
        }
        assertEquals(SyncPhase.MOVES, events.last().phase)
        assertTrue(events.all { it.overallPercent in 0..99 })
        assertEquals(Counts(downloaded = 1), sync(mapOf(source to "one", "second" to "one")))
        assertEquals(mapOf(source to "two", local to "one", "second" to "one"), readerFiles(root))
    }

    @Test fun olderManagedSpellingsMoveLocallyOrStayPutIfIgnored() {
        val ignored = "Old: Book"
        for (path in listOf(source, ignored)) {
            put(path, "one")
            records.record(book(path, "one".toByteArray()))
        }
        assertEquals(Counts(moved = 1), sync(mapOf(source to "one"), setOf(ignored)))
        assertEquals(mapOf(local to "one", ignored to "one"), readerFiles(root))
        assertEquals(setOf(local), records.entries().keys)
    }

    @Test fun migrationDoesNotRetireAnEditedOriginalFromAnOlderReader() {
        put(source, "two")
        records.record(book(source, "one".toByteArray()))
        assertEquals(Counts(downloaded = 1), sync(mapOf(source to "one")))
        assertEquals(mapOf(local to "one", source to "two"), readerFiles(root))
        assertEquals(setOf(local), records.entries().keys)
    }

    @Test fun obsoleteLegacyFilesAreRemovedOnlyIfTheirIndexedContentsStillMatch() {
        val unchanged = "Obsolete?"
        val uncertain = "Unknown:"
        for (name in listOf(unchanged, uncertain)) {
            put(name, "original")
            records.record(book(name, "original".toByteArray()))
        }
        records.invalidate(uncertain)
        assertEquals(Counts(removed = 1), sync(emptyMap()))
        assertEquals(mapOf(uncertain to "original"), readerFiles(root))
        assertTrue(records.entries().isEmpty())
    }

    @Test fun checkUtf8BytesAfterTranslationBeforeStartingAnyTransfer() {
        val fits = ":".repeat(85)
        val tooLong = fits + "x"
        assertThrows(FileSystemException::class.java) {
            sync(mapOf("first" to "1", "$tooLong/book" to "2"))
        }
        assertTrue(downloads.isEmpty())
        assertEquals(Counts(downloaded = 1), sync(mapOf(fits to "story")))
        assertEquals("story", root.resolve("\uff1a".repeat(85)).readText())
    }

    @Test fun aValidTranslatedNameCanHaveAnOverlongDecomposedSpelling() {
        val stem = "\u00e9".repeat(126)
        val files = mapOf("$stem:" to "story")
        assertEquals(Counts(downloaded = 1), sync(files))
        assertEquals("story", root.resolve("$stem\uff1a").readText())
        assertEquals(Counts(), sync(files, recheck = true))
    }

    @Test fun aValidTranslatedPathCanHaveAnOverlongDecomposedSpelling() {
        // Exercise the actual Linux path limit. Other hosts can have shorter limits.
        assumeTrue(System.getProperty("os.name") == "Linux")
        val leaf = "\u00e9\uff1a"
        val remaining = 4095 - root.resolve(leaf).toString().toByteArray().size
        val prefix = (0 until 17).joinToString("/") { i ->
            val bytes = remaining / 17 + if (i < remaining % 17) 1 else 0
            "x".repeat(bytes - 1) // One byte per separator.
        }
        val target = root.resolve("$prefix/$leaf")
        assertEquals(4095, target.toString().toByteArray().size)
        val files = mapOf("$prefix/\u00e9:" to "story")
        assertEquals(Counts(downloaded = 1), sync(files))
        assertEquals("story", target.readText())
        assertEquals(Counts(), sync(files, recheck = true))
    }

    @Test fun boundTheWholeTranslatedPathBeforePairingOrRecovery() {
        val path = (":".repeat(85) + "/").repeat(16) + "end"
        val book = book(path, "new".toByteArray())
        assertThrows(FileSystemException::class.java) { Manifest("library", listOf(book), emptySet()).validate() }
        // The relative name fits, but the destination root pushes it past the limit.
        val relative = ("x".repeat(255) + "/").repeat(15) + "x".repeat(250)
        val interrupted = PendingAddition(book("old", "data".toByteArray()))
        records.pending = interrupted
        stage.resolve("partial").writeText("data")
        assertThrows(FileSystemException::class.java) { sync(mapOf(relative to "new")) }
        assertEquals(interrupted, records.pending)
        assertEquals("data", stage.resolve("partial").readText())
    }
}
