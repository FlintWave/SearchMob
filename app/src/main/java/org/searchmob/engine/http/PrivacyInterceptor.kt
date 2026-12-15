package org.searchmob.engine.http

import okhttp3.Interceptor
import okhttp3.Response
import kotlin.random.Random

/**
 * Strips identifying request metadata and rotates the User-Agent per request, so the app adds no
 * cookies, referrer, or stable client / user / device / install identifier of its own.
 *
 * This does not make a request anonymous: the engine still sees the network address it came from
 * (yours, unless Tor routing or a VPN is on), the query, and the timing, and can fingerprint the
 * TLS handshake regardless of the User-Agent string.
 *
 * A caller that already set a User-Agent keeps it: the engine adapters pick one UA per logical
 * search and re-send it on their 429/503 retries, because switching identities between an initial
 * request and its retry seconds later from the same IP is itself a bot signature.
 */
class PrivacyInterceptor(private val rng: Random = Random.Default) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val builder =
            chain.request().newBuilder()
                .removeHeader("Cookie")
                .removeHeader("X-Requested-With")
                .removeHeader("X-Forwarded-For")
                // Proxy/origin headers that can carry a client address or the page that made the
                // call. Nothing in the app sets them today; stripping them here keeps it that way.
                .removeHeader("Forwarded")
                .removeHeader("Via")
                .removeHeader("X-Real-IP")
                .removeHeader("True-Client-IP")
                .removeHeader("Client-IP")
                .removeHeader("Origin")
                .header("Accept-Language", "en-US,en;q=0.9")
        // Referer must never reach an upstream; keep stripping it unconditionally.
        builder.removeHeader("Referer")
        if (chain.request().header("User-Agent") == null) {
            builder.header("User-Agent", UserAgents.random(rng))
        }
        return chain.proceed(builder.build())
    }
}
