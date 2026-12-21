package dev.synanc.reader

import java.net.Inet4Address
import java.net.InetAddress

private val localName = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.local")
internal val serviceName = Regex("[A-Za-z0-9][A-Za-z0-9 ._()#-]{0,62}")

internal fun pairingPort(record: ByteArray?): Int? {
    if (record == null || record.size !in 1..5) return null
    val text = record.toString(Charsets.US_ASCII)
    if (!text.all { it in '0'..'9' }) return null
    return text.toInt().takeIf { it in 1..65535 }
}

// DNS-SD supplies only an address suggestion. The pairing code independently pins the laptop.
internal fun nearbyAddress(host: ByteArray?, addresses: List<InetAddress>, port: Int): String? {
    if (port !in 1..65535) return null
    val name = host?.toString(Charsets.US_ASCII)
    if (name != null && localName.matches(name)) return "$name:$port"
    val ip = addresses.firstOrNull {
        it is Inet4Address && !it.isLoopbackAddress && (it.address[0].toInt() and 255) in 1..223
    } ?: return null
    return "${ip.hostAddress}:$port"
}
