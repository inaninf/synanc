package dev.synanc.reader

import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal abstract class TestConnection(url: URL) : HttpsURLConnection(url) {
    override fun connect() {}
    override fun disconnect() {}
    override fun usingProxy() = false
    override fun getLocalCertificates() = null
    override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
    override fun getCipherSuite() = "TLS"
}

internal class ManifestResponse(
    url: URL,
    private val json: String,
    private val status: Int = 200,
    private val advertised: String? = null,
) : TestConnection(url) {
    override fun getResponseCode() = status
    override fun getHeaderField(name: String) = if (name == "Synanc-Sync-Version") advertised else null
    override fun getInputStream() = json.byteInputStream()
}
