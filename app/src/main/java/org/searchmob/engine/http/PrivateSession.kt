package org.searchmob.engine.http

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import org.searchmob.engine.http.HttpClientFactory.routedBy
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The network state for one search, thrown away when the search ends.
 *
 * Each search gets its own connection pool and its own TLS context, so nothing carries over from one
 * search to the next: no kept-alive connection, and no TLS session ticket, which a server can use to
 * recognise a returning client even after its IP address has changed. With Tor routing on, the search
 * also gets its own isolation token, so its streams use circuits no earlier search used.
 *
 * The cost is a fresh TCP and TLS handshake per engine per search (one or two extra round trips).
 */
class PrivateSession private constructor(
    val client: OkHttpClient,
    private val pool: ConnectionPool,
    val torEnabled: Boolean,
) : AutoCloseable {
    /** Drops every connection this search opened. */
    override fun close() {
        pool.evictAll()
    }

    companion object {
        // Tor adds circuit setup and three relay hops; the direct-mode deadlines would cut most
        // engines off before they answer.
        const val TOR_CONNECT_TIMEOUT_MS = 15_000L
        const val TOR_READ_TIMEOUT_MS = 15_000L
        const val TOR_CALL_TIMEOUT_MS = 20_000L

        /** Per-engine deadline for the aggregator while Tor routing is on. */
        const val TOR_ENGINE_TIMEOUT_MS = 20_000L

        /** Derive a single-search client from [base] (which keeps its interceptors and settings). */
        fun open(
            base: OkHttpClient,
            routing: NetworkRouting = NetworkRouting.SHARED,
        ): PrivateSession {
            val pool = ConnectionPool()
            routing.register(pool)
            val tor = routing.torEnabled
            val token = NetworkRouting.newIsolationToken()
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
            val client =
                base.newBuilder()
                    .connectionPool(pool)
                    .sslSocketFactory(tls.socketFactory, trustManager)
                    .routedBy(routing) { token }
                    .apply {
                        if (tor) {
                            val connect = maxOf(base.connectTimeoutMillis.toLong(), TOR_CONNECT_TIMEOUT_MS)
                            val read = maxOf(base.readTimeoutMillis.toLong(), TOR_READ_TIMEOUT_MS)
                            val call = maxOf(base.callTimeoutMillis.toLong(), TOR_CALL_TIMEOUT_MS)
                            connectTimeout(connect, TimeUnit.MILLISECONDS)
                            readTimeout(read, TimeUnit.MILLISECONDS)
                            callTimeout(call, TimeUnit.MILLISECONDS)
                        }
                    }
                    .build()
            return PrivateSession(client, pool, tor)
        }

        // The platform's default trust decisions (on Android, including the app's network security
        // config), loaded once. Only the TLS session cache is per search, not the trust store.
        private val trustManager: X509TrustManager by lazy {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        }
    }
}
