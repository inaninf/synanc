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

private class StalledRequest(url: URL, val responseHeaders: Boolean) : HttpsURLConnection(url) {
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
