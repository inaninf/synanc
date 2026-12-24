package dev.synanc.reader

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS

private class StalledRequest(url: URL, val responseHeaders: Boolean) : TestConnection(url) {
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
}

class RemoteTest {
    @Test fun stalledReportingNeverBlocksBookTransfersOrLosesTheFinalUpdate() {
        val received = LinkedBlockingQueue<Pair<String, String?>>()
        val release = CountDownLatch(1)
        val id = "0123456789abcdef"
        val json = """{"version":1,"library":"${"0".repeat(32)}","files":[],"ignored":[]}"""
        val remote = Remote("localhost", "a".repeat(64)) { url ->
            object : TestConnection(url) {
                override fun getHeaderField(name: String) = if (name == "Synanc-Sync-Id") id else null
                override fun getInputStream() = if (url.path.endsWith("manifest")) json.byteInputStream()
                    else "book".byteInputStream()
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode(): Int {
                    if (url.path != "/v1/progress") return 200
                    check(requestMethod == "POST" && !instanceFollowRedirects)
                    check(getRequestProperty("Synanc-Sync-Id") == id)
                    val header = getRequestProperty("Synanc-Progress")
                    received.add(header to getRequestProperty("Synanc-Overall-Percent"))
                    if (release.count > 0) {
                        check(release.await(10, SECONDS))
                        throw IOException("lost connection")
                    }
                    return 204
                }
            }
        }
        remote.manifest()
        val first = SyncReport("paths", 100, 1, 100, overallPercent = 0)
        val stopped = SyncReport("stopped", 30_000)
        try {
            remote.report(first)
            val legacy = """{"phase":"paths","elapsed_ms":100,"position":1,"total":100}"""
            val (header, overall) = checkNotNull(received.poll(5, SECONDS))
            assertEquals(JsonParser.parseString(legacy), JsonParser.parseString(header))
            assertEquals("0", overall)
            for (i in 1..9) remote.report(SyncReport("files", i * 3000L, i, 100))
            val book = book("local name", "book".toByteArray())
            remote.blob(book).use { assertEquals("book", it.reader().readText()) }
            remote.cancel()
            remote.report(stopped)
        } finally {
            release.countDown()
        }
        assertEquals(stopped.header() to null, received.poll(5, SECONDS))
    }

    private fun manifest(
        version: String, status: Int = 200, advertised: String? = null, extra: String = "",
    ): Manifest {
        val json = """{"version":$version,"library":"${"0".repeat(32)}","files":[],"ignored":[]$extra}"""
        val response = ManifestResponse(URL("https://localhost"), json, status, advertised)
        val result = Remote("localhost", "a".repeat(64)) { response }.manifest()
        assertEquals(BuildConfig.VERSION_NAME, response.getRequestProperty("Synanc-Reader-Version"))
        return result
    }

    @Test fun releaseInformationIsOptionalAndNeverControlsCompatibility() {
        assertNull(manifest("1").serverVersion)
        assertNull(manifest("1", extra = ""","server_version":false""").serverVersion)
        val future = manifest("1", extra = ""","server_version":"17.5.6","new_field":true""")
        assertEquals("17.5.6", future.serverVersion)
    }

    @Test fun acceptLargeIntegerSizesAndUnknownOptionalFields() {
        val digest = "a".repeat(64)
        val json = """{"files":[{"path":"book","size":9007199254740993,"sha256":"$digest","extra":[{}]}],
            "library":"${"0".repeat(32)}","ignored":["old"],"server_version":{},"version":1}"""
        val snapshot = readManifest(json.byteInputStream())
        assertEquals(listOf(Book("book", 9007199254740993L, digest)), snapshot.files)
        assertEquals(setOf("old"), snapshot.ignored)
        assertNull(snapshot.serverVersion)
    }

    @Test fun rejectUnusableOrAmbiguousManifestEntries() {
        val file = """{"path":"book","size":0,"sha256":"${"a".repeat(64)}"}"""
        fun reject(files: String = "", ignored: String = "") {
            val json = """{"version":1,"library":"${"0".repeat(32)}","files":[$files],"ignored":[$ignored]}"""
            assertThrows(json, IllegalArgumentException::class.java) { readManifest(json.byteInputStream()) }
        }
        for (size in listOf("-1", "0.25", "0.0", "\"0\"", "null", "9223372036854775808")) {
            reject(file.replace(":0,", ":$size,"))
        }
        for (path in listOf("", ".", "..", "/a", "a//b", "a/../b", "Cafe\\u0301", "\\ud800", "\\u0000")) {
            reject(file.replace("book", path))
            reject(ignored = "\"$path\"")
        }
        reject(file.replace("\"book\"", "false"))
        reject(file.replace("\"size\"", "\"size\":1,\"size\""))
        reject("$file,$file")
        reject("$file,${file.replace("book", "book/child")}")
        reject(file, "\"book\"")
        reject(ignored = "\"a\",\"a\"")
    }

    @Test fun rejectInvalidUtf8AndTrailingDocuments() {
        val prefix = """{"version":1,"library":"${"0".repeat(32)}","files":[],"ignored":[""""
        val suffix = """"]}"""
        val bytes = prefix.toByteArray() + byteArrayOf(0x80.toByte()) + suffix.toByteArray()
        assertThrows(IllegalArgumentException::class.java) { readManifest(bytes.inputStream()) }
        val json = prefix + "old" + suffix
        assertEquals(setOf("old"), readManifest(json.byteInputStream()).ignored)
        assertThrows(IllegalArgumentException::class.java) { readManifest((json + json).byteInputStream()) }
    }

    @Test fun incompatibleResponsesExplainWhichSideNeedsUpdating() {
        val future = assertThrows(IllegalArgumentException::class.java) { manifest("2") }
        assertTrue(future.message!!.startsWith("Update synanc on this reader"))
        for (fields in listOf("\"files\":{}", "\"ignored\":null", "\"files\":[{\"size\":\"lots\"}]")) {
            val message = assertThrows(IllegalArgumentException::class.java) {
                readManifest("""{$fields,"version":2}""".byteInputStream())
            }
            assertEquals(future.message, message.message)
        }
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
