package dev.synanc.reader

import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.URLConnection
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

internal const val SYNC_PROTOCOL = 1
private const val MANIFEST_PATH = "/v$SYNC_PROTOCOL/manifest"
private val releaseNumber = Regex("[0-9]+(?:\\.[0-9]+)*")

internal fun compatibilityError(laptop: Int?, reader: Int = SYNC_PROTOCOL): String = when {
    laptop == null || laptop <= 0 || laptop == reader ->
        "Invalid sync protocol response. Check the synanc server on the laptop."
    laptop > reader -> "Update synanc on this reader. The laptop uses sync v$laptop and this reader uses v$reader."
    else -> "Update synanc on the laptop. This reader uses sync v$reader and the laptop uses v$laptop."
}

internal class PinnedTrust(private val pin: ByteArray) : X509TrustManager {
    fun matches(cert: X509Certificate): Boolean =
        MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(cert.encoded))

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val cert = chain?.firstOrNull() ?: throw CertificateException("Missing laptop certificate")
        if (!matches(cert)) throw CertificateException("Laptop certificate does not match the pairing code")
        cert.checkValidity()
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates are unsupported")
    }
}

internal fun laptopOrigin(address: String, help: String): URI {
    val uri = try {
        URI(if ("://" in address) address else "https://$address")
    } catch (_: URISyntaxException) {
        throw IllegalArgumentException(help)
    }
    require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
        uri.query == null && uri.fragment == null && (uri.path.isEmpty() || uri.path == "/") &&
        (uri.port == -1 || uri.port in 1..65535)) { help }
    return uri
}

internal class Remote(address: String, code: String, private val connect: (URL) -> URLConnection) {
    @Volatile var cancelled = false
        private set
    @Volatile private var active: HttpsURLConnection? = null
    private val origin: URI
    private val auth: String
    private val socketFactory: SSLSocketFactory
    private val hostnameVerifier: HostnameVerifier

    init {
        origin = laptopOrigin(address, "Enter the laptop's HTTPS address and port, for example 192.168.1.10:8787")
        val key = try {
            Base64.getUrlDecoder().decode(code.trim())
        } catch (_: IllegalArgumentException) {
            null
        }
        require(key != null && key.size == 48) { "Enter the 64-character pairing code printed by the laptop" }
        val trust = PinnedTrust(key.copyOfRange(0, 32))
        auth = "Bearer " + Base64.getUrlEncoder().withoutPadding().encodeToString(key.copyOfRange(32, 48))
        // HTTPS pools connections by socket factory. Keep one per paired sync.
        socketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
        hostnameVerifier = HostnameVerifier { _, session ->
            val cert = session.peerCertificates.firstOrNull() as? X509Certificate
            cert != null && trust.matches(cert)
        }
    }

    fun cancel() {
        if (cancelled) return
        cancelled = true
        active?.let { connection ->
            // Disconnect may block. The single sync worker is waiting for this response.
            thread(name = "synanc-cancel") { connection.disconnect() }
        }
    }

    fun checkRunning() {
        if (cancelled) throw InterruptedIOException()
    }

    // Each sync uses one Remote and closes a response before opening the next.
    private fun open(path: String): InputStream {
        checkRunning()
        val conn = connect(origin.resolve(path).toURL()) as HttpsURLConnection
        try {
            conn.sslSocketFactory = socketFactory
            conn.hostnameVerifier = hostnameVerifier
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("Authorization", auth)
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (path == MANIFEST_PATH) conn.setRequestProperty("Synanc-Reader-Version", BuildConfig.VERSION_NAME)
            active = conn
            checkRunning()
            val status = conn.responseCode
            if (status != 200) {
                val message = when (status) {
                    401 -> "Check the pairing code."
                    406 -> compatibilityError(conn.getHeaderField("Synanc-Sync-Version")?.toIntOrNull())
                    409 -> "A book changed or became unavailable on the laptop. Sync again."
                    503 -> "Check the server output on the laptop."
                    else -> "The laptop could not complete the request."
                }
                throw IOException("$message (HTTP $status)")
            }
            return object : FilterInputStream(conn.inputStream) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    checkRunning()
                    return super.read(bytes, offset, length)
                }

                override fun close() {
                    try {
                        super.close()
                    } finally {
                        active = null
                    }
                }
            }
        } catch (e: Exception) {
            active = null
            conn.disconnect()
            throw e
        }
    }

    fun manifest(timings: SyncTimings? = null): Manifest = timings.measure(Step.MANIFEST) {
        val json = open(MANIFEST_PATH).bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        // getInt coerces strings and truncates fractional numbers, including 1.5 to 1.
        val version = json.opt("version") as? Int
        require(version == SYNC_PROTOCOL) { compatibilityError(version) }
        val serverVersion = (json.opt("server_version") as? String)?.takeIf {
            it.length <= 32 && releaseNumber.matches(it)
        }
        val library = json.getString("library")
        require(Regex("[0-9a-f]{32}").matches(library)) { "Invalid library identity" }
        val files = json.getJSONArray("files")
        val books = List(files.length()) { i ->
            val entry = files.getJSONObject(i)
            Book(entry.getString("path"), entry.getLong("size"), entry.getString("sha256"))
        }
        val ignored = json.getJSONArray("ignored")
        Manifest(library, books, (0 until ignored.length()).map { ignored.getString(it) }.toSet(), serverVersion)
    }

    fun blob(book: Book): InputStream = open("/v$SYNC_PROTOCOL/blobs/${book.sha256}")
}
