package com.minico.security

import java.net.Inet6Address
import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class PeerPolicyTest {
    private fun allows(
        peer: String,
        local: String,
        tailscaleInterface: Boolean = true,
    ) = PeerPolicy.allows(InetAddress.getByName(peer), InetAddress.getByName(local)) { tailscaleInterface }

    @ParameterizedTest
    @CsvSource(
        // loopback
        "127.0.0.1, 127.0.0.1, true",
        "127.8.9.10, 127.0.0.1, true",
        "::1, ::1, true",
        "::ffff:127.0.0.1, ::ffff:127.0.0.1, true",
        "127.0.0.1, 192.168.0.4, false",
        // Tailscale, with both ends of the range
        "100.64.0.0, 100.80.30.30, true",
        "100.127.255.255, 100.80.30.30, true",
        "::ffff:100.64.0.9, ::ffff:100.80.30.30, true",
        "fd7a:115c:a1e0::1, fd7a:115c:a1e0::2, true",
        "fd7a:115c:a1e0:ab12::1, fd7a:115c:a1e0::2, true",
        "100.63.255.255, 100.80.30.30, false",
        "100.128.0.0, 100.80.30.30, false",
        "fd7a:115c:a1e1::1, fd7a:115c:a1e0::2, false",
        "fd7a:115c:a1df::1, fd7a:115c:a1e0::2, false",
        // a Tailscale-looking peer that arrived on another address
        "100.64.0.9, 192.168.0.4, false",
        "fd7a:115c:a1e0::1, fe80::1, false",
        // LAN, public and others
        "192.168.0.10, 192.168.0.4, false",
        "::ffff:192.168.0.10, ::ffff:192.168.0.4, false",
        "10.0.0.1, 10.0.0.2, false",
        "172.17.0.2, 172.17.0.1, false",
        "169.254.1.1, 169.254.1.2, false",
        "8.8.8.8, 100.80.30.30, false",
        "fe80::1, fe80::2, false",
        "2001:db8::1, 2001:db8::2, false",
        "fd00::1, fd00::2, false",
        "0.0.0.0, 127.0.0.1, false",
        "::, ::1, false",
        "::ffff:0.0.0.0, ::1, false",
    )
    fun addresses(
        peer: String,
        local: String,
        expected: Boolean,
    ) = assertEquals(expected, allows(peer, local))

    @Test
    fun mappedBytesInsideAnIpv6Address() {
        fun mapped(vararg v4: Int) =
            Inet6Address.getByAddress(
                null,
                ByteArray(10) + byteArrayOf(-1, -1) + v4.map { it.toByte() }.toByteArray(),
                0,
            )
        assertEquals(true, PeerPolicy.allows(mapped(127, 0, 0, 1), mapped(127, 0, 0, 1)))
        assertEquals(false, PeerPolicy.allows(mapped(192, 168, 0, 9), mapped(127, 0, 0, 1)))
    }

    @Test
    fun carrierNatOrOtherVpnInterfaceIsRefused() =
        assertFalse(allows("100.64.0.9", "100.80.30.30", tailscaleInterface = false))

    @Test
    fun tailscaleAddressWithoutAnInterfaceIsRefused() =
        assertFalse(PeerPolicy.allows(InetAddress.getByName("100.64.0.9"), InetAddress.getByName("100.127.255.254")))
}
