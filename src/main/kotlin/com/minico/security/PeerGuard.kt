package com.minico.security

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicLong
import org.apache.coyote.http11.Http11NioProtocol
import org.apache.tomcat.util.net.NioEndpoint
import org.slf4j.LoggerFactory
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.stereotype.Component

/** Decides from the two ends of a connection whether it comes from this Mac or over Tailscale. */
object PeerPolicy {
    private val TAILSCALE_V6 = byteArrayOf(0xfd.toByte(), 0x7a, 0x11, 0x5c, 0xa1.toByte(), 0xe0.toByte())

    fun allows(
        peer: InetAddress,
        local: InetAddress,
        onTailscaleInterface: (InetAddress) -> Boolean = ::isOnTailscaleInterface,
    ): Boolean {
        val from = unmap(peer)
        val to = unmap(local)
        if (from.isLoopbackAddress) return to.isLoopbackAddress
        return isTailscale(from) && isTailscale(to) && onTailscaleInterface(to)
    }

    /** Turns an IPv4-mapped IPv6 address into the IPv4 address it stands for. */
    private fun unmap(address: InetAddress): InetAddress = InetAddress.getByAddress(address.address)

    private fun isTailscale(address: InetAddress): Boolean {
        val bytes = address.address
        return if (address is Inet4Address) {
            bytes[0].toInt() == 100 && (bytes[1].toInt() and 0xC0) == 0x40
        } else {
            isTailscaleV6(bytes)
        }
    }

    private fun isTailscaleV6(bytes: ByteArray) =
        bytes.size == 16 && TAILSCALE_V6.indices.all { bytes[it] == TAILSCALE_V6[it] }

    /**
     * 100.64.0.0/10 is also used by carriers and other VPNs. Tailscale's own interface is a
     * point-to-point tunnel that holds an address in Tailscale's private IPv6 range as well.
     */
    private fun isOnTailscaleInterface(local: InetAddress): Boolean {
        val nic = NetworkInterface.getByInetAddress(local) ?: return false
        return nic.isPointToPoint && nic.inetAddresses.asSequence().any { isTailscaleV6(it.address) }
    }
}

/** Closes refused connections right after accept, before any byte is read or written. */
class GuardedEndpoint : NioEndpoint() {
    private val log = LoggerFactory.getLogger(javaClass)
    private val lastLogged = AtomicLong(0)

    override fun setSocketOptions(socket: SocketChannel): Boolean {
        val peer = runCatching { (socket.remoteAddress as InetSocketAddress).address }.getOrNull()
        val allowed =
            runCatching {
                PeerPolicy.allows(peer!!, (socket.localAddress as InetSocketAddress).address)
            }.getOrDefault(false)
        if (allowed) return super.setSocketOptions(socket)

        val now = System.currentTimeMillis()
        val last = lastLogged.get()
        if (now - last > 60_000 && lastLogged.compareAndSet(last, now)) {
            log.warn("Refused a connection from {} (logged at most once a minute)", peer?.hostAddress)
        }
        // Tomcat does not know this socket yet, so returning false alone would leave it open.
        destroySocket(socket)
        return false
    }
}

class GuardedProtocol : Http11NioProtocol(GuardedEndpoint())

/**
 * minico listens on all addresses and filters at accept time. Binding to the Tailscale address
 * instead would fail whenever Tailscale is down or starts after minico.
 */
@Component
class PeerGuardCustomizer : WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    override fun customize(factory: TomcatServletWebServerFactory) {
        factory.setProtocol(GuardedProtocol::class.java.name)
    }
}
