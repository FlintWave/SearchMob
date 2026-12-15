package org.searchmob.engine.http

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import javax.net.SocketFactory

/**
 * DNS that, while Tor routing is on, answers with a [NetworkRouting.placeholderAddress] instead of
 * asking the system resolver, so the hostname never reaches the local network's DNS server.
 */
class RoutingDns(
    private val routing: NetworkRouting,
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        routing.awaitConfigured()
        if (!routing.torEnabled) return delegate.lookup(hostname)
        return listOf(NetworkRouting.placeholderAddress(hostname))
    }
}

/**
 * Ignores any system HTTP proxy while Tor routing is on: OkHttp must hand the destination itself to
 * [RoutingSocket], which then goes through Tor. With Tor off the system's choice stands.
 */
class RoutingProxySelector(
    private val routing: NetworkRouting,
    private val delegate: ProxySelector? = ProxySelector.getDefault(),
) : ProxySelector() {
    override fun select(uri: URI?): List<Proxy> =
        if (routing.torEnabled || delegate == null) listOf(Proxy.NO_PROXY) else delegate.select(uri)

    override fun connectFailed(
        uri: URI?,
        sa: SocketAddress?,
        ioe: IOException?,
    ) {
        delegate?.connectFailed(uri, sa, ioe)
    }
}

/** Creates [RoutingSocket]s that read [isolationToken] when they connect. */
class RoutingSocketFactory(
    private val routing: NetworkRouting,
    private val isolationToken: () -> String = routing::sharedIsolationToken,
) : SocketFactory() {
    override fun createSocket(): Socket = RoutingSocket(routing, isolationToken)

    override fun createSocket(
        host: String,
        port: Int,
    ): Socket = createSocket().apply { connect(InetSocketAddress.createUnresolved(host, port)) }

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = createSocket(host, port)

    override fun createSocket(
        host: InetAddress,
        port: Int,
    ): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = createSocket(address, port)
}

/**
 * A socket that connects directly, or, while Tor routing is on (or when given a placeholder address
 * from [RoutingDns]), to the SOCKS5 proxy, asking it to open a stream to the destination by name.
 * A placeholder address is never dialled directly, so turning Tor off mid-request cannot leak.
 */
class RoutingSocket(
    private val routing: NetworkRouting,
    private val isolationToken: () -> String,
) : Socket() {
    override fun connect(
        endpoint: SocketAddress,
        timeout: Int,
    ) {
        routing.awaitConfigured()
        val target = endpoint as? InetSocketAddress
        val viaTor = routing.torEnabled || (target != null && NetworkRouting.isPlaceholder(target.address))
        if (!viaTor) {
            super.connect(endpoint, timeout)
            return
        }
        // Fail closed: with Tor on there is no destination we may dial directly.
        if (target == null) throw IOException("Tor routing is on; refusing to connect to $endpoint directly")
        try {
            super.connect(routing.proxyAddress, timeout)
        } catch (e: IOException) {
            throw IOException(
                "Tor routing is on but no SOCKS proxy answered at ${routing.proxyAddress}; is Orbot running?",
                e,
            )
        }
        val host = target.hostString
        val previousTimeout = soTimeout
        soTimeout = if (timeout > 0) timeout else HANDSHAKE_TIMEOUT_MS
        try {
            Socks5.connect(
                getInputStream(),
                getOutputStream(),
                host,
                target.port,
                username = host,
                password = isolationToken(),
            )
        } catch (e: IOException) {
            close()
            throw e
        } finally {
            if (!isClosed) soTimeout = previousTimeout
        }
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 15_000
    }
}

/**
 * The SOCKS5 client handshake (RFC 1928) with username/password auth (RFC 1929), always naming the
 * destination by domain name (ATYP 0x03) so the proxy, not this device, resolves it.
 */
internal object Socks5 {
    private const val VERSION: Int = 5
    private const val AUTH_USER_PASS: Int = 2
    private const val NO_ACCEPTABLE: Int = 0xFF
    private const val CMD_CONNECT: Int = 1
    private const val ATYP_IPV4: Int = 1
    private const val ATYP_DOMAIN: Int = 3
    private const val ATYP_IPV6: Int = 4
    private const val MAX_FIELD = 255

    fun connect(
        input: InputStream,
        output: OutputStream,
        host: String,
        port: Int,
        username: String,
        password: String,
    ) {
        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        val user = username.toByteArray(Charsets.UTF_8).take(MAX_FIELD).toByteArray()
        val pass = password.toByteArray(Charsets.UTF_8).take(MAX_FIELD).toByteArray()
        require(hostBytes.size in 1..MAX_FIELD) { "SOCKS5 host name must be 1..255 bytes" }

        // Greeting: offer username/password only. Tor accepts any credentials and isolates by them.
        output.write(byteArrayOf(VERSION.toByte(), 1, AUTH_USER_PASS.toByte()))
        output.flush()
        val method = readExactly(input, 2)
        if (method[0].toInt() != VERSION) throw IOException("Not a SOCKS5 proxy")
        when (method[1].toInt() and 0xFF) {
            AUTH_USER_PASS -> Unit
            NO_ACCEPTABLE -> throw IOException("SOCKS5 proxy refused username/password authentication")
            else -> throw IOException("SOCKS5 proxy chose an unsupported auth method")
        }

        // RFC 1929 sub-negotiation.
        output.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
        output.flush()
        val auth = readExactly(input, 2)
        if (auth[1].toInt() != 0) throw IOException("SOCKS5 proxy rejected the isolation credentials")

        // CONNECT by domain name.
        output.write(
            byteArrayOf(VERSION.toByte(), CMD_CONNECT.toByte(), 0, ATYP_DOMAIN.toByte(), hostBytes.size.toByte()) +
                hostBytes +
                byteArrayOf((port shr 8).toByte(), port.toByte()),
        )
        output.flush()
        val head = readExactly(input, 4)
        if (head[0].toInt() != VERSION) throw IOException("Malformed SOCKS5 reply")
        val reply = head[1].toInt() and 0xFF
        if (reply != 0) throw IOException("SOCKS5 proxy could not connect to $host:$port (${replyText(reply)})")
        // Skip the bound address the proxy reports; Tor sends zeros.
        val addressLength =
            when (head[3].toInt()) {
                ATYP_IPV4 -> 4
                ATYP_IPV6 -> 16
                ATYP_DOMAIN -> readExactly(input, 1)[0].toInt() and 0xFF
                else -> throw IOException("Malformed SOCKS5 reply address")
            }
        readExactly(input, addressLength + 2)
    }

    private fun replyText(code: Int): String =
        when (code) {
            1 -> "general failure"
            2 -> "not allowed by ruleset"
            3 -> "network unreachable"
            4 -> "host unreachable"
            5 -> "connection refused"
            6 -> "TTL expired"
            7 -> "command not supported"
            8 -> "address type not supported"
            else -> "error $code"
        }

    private fun readExactly(
        input: InputStream,
        count: Int,
    ): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buffer, read, count - read)
            if (n < 0) throw IOException("SOCKS5 proxy closed the connection during the handshake")
            read += n
        }
        return buffer
    }
}

/**
 * Network interceptor that refuses to send a request over a connection that was not made through
 * Tor while Tor routing is on: the last line of defence against a direct connection that was opened
 * just before routing was switched on and is still in use.
 */
class RoutingGuardInterceptor(private val routing: NetworkRouting) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (routing.torEnabled) {
            val route = chain.connection()?.route()
            val throughTor =
                route != null &&
                    route.proxy.type() == Proxy.Type.DIRECT &&
                    NetworkRouting.isPlaceholder(route.socketAddress.address)
            if (!throughTor) throw IOException("Refusing a connection made outside Tor while Tor routing is on")
        }
        return chain.proceed(chain.request())
    }
}
