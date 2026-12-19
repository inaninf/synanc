package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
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

private class Server(exe: String, library: Path, state: Path) : Closeable {
    private val process = ProcessBuilder(exe, library.toString(), "--state-dir", state.toString(),
        "--listen", "127.0.0.1:0", "--show-pairing").start()
    private val log = process.errorStream.bufferedReader()
    val address = generateSequence { log.readLine() }.first { it.startsWith("Listening on ") }
        .removePrefix("Listening on ")
    val pairing: String = process.inputStream.bufferedReader().readLine()
    fun remote(code: String = pairing) = Remote(address, code) { it.openConnection(Proxy.NO_PROXY) }
    fun scanLog(): String = log.readLine()

    fun statusWithoutToken(path: String): Int {
        val trust = PinnedTrust(Base64.getUrlDecoder().decode(pairing).copyOf(32))
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val conn = URL(address + path).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        conn.sslSocketFactory = tls.socketFactory
        conn.setHostnameVerifier { _, session -> trust.matches(session.peerCertificates[0] as X509Certificate) }
        return try { conn.responseCode } finally { conn.disconnect() }
    }

    override fun close() {
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        log.close()
    }
}

class ServerTest {
    @get:Rule val temp = TemporaryFolder()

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

    @Test(timeout = 120_000) fun pairedReaderAdoptsThenPullsOneAdditionAfterServerRestart() {
        val configured = System.getenv("SYNANC_TEST_SERVER")
        assumeNotNull(configured)
        val exe = requireNotNull(configured)
        val library = temp.newFolder("source").toPath()
        val reader = temp.newFolder("reader").toPath()
        val state = temp.newFolder("state").toPath()
        val stage = Files.createTempDirectory(reader, ".synanc-")
        val destination = Destination(reader, stage, MemoryRecords())
        for (d in 0 until 50) {
            val src = Files.createDirectory(library.resolve("Author $d"))
            val dst = Files.createDirectory(reader.resolve("Author $d"))
            for (i in 0 until 100) {
                val data = "book $d-$i".padEnd(4096, '.')
                src.resolve("Title $i.epub").toFile().writeText(data)
                dst.resolve("Title $i.epub").toFile().writeText(data)
            }
        }
        val code = Server(exe, library, state).use { server ->
            assertEquals(401, server.statusWithoutToken("/v1/manifest"))
            assertEquals(401, server.statusWithoutToken("/v1/blobs/unknown"))
            fun wrongByte(index: Int): String {
                val key = Base64.getUrlDecoder().decode(server.pairing)
                key[index] = key[index].inc()
                return Base64.getUrlEncoder().withoutPadding().encodeToString(key)
            }
            assertThrows(SSLException::class.java) { server.remote(wrongByte(0)).manifest() }
            val denied = assertThrows(IOException::class.java) { server.remote(wrongByte(32)).manifest() }
            assertTrue(denied.message!!.contains("401"))
            val first = server.remote().manifest()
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
            val scan = server.scanLog()
            assertTrue(scan, scan.contains("hashed 1 (1048576 bytes)"))
            println("5000 existing books + one 1 MiB addition: ${elapsed / 1_000_000} ms; $scan")
            val again = destination.synchronize(remote.manifest(), false,
                { error("unexpected download") }, {}, {})
            assertEquals(Counts(), again)
        }
    }
}
