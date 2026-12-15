package org.searchmob.engine.http

import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Builds the OkHttp clients used for every outbound request: no cookie storage/sending
 * ([CookieJar.NO_COOKIES]), the [PrivacyInterceptor], bounded timeouts, and [NetworkRouting] (direct
 * or through Tor, failing closed). Adapters receive a client via
 * [org.searchmob.engine.EngineContext] and cannot bypass it.
 */
object HttpClientFactory {
    fun create(
        connectTimeoutMs: Long = 5_000,
        readTimeoutMs: Long = 5_000,
        callTimeoutMs: Long = 8_000,
        routing: NetworkRouting = NetworkRouting.SHARED,
    ): OkHttpClient {
        val pool = ConnectionPool()
        routing.register(pool)
        return OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(true)
            // Refuse https->http (cleartext) downgrade redirects; an upstream cannot silently drop TLS.
            .followSslRedirects(false)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            // A whole-call deadline. The per-read timeout above resets on every packet, so a server
            // that trickles bytes (or a slow 2 MB body) could otherwise hold a search open for minutes:
            // the aggregator's coroutine timeout cannot cancel a blocking OkHttp call, but this can.
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .connectionPool(pool)
            .routedBy(routing, routing::sharedIsolationToken)
            .addInterceptor(PrivacyInterceptor())
            .build()
    }

    /** Installs [routing]'s DNS, proxy choice, socket factory, and fail-closed guard on a builder. */
    internal fun OkHttpClient.Builder.routedBy(
        routing: NetworkRouting,
        isolationToken: () -> String,
    ): OkHttpClient.Builder =
        dns(RoutingDns(routing))
            .proxySelector(RoutingProxySelector(routing))
            .socketFactory(RoutingSocketFactory(routing, isolationToken))
            .apply {
                if (networkInterceptors().none { it is RoutingGuardInterceptor }) {
                    addNetworkInterceptor(RoutingGuardInterceptor(routing))
                }
            }
}
