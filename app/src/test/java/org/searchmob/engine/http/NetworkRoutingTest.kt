package org.searchmob.engine.http

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

class NetworkRoutingTest {
    /** What the fake proxy saw for one CONNECT. */
    private data class SocksRequest(
        val atyp: Int,
        val host: String,
        val port: Int,
        val username: String,
        val password: String,
    )

    /**
     * A minimal SOCKS5 proxy that accepts username/password auth, records each CONNECT, and then
     * answers the tunnelled HTTP request itself with "ok", as the destination would.
     */
    private class FakeSocksProxy : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val requests: MutableList<SocksRequest> = Collections.synchronizedList(mutableListOf())
        val address = InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { socket.use { serve(it) } }
                }
            }
        }

        private fun serve(socket: java.net.Socket) {
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            check(input.readUnsignedByte() == 5)
            val methods = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
            check(methods.contains(2))
            output.write(byteArrayOf(5, 2))
            check(input.readUnsignedByte() == 1)
            val user = String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) })
            val pass = String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) })
            output.write(byteArrayOf(1, 0))
            check(input.readUnsignedByte() == 5)
            check(input.readUnsignedByte() == 1)
            input.readUnsignedByte()
            val atyp = input.readUnsignedByte()
            val host =
                when (atyp) {
                    3 -> String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) })
                    1 -> ipv4(input)
                    else -> error("unexpected atyp $atyp")
                }
            val port = input.readUnsignedShort()
            requests += SocksRequest(atyp, host, port, user, pass)
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            // Read the HTTP request head, then answer it.
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.readUnsignedByte().toChar())
            output.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
            output.flush()
        }

        private fun ipv4(input: DataInputStream): String {
            val bytes = ByteArray(4).also { input.readFully(it) }
            return bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
        }

        override fun close() = server.close()
    }

    private val closeables = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() {
        closeables.forEach { runCatching { it.close() } }
    }

    private fun proxy() = FakeSocksProxy().also { closeables += it }

    private fun get(
        client: OkHttpClient,
        url: String,
    ): String = client.newCall(Request.Builder().url(url).build()).execute().use { it.body!!.string() }

    @Test
    fun withTorOnTheDestinationIsNamedToTheProxyAndNeverResolvedLocally() {
        val proxy = proxy()
        val routing = NetworkRouting(proxyAddress = proxy.address).apply { setTorEnabled(true) }
        val client = HttpClientFactory.create(routing = routing)

        // .invalid can never resolve, so a successful fetch proves no local DNS lookup happened.
        assertEquals("ok", get(client, "http://engine.example.invalid/search?q=secret"))

        val seen = proxy.requests.single()
        assertEquals(3, seen.atyp)
        assertEquals("engine.example.invalid", seen.host)
        assertEquals(80, seen.port)
        assertEquals("engine.example.invalid", seen.username)
        assertTrue(seen.password.length >= 32)
    }

    @Test
    fun withTorOnAndNoProxyListeningTheRequestFailsInsteadOfGoingDirect() {
        val direct = MockWebServer().also { closeables += AutoCloseable { it.shutdown() } }
        direct.enqueue(MockResponse().setBody("direct"))
        direct.start()
        val unusedPort = ServerSocket(0).use { it.localPort }
        val routing =
            NetworkRouting(proxyAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), unusedPort))
                .apply { setTorEnabled(true) }
        val client = HttpClientFactory.create(routing = routing)

        try {
            get(client, direct.url("/").toString())
            fail("expected the request to fail closed")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("Orbot") || e.cause?.message.orEmpty().contains("Orbot"))
        }
        assertEquals(0, direct.requestCount)
    }

    @Test
    fun withTorOffRequestsGoDirect() {
        val direct = MockWebServer().also { closeables += AutoCloseable { it.shutdown() } }
        direct.enqueue(MockResponse().setBody("direct"))
        direct.start()
        val routing = NetworkRouting(proxyAddress = proxy().address).apply { setTorEnabled(false) }

        assertEquals("direct", get(HttpClientFactory.create(routing = routing), direct.url("/").toString()))
        assertEquals(1, direct.requestCount)
    }

    @Test
    fun eachSearchSessionUsesItsOwnIsolationTokenAndEachHostItsOwnUsername() {
        val proxy = proxy()
        val routing = NetworkRouting(proxyAddress = proxy.address).apply { setTorEnabled(true) }
        val base = HttpClientFactory.create(routing = routing)

        PrivateSession.open(base, routing).use { session ->
            get(session.client, "http://a.example.invalid/")
            get(session.client, "http://b.example.invalid/")
        }
        PrivateSession.open(base, routing).use { session -> get(session.client, "http://a.example.invalid/") }

        val (firstA, firstB, secondA) = proxy.requests.toList()
        assertEquals("a.example.invalid", firstA.username)
        assertEquals("b.example.invalid", firstB.username)
        assertEquals(firstA.password, firstB.password)
        assertNotEquals("a new search must get new circuits", firstA.password, secondA.password)
    }

    @Test
    fun sessionHasItsOwnConnectionPoolAndDropsItWhenClosed() {
        val direct = MockWebServer().also { closeables += AutoCloseable { it.shutdown() } }
        direct.enqueue(MockResponse().setBody("1"))
        direct.start()
        val routing = NetworkRouting().apply { setTorEnabled(false) }
        val base = HttpClientFactory.create(routing = routing)
        val session = PrivateSession.open(base, routing)

        assertNotSame(base.connectionPool, session.client.connectionPool)
        assertNotSame(base.sslSocketFactory, session.client.sslSocketFactory)
        get(session.client, direct.url("/").toString())
        session.close()
        assertEquals(0, session.client.connectionPool.connectionCount())
    }

    @Test
    fun guardRefusesAConnectionMadeBeforeTorWasSwitchedOn() {
        val direct = MockWebServer().also { closeables += AutoCloseable { it.shutdown() } }
        direct.enqueue(MockResponse().setBody("1"))
        direct.start()
        val routing = NetworkRouting().apply { setTorEnabled(false) }
        // A client whose direct connection the routing cannot evict (its pool is not registered).
        val client = OkHttpClient.Builder().addNetworkInterceptor(RoutingGuardInterceptor(routing)).build()
        routing.setTorEnabled(true)

        try {
            get(client, direct.url("/").toString())
            fail("expected the guard to refuse a non-Tor connection")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("outside Tor"))
        }
        assertEquals(0, direct.requestCount)
    }

    @Test
    fun placeholderAddressesAreUnroutableAndDistinctPerHost() {
        val a = NetworkRouting.placeholderAddress("duckduckgo.com")
        val b = NetworkRouting.placeholderAddress("search.brave.com")
        assertTrue(NetworkRouting.isPlaceholder(a))
        assertEquals(240, a.address[0].toInt() and 0xFF)
        assertEquals("duckduckgo.com", a.hostName)
        assertNotEquals(a, b)
        val real = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        assertFalse(NetworkRouting.isPlaceholder(real))
    }

    @Test
    fun sharedTokenRotatesAfterTenMinutesAndOnRoutingChange() {
        var now = 0L
        val routing = NetworkRouting(clock = { now })
        val first = routing.sharedIsolationToken()
        now += NetworkRouting.SHARED_TOKEN_LIFETIME_MS - 1
        assertEquals(first, routing.sharedIsolationToken())
        now += 1
        val second = routing.sharedIsolationToken()
        assertNotEquals(first, second)
        routing.setTorEnabled(true)
        assertNotEquals(second, routing.sharedIsolationToken())
    }

    @Test
    fun heldRoutingConnectsOnceTheSettingArrives() {
        val proxy = proxy()
        val routing = NetworkRouting(proxyAddress = proxy.address).apply { holdUntilConfigured() }
        val client = HttpClientFactory.create(routing = routing)
        thread {
            Thread.sleep(200)
            routing.setTorEnabled(true)
        }
        assertEquals("ok", get(client, "http://held.example.invalid/"))
        assertEquals("held.example.invalid", proxy.requests.single().host)
    }
}
