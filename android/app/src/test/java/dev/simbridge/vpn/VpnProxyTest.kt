package dev.simbridge.vpn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The proxy with real sockets, on this computer's loopback only: public addresses are invented, and the exit leads to servers of the test. */
class VpnProxyTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val lan = Lan(loopback, 24)
    private val closing = ArrayList<AutoCloseable>()

    /** A VPN: names and addresses lead to [servers]. */
    private inner class Vpn(val servers: Map<String, ServerSocket>) : Exit {
        val asked = CopyOnWriteArrayList<String>()
        val opened = CopyOnWriteArrayList<Socket>()
        override fun resolve(host: String): List<InetAddress> {
            asked += host
            return when (host) {
                "good.example", "other.example" -> listOf(InetAddress.getByName("203.0.114.${if (host == "good.example") 1 else 2}"))
                "inside.example" -> listOf(InetAddress.getByName("192.168.1.1"), InetAddress.getByName("fd00::1"))
                "mixed.example" -> listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("203.0.114.1"))
                "self.example" -> listOf(OWN)
                "nothing.example" -> throw UnknownHostException()
                else -> listOf(InetAddress.getByName(host))
            }
        }

        override fun connect(address: InetAddress, port: Int, timeoutMs: Int): Socket {
            asked += "${address.hostAddress}:$port"
            val server = servers["${address.hostAddress}:$port"] ?: throw ConnectException()
            return Socket().apply { connect(InetSocketAddress(loopback, server.localPort), 5_000) }.also { opened += it }
        }
    }

    private fun server(answer: (Socket) -> Unit): ServerSocket {
        val server = ServerSocket(0, 50, loopback)
        closing += server
        thread(isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) { runCatching { answer(socket) } }
            }
        }
        return server
    }

    private fun proxy(limits: VpnProxy.Limits = VpnProxy.Limits(ports = 0..0), admits: (Lan, InetAddress) -> Boolean = { _, _ -> true }): VpnProxy =
        VpnProxy(isOwn = { it == OWN }, limits, admits = admits).also { closing += it }

    private fun VpnProxy.port(of: Lan = lan): Int = java.net.URI(pacUrl(of)!!).port
    private fun VpnProxy.client(): Socket = Socket().apply {
        soTimeout = 10_000
        connect(InetSocketAddress(loopback, port()), 5_000)
    }.also { closing += it }

    private fun Socket.send(text: String) = outputStream.run {
        write(text.replace("\n", "\r\n").toByteArray())
        flush()
    }

    private fun InputStream.head(): String {
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) {
            val byte = read()
            if (byte < 0) break
            text.append(byte.toChar())
        }
        return text.toString()
    }

    private fun InputStream.text(bytes: Int) = String(ByteArray(bytes) { read().toByte() })
    private fun Socket.rest() = String(inputStream.readBytes())
    private fun Socket.status() = inputStream.head().split(' ').getOrNull(1)

    @After fun end() {
        for (c in closing.reversed()) runCatching { c.close() }
    }

    private fun echo() = server { it.getInputStream().copyTo(it.getOutputStream()); it.shutdownOutput() }

    // ------------------------------------------------------------ who may come

    @Test fun onlyTheAddressOfTheSharedNetworkIsOpen() {
        val proxy = proxy()
        assertTrue(proxy.listen(setOf(lan)))
        // Another address of this computer, if it has one: nobody listens there.
        val other = java.net.NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        if (other != null) assertTrue(runCatching { Socket().connect(InetSocketAddress(other, proxy.port()), 1_000) }.isFailure)
        assertTrue(runCatching { Socket().connect(InetSocketAddress(InetAddress.getByName("::1"), proxy.port()), 1_000) }.isFailure)
    }

    @Test fun whoIsNotOfThatNetworkGetsNotAByte() {
        val vpn = Vpn(mapOf("203.0.114.1:443" to echo()))
        val proxy = proxy(admits = Lan::admits) // this computer is the phone itself here
        proxy.listen(setOf(lan))
        proxy.exit = vpn
        for (text in listOf("CONNECT good.example:443 HTTP/1.1\n\n", "GET /proxy.pac HTTP/1.1\nHost: 127.0.0.1\n\n")) {
            val client = proxy.client()
            assertEquals("", runCatching { client.send(text); client.rest() }.getOrDefault(""))
        }
        assertEquals(emptyList<String>(), vpn.asked)
    }

    @Test fun itStopsListeningWhenNothingIsShared() {
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(mapOf("203.0.114.1:443" to echo()))
        val port = proxy.port()
        val client = proxy.client()
        client.send("CONNECT good.example:443 HTTP/1.1\n\n")
        assertEquals("200", client.status())
        assertTrue(proxy.listen(emptySet()))
        assertNull(proxy.pacUrl(lan))
        assertEquals("what was open ended", -1, runCatching { client.inputStream.read() }.getOrDefault(-1))
        assertTrue(runCatching { Socket().connect(InetSocketAddress(loopback, port), 1_000) }.isFailure)
    }

    @Test fun theNextPortWhenOneIsTaken() {
        val taken = ServerSocket(0, 1, loopback).also { closing += it }
        val proxy = proxy(VpnProxy.Limits(ports = taken.localPort..taken.localPort + 5))
        assertTrue(proxy.listen(setOf(lan)))
        assertTrue(proxy.port() in taken.localPort + 1..taken.localPort + 5)
        val none = proxy(VpnProxy.Limits(ports = taken.localPort..taken.localPort))
        assertFalse(none.listen(setOf(lan)))
        assertNull(none.pacUrl(lan))
    }

    // ------------------------------------------------------------ the VPN

    @Test fun withoutAVpnNothingGoesOut() {
        val proxy = proxy()
        proxy.listen(setOf(lan))
        for (text in listOf("CONNECT good.example:443 HTTP/1.1\n\n", "GET http://good.example/ HTTP/1.1\n\n")) {
            val client = proxy.client()
            client.send(text)
            assertEquals("503", client.status())
        }
    }

    @Test fun theVpnEndsAndSoDoesWhatWasOpenThroughIt() {
        val vpn = Vpn(mapOf("203.0.114.1:443" to echo()))
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = vpn
        val client = proxy.client()
        client.send("CONNECT good.example:443 HTTP/1.1\n\n")
        assertEquals("200", client.status())
        client.send("hello")
        assertEquals("hello", client.inputStream.text(5))
        proxy.exit = vpn // the same once more
        client.send("again")
        assertEquals("again", client.inputStream.text(5))
        proxy.exit = null
        assertEquals(-1, runCatching { client.inputStream.read() }.getOrDefault(-1))
        assertTrue(vpn.opened.all { it.isClosed })
        val next = proxy.client()
        next.send("CONNECT good.example:443 HTTP/1.1\n\n")
        assertEquals("503", next.status())
        assertEquals("nothing was asked for after it", 2, vpn.asked.size)
    }

    @Test fun aVpnThatEndsWhileANameIsLookedUp() {
        val looking = CountDownLatch(1)
        val go = CountDownLatch(1)
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = object : Exit {
            override fun resolve(host: String): List<InetAddress> {
                looking.countDown()
                go.await(5, TimeUnit.SECONDS)
                return listOf(InetAddress.getByName("203.0.114.1"))
            }

            override fun connect(address: InetAddress, port: Int, timeoutMs: Int): Socket = throw ConnectException()
        }
        val client = proxy.client()
        client.send("CONNECT good.example:443 HTTP/1.1\n\n")
        assertTrue(looking.await(5, TimeUnit.SECONDS))
        proxy.exit = null
        go.countDown()
        assertEquals("", runCatching { client.rest() }.getOrDefault(""))
    }

    // ------------------------------------------------------------ where it may go

    @Test fun nothingOfThisPhoneAndItsNetworks() {
        val vpn = Vpn(emptyMap())
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = vpn
        val hosts = listOf("127.0.0.1", "0.0.0.0", "192.168.43.1", "10.1.2.3", "169.254.169.254", "[::1]", "[fe80::1]", "[::ffff:127.0.0.1]", "[64:ff9b::7f00:1]", "inside.example", "self.example")
        for (host in hosts) {
            for (text in listOf("CONNECT $host:443 HTTP/1.1\n\n", "GET http://$host:443/ HTTP/1.1\n\n")) {
                val client = proxy.client()
                client.send(text)
                assertEquals(host, "403", client.status())
            }
        }
        assertTrue("${vpn.asked}", vpn.asked.none { it.endsWith(":443") })
    }

    @Test fun ofSeveralAddressesOnlyThePublicOnes() {
        val vpn = Vpn(mapOf("203.0.114.1:443" to echo()))
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = vpn
        val client = proxy.client()
        client.send("CONNECT mixed.example:443 HTTP/1.1\n\n")
        assertEquals("200", client.status())
        assertEquals(listOf("mixed.example", "203.0.114.1:443"), vpn.asked)
    }

    @Test fun whatIsNotThere() {
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(emptyMap())
        for (host in listOf("nothing.example", "good.example")) {
            val client = proxy.client()
            client.send("CONNECT $host:443 HTTP/1.1\n\n")
            assertEquals("502", client.status())
        }
    }

    // ------------------------------------------------------------ what it carries

    @Test fun aTunnelInBothDirectionsWithWhatCameAtOnce() {
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(mapOf("203.0.114.1:443" to echo()))
        val client = proxy.client()
        val data = ByteArray(300_000) { (it * 31).toByte() }
        client.outputStream.write("CONNECT good.example:443 HTTP/1.1\r\nHost: good.example:443\r\n\r\nfirst".toByteArray())
        assertEquals("HTTP/1.1 200 Connection established\r\n\r\n", client.inputStream.head())
        assertEquals("first", client.inputStream.text(5))
        thread { client.outputStream.write(data); client.shutdownOutput() }
        assertTrue("half closed, and everything came back", data.contentEquals(client.inputStream.readBytes()))
    }

    @Test fun aPlainRequest() {
        val got = CopyOnWriteArrayList<String>()
        val server = server {
            got += it.getInputStream().head()
            got += it.getInputStream().text(4)
            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: keep-alive\r\nKeep-Alive: timeout=5\r\nX-A: b\r\n\r\nhello and what is not part of it".toByteArray())
            Thread.sleep(20_000) // it does not end the connection
        }
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(mapOf("203.0.114.1:80" to server))
        val client = proxy.client()
        client.send("POST http://good.example/path?q=1#x HTTP/1.1\nHost: lies.example\nProxy-Connection: keep-alive\nContent-Length: 4\nAccept: */*\n\nbody")
        assertEquals("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nX-A: b\r\nConnection: close\r\n\r\nhello", client.rest())
        assertEquals("POST /path?q=1 HTTP/1.1\r\nHost: good.example\r\nContent-Length: 4\r\nAccept: */*\r\nConnection: close\r\n\r\n", got[0])
        assertEquals("body", got[1])
    }

    @Test fun aRequestInPiecesAndAnAnswerInPieces() {
        val got = CopyOnWriteArrayList<String>()
        val server = server {
            it.getInputStream().head()
            got += it.getInputStream().text("3\r\nabc\r\na\r\n0123456789\r\n0\r\n\r\n".length)
            it.getOutputStream().write("HTTP/1.1 103 Early Hints\r\n\r\nHTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n".toByteArray())
            it.close()
        }
        val proxy = proxy()
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(mapOf("203.0.114.1:80" to server))
        val client = proxy.client()
        client.send("POST http://good.example/ HTTP/1.1\nExpect: 100-continue\nTransfer-Encoding: chunked\n\n")
        assertEquals("HTTP/1.1 100 Continue\r\n\r\n", client.inputStream.head())
        client.send("3;ext=1\nabc\nA\n0123456789\n0\nX-Trailer: 1\n\n")
        assertEquals("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n2\r\nok\r\n0\r\n\r\n", client.rest())
        assertEquals("3\r\nabc\r\na\r\n0123456789\r\n0\r\n\r\n", got.single())
    }

    @Test fun oneRequestOnEachConnection() {
        val got = CopyOnWriteArrayList<String>()
        val server = server {
            got += it.getInputStream().head()
            it.getOutputStream().write("HTTP/1.1 204 No Content\r\n\r\n".toByteArray())
            Thread.sleep(5_000)
        }
        val proxy = proxy()
        proxy.listen(setOf(lan))
        val vpn = Vpn(mapOf("203.0.114.1:80" to server, "203.0.114.2:80" to server))
        proxy.exit = vpn
        val client = proxy.client()
        client.send("GET http://good.example/ HTTP/1.1\n\nGET http://other.example/ HTTP/1.1\n\n")
        assertEquals("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n", client.rest())
        assertEquals("the second one went nowhere", 1, got.size)
    }

    @Test fun serversThatDoNotSpeakHttp() {
        for (answer in listOf("", "hello\r\n\r\n", "HTTP/1.1 abc\r\n\r\n", "HTTP/1.1 200 OK\r\nA: ${"x".repeat(70_000)}\r\n\r\n")) {
            val proxy = proxy()
            proxy.listen(setOf(lan))
            proxy.exit = Vpn(mapOf("203.0.114.1:80" to server { it.getInputStream().head(); it.getOutputStream().write(answer.toByteArray()); it.close() }))
            val client = proxy.client()
            client.send("GET http://good.example/ HTTP/1.1\n\n")
            assertEquals(answer.take(20), "502", client.status())
        }
    }

    // ------------------------------------------------------------ the file for automatic configuration

    @Test fun thePacFile() {
        val proxy = proxy()
        proxy.listen(setOf(lan))
        val port = proxy.port()
        assertEquals("http://127.0.0.1:$port/proxy.pac", proxy.pacUrl(lan))
        val client = proxy.client()
        client.send("GET /proxy.pac HTTP/1.1\nHost: 127.0.0.1:$port\n\n")
        val head = client.inputStream.head()
        assertTrue(head, head.startsWith("HTTP/1.1 200") && "application/x-ns-proxy-autoconfig" in head)
        val text = client.rest()
        assertEquals(VpnProxy.pac("127.0.0.1", port), text)
        assertTrue("return \"PROXY 127.0.0.1:$port\";" in text)
        assertFalse("never or directly", "; DIRECT" in text)
        assertFalse("and no name of the internet directly", Regex("DIRECT").findAll(text).count() > 1)
        for (bad in listOf("GET / HTTP/1.1\nHost: 127.0.0.1\n\n", "GET /proxy.pac HTTP/1.1\nHost: evil.example\n\n", "GET /proxy.pac HTTP/1.1\n\n", "POST /proxy.pac HTTP/1.1\nHost: 127.0.0.1\n\n")) {
            val other = proxy.client()
            other.send(bad)
            assertEquals(bad, "404", other.status())
        }
    }

    // ------------------------------------------------------------ limits

    @Test fun howMany() {
        val proxy = proxy(VpnProxy.Limits(connections = 10, perClient = 3, ports = 0..0))
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(mapOf("203.0.114.1:443" to echo()))
        val open = List(3) { proxy.client().also { c -> c.send("CONNECT good.example:443 HTTP/1.1\n\n"); assertEquals("200", c.status()) } }
        val more = proxy.client()
        assertEquals("", runCatching { more.send("CONNECT good.example:443 HTTP/1.1\n\n"); more.rest() }.getOrDefault(""))
        open[0].close()
        val deadline = System.nanoTime() + 5_000_000_000
        while (true) {
            val next = proxy.client()
            val status = runCatching { next.send("CONNECT good.example:443 HTTP/1.1\n\n"); next.status() }.getOrNull()
            if (status == "200") break
            assertTrue("room again", System.nanoTime() < deadline)
            Thread.sleep(20)
        }
    }

    @Test fun aHeadThatNeverEnds() {
        val proxy = proxy(VpnProxy.Limits(headMs = 300, ports = 0..0))
        proxy.listen(setOf(lan))
        val client = proxy.client()
        val began = System.nanoTime()
        // A byte now and then does not help.
        thread(isDaemon = true) { runCatching { repeat(100) { client.send("G"); Thread.sleep(50) } } }
        val status = runCatching { client.status() }.getOrNull()
        assertTrue("$status", status == null || status == "408")
        assertTrue((System.nanoTime() - began) / 1_000_000 < 5_000)
        val long = proxy.client()
        runCatching { long.send("GET http://good.example/${"x".repeat(20_000)}") }
        assertTrue(runCatching { long.status() }.getOrNull() in listOf(null, "431"))
    }

    @Test fun aServerThatSaysNothing() {
        val proxy = proxy(VpnProxy.Limits(answerMs = 300, ports = 0..0))
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(mapOf("203.0.114.1:80" to server { Thread.sleep(20_000) }))
        val client = proxy.client()
        client.send("GET http://good.example/ HTTP/1.1\n\n")
        assertEquals("504", client.status())
    }

    @Test fun whileBytesMoveThePhoneStaysAwake() {
        var moved = 0
        val proxy = VpnProxy(isOwn = { false }, VpnProxy.Limits(ports = 0..0), admits = { _, _ -> true }, moving = { moved++ }).also { closing += it }
        proxy.listen(setOf(lan))
        proxy.exit = Vpn(mapOf("203.0.114.1:443" to echo()))
        val client = proxy.client()
        client.send("CONNECT good.example:443 HTTP/1.1\n\n")
        client.status()
        assertEquals(0, moved)
        client.send("x")
        client.inputStream.read()
        assertTrue(moved > 0)
    }

    @Test fun nothingIsWrittenDown() {
        for (file in java.io.File("src/main/java/dev/simbridge/vpn").walk().filter { it.extension == "kt" }) {
            for (word in listOf("Log.", "AdbLog", "println", "File(", "putString", "StringSet")) assertFalse("${file.name}: $word", word in file.readText())
        }
        // Where the proxy goes out, it goes out through the VPN's own network object.
        val android = java.io.File("src/main/java/dev/simbridge/vpn/AndroidVpnShare.kt").readText()
        assertFalse(Regex("\\bSocket\\(|InetAddress.getByName|InetAddress.getAllByName|openConnection").containsMatchIn(android))
    }

    private companion object {
        val OWN: InetAddress = InetAddress.getByName("203.0.114.99")
    }
}
