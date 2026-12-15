package org.searchmob.engine.http

import okhttp3.ConnectionPool
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Process-wide outbound routing: direct, or through a local Tor SOCKS5 proxy (Orbot's default
 * `127.0.0.1:9050`).
 *
 * With Tor routing on, every connection made by a [HttpClientFactory] client goes to the proxy and
 * names its destination by hostname, so neither the destination's IP lookup nor the TCP connection
 * leaves the device directly: Tor resolves the name at the exit relay. Routing fails closed. When the
 * proxy is unreachable the request fails; it never falls back to a direct connection.
 *
 * Each connection sends a SOCKS username/password that Tor uses for stream isolation (its default
 * `IsolateSOCKSAuth` behaviour): streams with different credentials never share a circuit. The
 * username is the destination host, so two engines never see traffic from the same exit relay at the
 * same moment; the password is an isolation token. A search gets its own token (see
 * [PrivateSession]), and long-lived clients share one that rotates every [SHARED_TOKEN_LIFETIME_MS]
 * (Tor's own default circuit lifetime) and on every routing change.
 */
class NetworkRouting(
    val proxyAddress: InetSocketAddress =
        InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), TOR_SOCKS_PORT),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    var torEnabled: Boolean = false
        private set

    // Null until the app asks connections to wait for the saved setting (see holdUntilConfigured).
    @Volatile
    private var configured: CountDownLatch? = null

    private val pools: MutableSet<ConnectionPool> = Collections.newSetFromMap(WeakHashMap())
    private val tokenLock = Any()
    private var sharedToken: String = newIsolationToken()
    private var sharedTokenBornAt: Long = clock()

    /**
     * Make every connection wait (up to [CONFIGURE_WAIT_MS]) until [setTorEnabled] is first called.
     * The app calls this before it starts reading the saved setting, so a search fired during startup
     * cannot slip out directly before the stored "route through Tor" choice has been applied. If the
     * setting never arrives, connections fail rather than guess.
     */
    fun holdUntilConfigured() {
        if (configured == null) configured = CountDownLatch(1)
    }

    /** Switch routing. Idle pooled connections are closed so none made under the old mode is reused. */
    fun setTorEnabled(enabled: Boolean) {
        val changed = torEnabled != enabled
        torEnabled = enabled
        configured?.countDown()
        if (changed) newIdentity()
    }

    /** Start fresh: a new shared isolation token (so new Tor circuits) and no reusable connections. */
    fun newIdentity() {
        synchronized(tokenLock) {
            sharedToken = newIsolationToken()
            sharedTokenBornAt = clock()
        }
        val snapshot = synchronized(pools) { pools.toList() }
        snapshot.forEach { it.evictAll() }
    }

    /** The isolation token for long-lived clients, rotated after [SHARED_TOKEN_LIFETIME_MS]. */
    fun sharedIsolationToken(): String =
        synchronized(tokenLock) {
            val now = clock()
            if (now - sharedTokenBornAt >= SHARED_TOKEN_LIFETIME_MS) {
                sharedToken = newIsolationToken()
                sharedTokenBornAt = now
            }
            sharedToken
        }

    /** Track [pool] so a routing change can drop its idle connections. Held weakly. */
    fun register(pool: ConnectionPool) {
        synchronized(pools) { pools.add(pool) }
    }

    /** Blocks until the saved setting is applied when [holdUntilConfigured] is in force. */
    internal fun awaitConfigured() {
        val latch = configured ?: return
        if (!latch.await(CONFIGURE_WAIT_MS, TimeUnit.MILLISECONDS)) {
            throw IOException("Network routing setting not loaded yet; refusing to connect")
        }
    }

    companion object {
        /** Orbot's (and the Tor daemon's) default SOCKS port. */
        const val TOR_SOCKS_PORT = 9050

        /** Tor's default MaxCircuitDirtiness: how long a circuit takes new streams. */
        const val SHARED_TOKEN_LIFETIME_MS = 10 * 60_000L

        const val CONFIGURE_WAIT_MS = 10_000L

        // Declared before SHARED: companion properties initialise in order, and constructing SHARED
        // draws its first isolation token from this.
        private val random = SecureRandom()

        /** The instance every [HttpClientFactory] client uses unless told otherwise. */
        val SHARED = NetworkRouting()

        fun newIsolationToken(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /**
         * A stand-in address for [host] used while Tor routing is on, so OkHttp never needs a real
         * DNS answer. It lies in 240.0.0.0/8 (reserved, never routed), so even a connection that
         * somehow bypassed the proxy could not reach anything. The bytes vary by host so OkHttp does
         * not treat different hosts as sharing an address when deciding whether to reuse a connection.
         */
        fun placeholderAddress(host: String): InetAddress {
            val h = host.lowercase().hashCode()
            return InetAddress.getByAddress(
                host,
                byteArrayOf(PLACEHOLDER_FIRST_OCTET.toByte(), (h shr 16).toByte(), (h shr 8).toByte(), h.toByte()),
            )
        }

        fun isPlaceholder(address: InetAddress?): Boolean =
            address is Inet4Address && (address.address[0].toInt() and 0xFF) == PLACEHOLDER_FIRST_OCTET

        private const val PLACEHOLDER_FIRST_OCTET = 240
    }
}
