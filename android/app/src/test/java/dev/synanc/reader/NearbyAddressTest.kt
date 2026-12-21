package dev.synanc.reader

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class NearbyAddressTest {
    private val ip = InetAddress.getByName("192.168.1.10")

    @Test fun acceptOnlyAPortNumberFromThePairingRecord() {
        assertEquals(51357, pairingPort("51357".toByteArray()))
        assertNull(pairingPort(null))
        for (text in listOf("", "0", "-1", "+8", "65536", "001234", "99999999999", "8/9", "8\n")) {
            assertNull(pairingPort(text.toByteArray()))
        }
    }

    @Test fun preferTheMacLocalNameAcrossAddressChanges() {
        val address = nearbyAddress("Study-Mac.local".toByteArray(), listOf(ip), 8787)
        assertEquals("Study-Mac.local:8787", address)
        assertEquals("192.168.1.10:1234", nearbyAddress(null, listOf(ip), 1234))
    }

    @Test fun advertisementCannotSupplyAnArbitraryUrlOrOverrideThePort() {
        val invalid = listOf(
            "laptop.local:80", "https://laptop.local", "reader@laptop.local", "laptop.local/",
            "laptop.local?key", "laptop.local#x", "other.example", "a.b.local", "local",
            "bad_.local", "-bad.local", "trailing-.local", "a".repeat(64) + ".local",
            "show\ntext.local", "other.\u0000local",
        )
        for (name in invalid) {
            assertNull(nearbyAddress(name.toByteArray(), emptyList(), 8787))
            assertEquals("192.168.1.10:8787", nearbyAddress(name.toByteArray(), listOf(ip), 8787))
        }
        for (port in listOf(-1, 0, 65536)) {
            assertNull(nearbyAddress("Study.local".toByteArray(), listOf(ip), port))
        }
    }

    @Test fun selectOrdinaryIpv4AddressFromResolvedRecords() {
        val invalid = listOf("::1", "0.0.0.0", "127.0.0.2", "224.0.0.251", "255.255.255.255")
            .map { InetAddress.getByName(it) }
        assertNull(nearbyAddress(null, invalid, 8787))
        assertEquals("192.168.1.10:8787", nearbyAddress(null, invalid + ip, 8787))
    }

    @Test fun displayShortPlainServiceNames() {
        assertTrue(serviceName.matches("synanc on Study-Mac (2)"))
        for (name in listOf("", "a".repeat(64), "name\nsecond line", "name\u202e", "http://fake.local")) {
            assertFalse(serviceName.matches(name))
        }
    }
}
