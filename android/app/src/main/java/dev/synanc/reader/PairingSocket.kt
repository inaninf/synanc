package dev.synanc.reader

import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit

internal class PairedLaptop(val address: String, val credential: String)

internal class PairingSocket(private val socket: Socket) {
    private var deadline = 0L

    fun receive(address: String, digits: String, resolve: (String) -> Array<InetAddress>): PairedLaptop {
        val help = "Enter the laptop address and the temporary port shown with the eight digits."
        val origin = laptopOrigin(address, help)
        require(origin.port > 0) { help }
        require(digits.length == 8 && digits.all { it in '0'..'9' }) { "Enter all eight digits." }
        val addresses = resolve(origin.host)
        val host = addresses.firstOrNull { it is Inet4Address } ?: addresses.first()
        socket.connect(InetSocketAddress(host, origin.port), 5_000)
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val data = pair(digits.toByteArray(Charsets.US_ASCII))
            ?: throw IOException("Could not verify the pairing code.")
        require(data.size == 66)
        val port = ((data[0].toInt() and 255) shl 8) or (data[1].toInt() and 255)
        require(port != 0)
        val server = URI("https", null, origin.host, port, null, null, null)
        return PairedLaptop(server.rawAuthority, String(data, 2, 64, Charsets.US_ASCII))
    }

    private external fun pair(code: ByteArray): ByteArray?

    // Called synchronously by the native CPace exchange. It determines both frame lengths.
    @Suppress("unused")
    private fun exchange(request: ByteArray, length: Int): ByteArray {
        socket.getOutputStream().write(request)
        val response = ByteArray(length)
        val input = socket.getInputStream()
        var offset = 0
        while (offset < length) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) throw SocketTimeoutException()
            socket.soTimeout = remaining.toInt()
            val count = input.read(response, offset, length - offset)
            if (count < 0) throw EOFException()
            offset += count
        }
        return response
    }

    companion object {
        init { System.loadLibrary("synanc_pairing") }
    }
}
