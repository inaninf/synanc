package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.HttpsURLConnection

private open class StalledRequest(url: URL, val responseHeaders: Boolean) : HttpsURLConnection(url) {
    val started = CountDownLatch(1)
    val disconnected = CountDownLatch(1)

    private fun stall(): Nothing {
        started.countDown()
        check(disconnected.await(10, SECONDS)) { "Request timed out instead of being cancelled" }
        throw IOException("Disconnected")
    }

    override fun getResponseCode() = if (responseHeaders) stall() else 200
    override fun getInputStream() = object : InputStream() {
        override fun read(): Int = stall()
    }
    override fun disconnect() = disconnected.countDown()
    override fun connect() {}
    override fun usingProxy() = false
    override fun getLocalCertificates() = null
    override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
    override fun getCipherSuite() = "TLS"
}

class RemoteTest {
    private fun manifest(
        version: String, status: Int = 200, advertised: String? = null, extra: String = "",
    ): Manifest {
        val json = """{"version":$version,"library":"${"0".repeat(32)}","files":[],"ignored":[]$extra}"""
        return Remote("localhost", "a".repeat(64)) { url ->
            object : StalledRequest(url, false) {
                override fun getResponseCode(): Int {
                    assertEquals(BuildConfig.VERSION_NAME, getRequestProperty("Synanc-Reader-Version"))
                    return status
                }
                override fun getHeaderField(name: String) = if (name == "Synanc-Sync-Version") advertised else null
                override fun getInputStream() = json.byteInputStream()
            }
        }.manifest()
    }

    @Test fun releaseInformationIsOptionalAndNeverControlsCompatibility() {
        assertNull(manifest("1").serverVersion)
        assertNull(manifest("1", extra = ""","server_version":false""").serverVersion)
        val future = manifest("1", extra = ""","server_version":"17.5.6","new_field":true""")
        assertEquals("17.5.6", future.serverVersion)
    }

    @Test fun incompatibleResponsesExplainWhichSideNeedsUpdating() {
        val future = assertThrows(IllegalArgumentException::class.java) { manifest("2") }
        assertTrue(future.message!!.startsWith("Update synanc on this reader"))
        val unavailable = assertThrows(IOException::class.java) { manifest("1", 406, "2") }
        assertEquals("${future.message} (HTTP 406)", unavailable.message)
        assertTrue(compatibilityError(1, 2).startsWith("Update synanc on the laptop"))
        for (invalid in listOf("null", "1.5", "\"1\"", "-1")) {
            val failure = assertThrows(IllegalArgumentException::class.java) { manifest(invalid) }
            assertTrue(failure.message!!.startsWith("Invalid sync protocol"))
        }
        for (status in listOf(401, 404, 503)) {
            val failure = assertThrows(IOException::class.java) { manifest("1", status, "2") }
            assertFalse(failure.message!!.contains("Update"))
        }
    }

    @Test fun cancellingManifestOrBlobReleasesTheWorker() {
        val worker = Executors.newSingleThreadExecutor()
        val url = URL("https://localhost")
        val item = book("book", "one".toByteArray())
        try {
            for (manifest in listOf(true, false)) for (headers in listOf(true, false)) {
                val connection = StalledRequest(url, headers)
                val remote = Remote(url.toString(), "a".repeat(64)) { connection }
                val request = worker.submit {
                    assertThrows(IOException::class.java) {
                        if (manifest) remote.manifest() else remote.blob(item).use { it.readBytes() }
                    }
                }
                try {
                    assertTrue(connection.started.await(3, SECONDS))
                    remote.cancel()
                    request.get(3, SECONDS)
                    assertThrows(InterruptedIOException::class.java) { remote.manifest() }
                } finally {
                    connection.disconnect()
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun cancellingDuringSetupNeverStartsTheRequest() {
        val connection = StalledRequest(URL("https://localhost"), responseHeaders = true)
        lateinit var remote: Remote
        remote = Remote("localhost", "a".repeat(64)) {
            remote.cancel()
            connection
        }
        assertThrows(InterruptedIOException::class.java) { remote.manifest() }
        assertEquals(1L, connection.started.count)
        assertEquals(0L, connection.disconnected.count)
    }
}
