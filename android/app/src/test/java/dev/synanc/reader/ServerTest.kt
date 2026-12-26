package dev.synanc.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import kotlin.system.measureNanoTime

internal class Server(
    exe: String,
    library: Path,
    state: Path,
    rotate: Boolean = false,
    listen: String = "127.0.0.1:0",
) : Closeable {
    private val log = Files.createTempFile(state, "server-", ".log").toFile()
    private val process = ProcessBuilder(exe, library.toString(), "--state-dir", state.toString(),
        "--listen", listen, if (rotate) "--rotate-pairing" else "--show-pairing").redirectError(log).start()
    val address: String
    val pairing: String

    init {
        try {
            // The server prints its address on stderr before the pairing code on stdout.
            pairing = process.inputStream.bufferedReader().use { it.readLine() }
                ?: error("Server stopped during startup.\n${log.readText()}")
            address = log.readLines().firstOrNull { it.startsWith("Listening on ") }
                ?.removePrefix("Listening on ") ?: error("Missing server address.\n${log.readText()}")
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun remote(code: String = pairing) = Remote(address, code) { it.openConnection(Proxy.NO_PROXY) }
    fun lastLogLine(): String = log.readLines().last()
    fun startupScan(): String = log.readLines().first { it.contains("files, hashed") }

    fun response(path: String, authenticated: Boolean = false): Pair<Int, String?> {
        val key = Base64.getUrlDecoder().decode(pairing)
        val trust = PinnedTrust(key.copyOf(32))
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val conn = URL(address + path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        conn.sslSocketFactory = tls.socketFactory
        conn.setHostnameVerifier { _, session -> trust.matches(session.peerCertificates[0] as X509Certificate) }
        if (authenticated) {
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(key.copyOfRange(32, 48))
            conn.setRequestProperty("Authorization", "Bearer $token")
        }
        return try {
            conn.responseCode to conn.getHeaderField("Synanc-Sync-Version")
        } finally {
            conn.disconnect()
        }
    }

    override fun close() {
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
    }
}

private class PairingSession(exe: String, state: Path, https: String, rotate: Boolean = false) : Closeable {
    private val process = ProcessBuilder(buildList {
        addAll(listOf(exe, "pairing", "--state-dir", state.toString(), "--listen", https.removePrefix("https://")))
        if (rotate) add("--rotate")
    }).start()
    private val diagnostics = process.errorStream.bufferedReader()
    val address: String
    val code: String

    init {
        try {
            code = process.inputStream.bufferedReader().readLine()
                ?: error("Could not start pairing: ${diagnostics.readText()}")
            check(code.matches(Regex("[0-9]{8}")))
            address = diagnostics.lineSequence().first { it.startsWith("Pairing address: ") }
                .removePrefix("Pairing address: ")
            check(address.startsWith("127.0.0.1:"))
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun pair(digits: String) = Socket(Proxy.NO_PROXY).use {
        PairingSocket(it).receive(address, digits, InetAddress::getAllByName)
    }

    fun wrongCode() = (if (code.startsWith('0')) "1" else "0") + code.drop(1)

    fun finished(success: Boolean) {
        assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        assertEquals(success, process.exitValue() == 0)
        assertFalse(diagnostics.readText().contains(code))
        assertThrows(IOException::class.java) { pair(code) }
    }

    override fun close() {
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        diagnostics.close()
    }
}

class ServerTest {
    @get:Rule val temp = TemporaryFolder()

    private fun serverExecutable(): String {
        val configured = System.getenv("SYNANC_TEST_SERVER")
        assumeNotNull(configured)
        return requireNotNull(configured)
    }

    @Test(timeout = 30_000) fun progressReachesTheManagedServerOverPinnedHttps() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = Files.createTempDirectory(temp.root.toPath(), "managed")
        val (origin, code) = Server(exe, library, state).use { it.address to it.pairing }
        val settings = JsonObject().apply {
            addProperty("library", library.toString())
            addProperty("listen", origin.removePrefix("https://"))
        }
        state.resolve("service.json").toFile().writeText(settings.toString())
        val process = ProcessBuilder(exe, "run-service", state.toString()).redirectErrorStream(true).start()
        try {
            val output = process.inputStream.bufferedReader()
            check(output.lineSequence().any { it.startsWith("Listening on ") })
            val remote = Remote(origin, code) { it.openConnection(Proxy.NO_PROXY) }
            remote.manifest()
            fun waitForObservation(phase: String): JsonObject {
                val record = state.resolve("versions.lock").toFile()
                repeat(500) {
                    // Poll the same live record as the dashboard. It can be mid-rewrite.
                    val observation = runCatching {
                        JsonParser.parseString(record.readText()).asJsonObject.getAsJsonObject("progress")
                    }.getOrNull()
                    if (observation?.getAsJsonObject("report")?.get("phase")?.asString == phase) return observation
                    Thread.sleep(10)
                }
                error("No $phase report reached the server")
            }
            remote.report(SyncReport("files", 8190, 3, 100, 7, 35, 51))
            val observation = waitForObservation("files")
            assertEquals(51, observation["overall_percent"].asInt)
            val current = observation.getAsJsonObject("report")
            assertFalse(current.has("overall_percent"))
            assertEquals(7, current["remaining_minutes"].asInt)
            assertEquals(35, current["percent"].asInt)
            assertEquals(8190, current["elapsed_ms"].asLong)
            remote.cancel()
            remote.report(SyncReport("stopped", 8460))
            assertEquals(8460, waitForObservation("stopped").getAsJsonObject("report")["elapsed_ms"].asLong)
        } finally {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        }
    }

    private fun populate(vararg roots: Path) {
        for (d in 0 until 50) {
            val folders = roots.map { Files.createDirectory(it.resolve("Author $d")) }
            for (i in 0 until 100) {
                val data = "book $d-$i".padEnd(4096, '.')
                for (folder in folders) folder.resolve("Title $i.epub").toFile().writeText(data)
            }
        }
    }

    @Test fun malformedSetupNamesTheFieldToFix() {
        fun problem(address: String, code: String) =
            assertThrows(IllegalArgumentException::class.java) {
                Remote(address, code) { error("unexpected connection") }
            }.message!!

        for (address in listOf("", "invalid address", "http://laptop:8787")) {
            assertTrue(problem(address, "").contains("HTTPS address"))
        }
        for (code in listOf("", "a".repeat(61), "a".repeat(63), "!".repeat(64))) {
            assertTrue(problem("laptop:8787", code).contains("64-character pairing code"))
        }
    }

    @Test(timeout = 30_000) fun shortCodeDeliversCredentialsForPinnedHttpsOnce() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        val bytes = "a book".toByteArray()
        Files.write(library.resolve("book"), bytes)
        Server(exe, library, state).use { server ->
            PairingSession(exe, state, server.address).use { session ->
                repeat(2) {
                    assertThrows(IOException::class.java) { session.pair(session.wrongCode()) }
                }
                val paired = session.pair(session.code)
                session.finished(success = true)
                assertEquals(server.address.removePrefix("https://"), paired.address)
                assertTrue(paired.credential == server.pairing)
                val remote = Remote(paired.address, paired.credential) { it.openConnection(Proxy.NO_PROXY) }
                var ticks = 0L
                val timings = SyncTimings { ++ticks * 1_000_000 }
                val book = remote.manifest(timings).files.single()
                assertEquals(1L, timings.millis(Step.MANIFEST))
                assertArrayEquals(bytes, remote.blob(book).use { it.readBytes() })
            }
        }
    }

    @Test(timeout = 30_000) fun threeWrongCodesCloseOnlyThePairingListener() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        Server(exe, library, state).use { server ->
            PairingSession(exe, state, server.address).use { session ->
                repeat(3) {
                    assertThrows(IOException::class.java) { session.pair(session.wrongCode()) }
                }
                session.finished(success = false)
            }
            assertTrue(server.remote().manifest().files.isEmpty())
            PairingSession(exe, state, server.address).use { session ->
                assertTrue(session.pair(session.code).credential == server.pairing)
            }
        }
    }

    @Test(timeout = 30_000) fun cancellingPairingClosesThePortWithoutUndoingRevocation() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        Server(exe, library, state).use { server ->
            val cancelled = PairingSession(exe, state, server.address, rotate = true)
            cancelled.close()
            assertThrows(IOException::class.java) { cancelled.pair(cancelled.code) }
            val denied = assertThrows(IOException::class.java) { server.remote().manifest() }
            assertTrue(denied.message!!.contains("401"))
            PairingSession(exe, state, server.address).use { session ->
                val replacement = session.pair(session.code)
                assertTrue(server.remote(replacement.credential).manifest().files.isEmpty())
                session.finished(success = true)
            }
        }
    }

    @Test(timeout = 30_000) fun rejectedSecondSessionCannotRotateTheFirstSessionsToken() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        Server(exe, library, state).use { server ->
            PairingSession(exe, state, server.address).use { first ->
                val second = ProcessBuilder(exe, "pairing", "--rotate", "--state-dir", state.toString(),
                    "--listen", server.address.removePrefix("https://")).start()
                try {
                    assertTrue(second.waitFor(5, TimeUnit.SECONDS))
                    assertNotEquals(0, second.exitValue())
                    assertTrue(second.errorStream.bufferedReader().readText().contains("another pairing"))
                } finally {
                    second.destroyForcibly()
                }
                val laptop = first.pair(first.code)
                assertTrue(server.remote(laptop.credential).manifest().files.isEmpty())
                first.finished(success = true)
            }
        }
    }

    @Test(timeout = 30_000) fun failedScanExplainsTheCauseOnTheLaptop() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        val invalid = Files.createDirectory(library.resolve(".synancignore"))
        val reason = ".synancignore must be a regular file"
        val startup = assertThrows(IllegalStateException::class.java) {
            Server(exe, library, state).use { fail("Invalid ignore file was accepted") }
        }
        assertTrue(startup.message, startup.message.orEmpty().contains(reason))

        Files.delete(invalid)
        Server(exe, library, state).use { server ->
            val remote = server.remote()
            Files.createDirectory(invalid)
            val failure = assertThrows(IOException::class.java) { remote.manifest() }
            assertEquals("Check the server output on the laptop. (HTTP 503)", failure.message)
            val line = server.lastLogLine()
            assertTrue(line, line.contains("scanning the library: $reason"))
            Files.delete(invalid)
            assertTrue(remote.manifest().files.isEmpty())
        }
    }

    @Test(timeout = 30_000) fun rotationRevokesTheOldCodeWithoutChangingTheLibraryOrCertificate() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        val bytes = "book contents".toByteArray()
        Files.write(library.resolve("Test.epub"), bytes)
        val (oldCode, manifest) = Server(exe, library, state).use { server ->
            server.pairing to server.remote().manifest()
        }
        val book = manifest.files.single()

        fun checkAccess(server: Server, code: String) {
            val revoked = server.remote(oldCode)
            val deniedList = assertThrows(IOException::class.java) { revoked.manifest() }
            val deniedBook = assertThrows(IOException::class.java) { revoked.blob(book).close() }
            assertTrue(deniedList.message.orEmpty().contains("HTTP 401"))
            assertTrue(deniedBook.message.orEmpty().contains("HTTP 401"))
            val replacement = server.remote(code)
            assertEquals(manifest, replacement.manifest())
            assertArrayEquals(bytes, replacement.blob(book).use { it.readBytes() })
        }

        val newCode = Server(exe, library, state, rotate = true).use { server ->
            assertTrue(server.startupScan().contains("hashed 0 (0 bytes)"))
            checkAccess(server, server.pairing)
            server.pairing
        }
        Server(exe, library, state).use { server ->
            assertTrue("Restart printed a different pairing code", server.pairing == newCode)
            checkAccess(server, newCode)
        }
    }

    @Test(timeout = 30_000) fun failedRotationLeavesTheCurrentPairingUsable() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        fun reject(reason: String, root: Path = library, listen: String = "127.0.0.1:0") {
            val failure = assertThrows(IllegalStateException::class.java) {
                Server(exe, root, state, rotate = true, listen = listen).use { fail("Unexpected rotation") }
            }
            assertTrue(failure.message, failure.message.orEmpty().contains(reason))
        }

        reject("no saved pairing")
        val original = Server(exe, library, state).use { server ->
            reject("stop all servers")
            server.pairing
        }
        reject("different library", root = temp.newFolder("other").toPath())
        val invalid = Files.createDirectory(library.resolve(".synancignore"))
        reject(".synancignore must be a regular file")
        Files.delete(invalid)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket ->
            reject("binding HTTPS listener", listen = "127.0.0.1:${socket.localPort}")
        }
        Server(exe, library, state).use { server ->
            assertTrue(server.remote(original).manifest().files.isEmpty())
        }
    }

    @Test(timeout = 30_000) fun localRotationRevokesAccessWithoutRestartingHttps() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        val bytes = "new edition".toByteArray()
        Files.write(library.resolve("Book.epub"), bytes)
        fun pairing(vararg options: String): String {
            val command = ProcessBuilder(exe, "pairing", "--print-only", "--state-dir", state.toString(), *options)
            val process = command.start()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(process.errorStream.bufferedReader().readText(), 0, process.exitValue())
            return process.inputStream.bufferedReader().readLines().single()
        }
        val replacement = Server(exe, library, state).use { server ->
            val oldCode = pairing()
            assertTrue(oldCode == server.pairing)
            val old = server.remote(oldCode)
            val before = old.manifest()
            val book = before.files.single()
            assertArrayEquals(bytes, old.blob(book).use { it.readBytes() })

            val next = pairing("--rotate")
            assertTrue(next != oldCode && pairing() == next)
            val denied = assertThrows(IOException::class.java) { old.manifest() }
            assertTrue(denied.message.orEmpty().contains("HTTP 401"))
            val deniedBook = assertThrows(IOException::class.java) { old.blob(book).close() }
            assertTrue(deniedBook.message.orEmpty().contains("HTTP 401"))
            val fresh = server.remote(next)
            assertEquals(before, fresh.manifest())
            assertArrayEquals(bytes, fresh.blob(book).use { it.readBytes() })
            next
        }
        assertTrue(pairing() == replacement)
        Server(exe, library, state).use { server ->
            assertTrue(server.pairing == replacement)
            assertEquals(1, server.remote(replacement).manifest().files.size)
        }
    }

    @Test(timeout = 30_000) fun filenameTranslationIsLocalToTheReader() {
        val library = temp.newFolder("source").toPath()
        val root = temp.newFolder("reader").toPath()
        val dest = Destination(root, Files.createTempDirectory(root, ".synanc-"), MemoryRecords())
        val path = "Shelf: I/Part: 1.epub"
        val local = "Shelf\uff1a I/Part\uff1a 1.epub"
        val source = library.resolve(path)
        Files.createDirectories(source.parent)
        source.toFile().writeText("one")
        Server(serverExecutable(), library, temp.newFolder("state").toPath()).use { server ->
            val remote = server.remote()
            fun sync() = dest.synchronize(remote.manifest(), false, remote::blob, {}, {})
            assertEquals(path, remote.manifest().files.single().path)
            assertEquals(Counts(downloaded = 1), sync())
            assertEquals(mapOf(local to "one"), readerFiles(root))
            val rules = library.resolve(".synancignore").toFile()
            rules.writeText("*:*\n")
            assertEquals(setOf(path), remote.manifest().ignored)
            assertEquals(Counts(), sync())
            assertTrue(dest.records.entries().isEmpty())
            rules.writeText("")
            assertEquals(Counts(adopted = 1), sync())
            assertEquals("one", source.toFile().readText())
            source.toFile().writeText("updated")
            assertEquals(Counts(downloaded = 1), sync())
            assertEquals(mapOf(local to "updated"), readerFiles(root))
        }
    }

    @Test(timeout = 30_000) fun ignoredFormerFileCanBeAVisibleDirectory() {
        val library = temp.newFolder("source").toPath()
        val shelf = library.resolve("Shelf")
        shelf.toFile().writeText("previous")
        Server(serverExecutable(), library, temp.newFolder("state").toPath()).use { server ->
            val remote = server.remote()
            fun reader(name: String): Destination {
                val root = temp.newFolder(name).toPath()
                return Destination(root, Files.createTempDirectory(root, ".synanc-"), MemoryRecords())
            }
            val existing = reader("existing")
            existing.synchronize(remote.manifest(), false, remote::blob, {}, {})
            Files.move(shelf, temp.root.toPath().resolve("previous"))
            Files.createDirectory(shelf)
            shelf.resolve("book.epub").toFile().writeText("story")
            library.resolve(".synancignore").toFile().writeText("*\n!*/\n!*.epub\n")
            val manifest = remote.manifest()
            assertEquals(setOf("Shelf"), manifest.ignored)
            assertEquals(listOf("Shelf/book.epub"), manifest.files.map { it.path })
            assertThrows(IllegalArgumentException::class.java) {
                existing.synchronize(manifest, false, remote::blob, {}, {})
            }
            assertEquals(mapOf("Shelf" to "previous"), readerFiles(existing.root))
            val saved = temp.root.toPath().resolve("saved")
            Files.move(existing.root.resolve("Shelf"), saved)
            for (destination in listOf(existing, reader("fresh"))) {
                val result = destination.synchronize(manifest, false, remote::blob, {}, {})
                assertEquals(Counts(downloaded = 1), result)
                assertEquals(mapOf("Shelf/book.epub" to "story"), readerFiles(destination.root))
                assertEquals(Counts(), destination.synchronize(remote.manifest(), false,
                    { error("Repeated download") }, {}, {}))
            }
            assertEquals("previous", saved.toFile().readText())
        }
    }

    @Test(timeout = 120_000) fun generatedHistoriesOverHttps() {
        val exe = serverExecutable()
        val seed = System.getenv("SYNANC_TEST_SEED")?.toInt()
        val seeds = if (seed == null) listOf(0, 1, 25, 48) else listOf(seed)
        var conflicts = 0
        for (case in seeds) {
            val library = temp.newFolder("source-$case").toPath()
            val state = temp.newFolder("state-$case").toPath()
            val reader = temp.newFolder("reader-$case").toPath()
            Server(exe, library, state).use { server ->
                conflicts += checkServerHistory(case, reader, library, server.remote())
            }
        }
        println("Checked HTTPS histories $seeds with $conflicts withdrawn books")
    }

    @Test(timeout = 30_000) fun onlyAuthenticatedManifestRequestsGetProtocolAdvice() {
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        Server(serverExecutable(), library, state).use { server ->
            assertNotNull(server.remote().manifest().serverVersion)
            assertEquals(401 to null, server.response("/v2/manifest"))
            assertEquals(406 to "1", server.response("/v2/manifest", authenticated = true))
            assertEquals(404 to null, server.response("/v2/blobs/unknown", authenticated = true))
        }
    }

    @Test(timeout = 120_000) fun pairedReaderAdoptsThenPullsOneAdditionAfterServerRestart() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val reader = temp.newFolder("reader").toPath()
        val state = temp.newFolder("state").toPath()
        val stage = Files.createTempDirectory(reader, ".synanc-")
        val destination = Destination(reader, stage, MemoryRecords())
        populate(library, reader)
        val code = Server(exe, library, state).use { server ->
            assertEquals(401 to null, server.response("/v1/manifest"))
            assertEquals(401 to null, server.response("/v1/blobs/unknown"))
            fun wrongByte(index: Int): String {
                val key = Base64.getUrlDecoder().decode(server.pairing)
                key[index] = key[index].inc()
                return Base64.getUrlEncoder().withoutPadding().encodeToString(key)
            }
            val first = server.remote().manifest()
            assertThrows(SSLException::class.java) { server.remote(wrongByte(0)).manifest() }
            val denied = assertThrows(IOException::class.java) { server.remote(wrongByte(32)).manifest() }
            assertEquals("Check the pairing code. (HTTP 401)", denied.message)
            val adopted = destination.synchronize(first, false, { error("unexpected download") }, {}, {})
            assertEquals(5000, adopted.adopted)
            server.pairing
        }
        Server(exe, library, state).use { server ->
            assertEquals(code, server.pairing)
            val remote = server.remote(code)
            val bytes = ByteArray(1024 * 1024) { it.toByte() }
            Files.write(library.resolve("New #1.epub"), bytes)
            var requests = 0
            val elapsed = measureNanoTime {
                val manifest = remote.manifest()
                val added = destination.synchronize(manifest, false, {
                    requests++
                    remote.blob(it)
                }, {}, {})
                assertEquals(Counts(downloaded = 1), added)
            }
            assertEquals(1, requests)
            assertArrayEquals(bytes, Files.readAllBytes(reader.resolve("New #1.epub")))
            val scan = server.lastLogLine()
            assertTrue(scan, scan.contains("hashed 1 (1048576 bytes)"))
            println("5000 existing books + one 1 MiB addition: ${elapsed / 1_000_000} ms; $scan")
            val again = destination.synchronize(remote.manifest(), false,
                { error("unexpected download") }, {}, {})
            assertEquals(Counts(), again)
        }
    }

    @Test(timeout = 120_000) fun emptyReaderResumesWithoutRepeatingCompletedDownloads() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val state = temp.newFolder("state").toPath()
        val reader = temp.newFolder("reader").toPath()
        val stage = Files.createTempDirectory(reader, ".synanc-")
        val records = MemoryRecords()
        val requested = mutableSetOf<String>()
        populate(library)

        val pairing = Server(exe, library, state).use { server ->
            val remote = server.remote()
            val first = Destination(reader, stage, records)
            assertThrows(InterruptedIOException::class.java) {
                first.synchronize(remote.manifest(), false, { book ->
                    if (requested.size == 1500) throw InterruptedIOException("Interrupted initial sync")
                    assertTrue("Repeated download: ${book.path}", requested.add(book.path))
                    remote.blob(book)
                }, {}, {})
            }
            assertEquals(1500, requested.size)
            assertEquals(requested, records.entries().keys)
            assertEquals(requested, fileNames(reader))
            server.pairing
        }

        Server(exe, library, state).use { server ->
            val remote = server.remote(pairing)
            val retry = Destination(reader, stage, records)
            val result = retry.synchronize(remote.manifest(), false, { book ->
                assertTrue("Repeated download: ${book.path}", requested.add(book.path))
                remote.blob(book)
            }, {}, {})
            assertEquals(Counts(downloaded = 3500), result)
            assertEquals(fileNames(library), requested)
            assertEquals(requested, records.entries().keys)
            assertEquals(requested, fileNames(reader))
            assertContents(library, reader, requested)
        }
    }

    @Test(timeout = 120_000) fun replacementReaderRebuildsItsIndexFromASurvivingCard() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val card = temp.newFolder("card").toPath()
        val state = temp.newFolder("state").toPath()
        populate(library, card)
        val missing = "Author 0/Title 2.epub"
        val revised = "Author 0/Title 3.epub"
        val retired = "Author 0/Title 4.epub"
        val note = "Author 0/Title 4.sdr/notes.txt"
        Files.delete(card.resolve(missing))
        library.resolve(revised).toFile().writeText("corrected edition".padEnd(4096, '.'))
        Files.delete(library.resolve(retired))
        Files.createDirectories(card.resolve(note).parent)
        card.resolve(note).toFile().writeText("reader annotation")

        Server(exe, library, state).use { server ->
            val remote = server.remote()
            val records = MemoryRecords()
            val fresh = Destination(card, Files.createTempDirectory(card, ".synanc-"), records)
            val requested = mutableListOf<String>()
            val result = fresh.synchronize(remote.manifest(), false, { book ->
                requested.add(book.path)
                remote.blob(book)
            }, {}, {})
            assertEquals(Counts(adopted = 4997, downloaded = 2), result)
            assertEquals(setOf(missing, revised), requested.toSet())
            val again = fresh.synchronize(remote.manifest(), false, { error("unexpected download") }, {}, {})
            assertEquals(Counts(), again)
            val expected = fileNames(library)
            assertEquals(expected, records.entries().keys)
            assertEquals(expected + retired + note, fileNames(card))
            assertContents(library, card, expected)
            assertEquals("book 0-4".padEnd(4096, '.'), card.resolve(retired).toFile().readText())
            assertEquals("reader annotation", card.resolve(note).toFile().readText())
        }
    }

    @Test(timeout = 30_000) fun serverOutageBetweenDownloadsPreservesProgressAndDefersRemoval() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val reader = temp.newFolder("reader").toPath()
        val state = temp.newFolder("state").toPath()
        val stage = Files.createTempDirectory(reader, ".synanc-")
        val records = MemoryRecords()
        val added = "New.epub"
        val updated = "Revised.epub"
        val removed = "Withdrawn.epub"
        library.resolve(updated).toFile().writeText("first edition")
        library.resolve(removed).toFile().writeText("withdrawn")

        val pairing = Server(exe, library, state).use { server ->
            val remote = server.remote()
            val destination = Destination(reader, stage, records)
            destination.synchronize(remote.manifest(), false, remote::blob, {}, {})
            library.resolve(added).toFile().writeText("new book")
            library.resolve(updated).toFile().writeText("second edition")
            Files.delete(library.resolve(removed))

            val batch = remote.manifest()
            assertThrows(IOException::class.java) {
                destination.synchronize(batch, false, { book ->
                    if (book.path == updated) server.close()
                    remote.blob(book)
                }, {}, {})
            }
            assertEquals("new book", reader.resolve(added).toFile().readText())
            assertEquals("first edition", reader.resolve(updated).toFile().readText())
            assertEquals("withdrawn", reader.resolve(removed).toFile().readText())
            assertEquals(setOf(added, updated, removed), records.entries().keys)
            assertFalse(Files.exists(stage.resolve("partial")))
            server.pairing
        }

        library.resolve(updated).toFile().writeText("latest edition while offline")
        Server(exe, library, state).use { server ->
            val remote = server.remote(pairing)
            val retry = Destination(reader, stage, records)
            val result = retry.synchronize(remote.manifest(), false, { book ->
                assertEquals(updated, book.path)
                remote.blob(book)
            }, {}, {})
            assertEquals(Counts(downloaded = 1, removed = 1), result)
            assertEquals("latest edition while offline", reader.resolve(updated).toFile().readText())
            assertEquals(setOf(added, updated), fileNames(reader))
            assertEquals(setOf(added, updated), records.entries().keys)
        }
    }

    @Test(timeout = 120_000) fun thousandChangesSurviveAnInterruptedUpdate() {
        val exe = serverExecutable()
        val library = temp.newFolder("source").toPath()
        val reader = temp.newFolder("reader").toPath()
        val state = temp.newFolder("state").toPath()
        val stage = Files.createTempDirectory(reader, ".synanc-")
        val records = MemoryRecords()
        val destination = Destination(reader, stage, records)
        populate(library, reader)
        val note = "Author 0/Title 1.sdr/notes.txt"
        Files.createDirectories(reader.resolve(note).parent)
        reader.resolve(note).toFile().writeText("reader annotation")
        library.resolve(".synancignore").toFile().writeText("*.tmp\n")
        Server(exe, library, state).use { server ->
            val remote = server.remote()
            val first = destination.synchronize(remote.manifest(), false, { error("unexpected download") }, {}, {})
            assertEquals(Counts(adopted = 5000), first)

            // 400 additions, 300 moves or renames, 200 replacements and 100 removals.
            val additions = Files.createDirectories(library.resolve("Additions/New series"))
            for (i in 0 until 400) {
                val folder = Files.createDirectories(additions.resolve("Volume ${i / 10}"))
                folder.resolve("Book #$i.epub").toFile().writeText("new book $i")
            }
            additions.resolve("download.tmp").toFile().writeText("unfinished")
            Files.move(library.resolve("Author 0"), library.resolve("Collected works"))
            val moved = Files.createDirectories(library.resolve("Anthologies/Stories"))
            for (i in 0 until 100) {
                val name = "Title $i.epub"
                val old = library.resolve("Author 1/$name")
                Files.move(old, old.resolveSibling("Retitled $i.epub"))
                Files.move(library.resolve("Author 2/$name"), moved.resolve(name))
                val revised = library.resolve("Author 3/$name")
                val originalTime = Files.getLastModifiedTime(revised)
                revised.toFile().writeText("revised $i".padEnd(4096, '.'))
                Files.setLastModifiedTime(revised, originalTime)
                library.resolve("Author 4/$name").toFile().writeText("longer edition $i".padEnd(8192, '.'))
                Files.delete(library.resolve("Author 5/$name"))
            }

            val batch = remote.manifest()
            val stale = "Author 4/Title 50.epub"
            val completed = mutableSetOf<String>()
            val failure = assertThrows(IOException::class.java) {
                destination.synchronize(batch, false, { book ->
                    if (book.path == stale) library.resolve(stale).toFile().writeText("newest edition")
                    remote.blob(book).also { completed.add(book.path) }
                }, {}, {})
            }
            assertTrue("After ${completed.size} transfers: $failure", failure.message!!.contains("409"))
            assertTrue(server.lastLogLine().contains(stale))
            assertTrue(completed.size >= 400)
            assertEquals("book 4-50".padEnd(4096, '.'), reader.resolve(stale).toFile().readText())
            assertFalse(Files.exists(stage.resolve("partial")))
            for (i in 0 until 100) {
                for (author in listOf(0, 1, 2, 5)) {
                    val path = reader.resolve("Author $author/Title $i.epub")
                    assertEquals("book $author-$i".padEnd(4096, '.'), path.toFile().readText())
                }
            }

            val retry = Destination(reader, stage, records)
            val retried = retry.synchronize(remote.manifest(), false, { book ->
                assertTrue("Repeated download: ${book.path}", completed.add(book.path))
                remote.blob(book)
            }, {}, {})
            assertEquals(600, completed.size)
            assertEquals(300, retried.moved)
            assertEquals(100, retried.removed)
            println("Mixed update downloaded ${completed.size} books including ${retried.downloaded} on retry")
            val expected = fileNames(library).filterNot { it == ".synancignore" || it.endsWith(".tmp") }.toSet()
            assertEquals(5300, expected.size)
            assertEquals(expected + note, fileNames(reader))
            assertEquals(expected, records.entries().keys)
            assertContents(library, reader, expected)
            assertEquals("reader annotation", reader.resolve(note).toFile().readText())
            val again = retry.synchronize(remote.manifest(), false, { error("unexpected download") }, {}, {})
            assertEquals(Counts(), again)
        }
    }

    private fun assertContents(library: Path, reader: Path, expected: Set<String>) {
        for (path in expected) {
            val bytes = Files.readAllBytes(library.resolve(path))
            assertArrayEquals(path, bytes, Files.readAllBytes(reader.resolve(path)))
        }
    }

    private fun fileNames(root: Path): Set<String> = Files.walk(root).use { paths ->
        paths.iterator().asSequence().filter { Files.isRegularFile(it) }
            .map { root.relativize(it).toString() }.toSet()
    }
}
