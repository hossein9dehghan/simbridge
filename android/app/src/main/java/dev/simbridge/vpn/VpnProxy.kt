package dev.simbridge.vpn

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The way out: one VPN, and nothing else. Two of the same VPN are equal. Both methods throw [IOException]. */
internal interface Exit {
    fun resolve(host: String): List<InetAddress>
    fun connect(address: InetAddress, port: Int, timeoutMs: Int): Socket
}

/** This phone's address in a network that it shares, and the length of that network's prefix. */
internal data class Lan(val address: Inet4Address, val prefix: Int) {
    /** A device of this network. Not this phone: none of its own apps. */
    fun admits(client: InetAddress) =
        client is Inet4Address && client != address && prefix in 8..30 && AddressGuard.sameStart(address.address, client.address, prefix)
}

/**
 * An HTTP proxy for the devices that share this phone's internet (`sharing.md`, "VPN"). It listens on the addresses of the shared networks only,
 * serves only their devices, and goes out through [exit] only: without one it answers with 503, and what was open through the last one
 * ends. Knows no hosts beyond the life of a connection and writes nothing down. No Android classes.
 */
internal class VpnProxy(
    /** An address of this phone itself. */
    private val isOwn: (InetAddress) -> Boolean,
    private val limits: Limits = Limits(),
    private val isPublic: (InetAddress) -> Boolean = AddressGuard::isPublic,
    private val admits: (Lan, InetAddress) -> Boolean = Lan::admits,
    /** Bytes move: the phone must not fall asleep. Often, from any thread. */
    private val moving: () -> Unit = {},
) : VpnShare.Proxy, Closeable {
    class Limits(
        val connections: Int = 192,
        val perClient: Int = 96,
        val headBytes: Int = 16 * 1024,
        val headMs: Int = 10_000,
        val connectMs: Int = 10_000,
        /** In both directions. */
        val idleMs: Int = 5 * 60_000,
        val answerMs: Int = 60_000,
        val ports: IntRange = PORTS,
    )

    private class Listener(val lan: Lan, val socket: ServerSocket)

    /** A client, and what it is connected to. */
    private class Connection(val client: Socket) : Closeable {
        private var server: Socket? = null
        private var over = false

        /** The exit is gone: so is this. */
        @Volatile var exit: Exit? = null

        @Synchronized
        fun opened(socket: Socket) {
            server = socket
            if (over) quietly(socket)
        }

        @Synchronized
        override fun close() {
            over = true
            quietly(client)
            server?.let(::quietly)
        }
    }

    private val listeners = LinkedHashMap<Lan, Listener>()
    private val connections: MutableSet<Connection> = ConcurrentHashMap.newKeySet()

    /** Null: nothing goes out. */
    @Volatile override var exit: Exit? = null
        set(value) {
            val was = field
            field = value
            if (was != value) for (c in connections) if (c.exit != null && c.exit != value) c.close()
        }

    /** Where it listens from now on; the others end, and their clients. True: at all of them. */
    @Synchronized
    override fun listen(lans: Set<Lan>): Boolean {
        for (gone in listeners.keys - lans) {
            quietly(listeners.remove(gone)!!.socket)
            for (c in connections) if (c.client.localAddress == gone.address) c.close()
        }
        for (lan in lans - listeners.keys) open(lan)?.let { listeners[lan] = it }
        return listeners.keys.containsAll(lans)
    }

    /** Null: it does not listen there. */
    @Synchronized
    override fun pacUrl(lan: Lan): String? = listeners[lan]?.let { "http://${lan.address.hostAddress}:${it.socket.localPort}$PAC_PATH" }

    override fun close() {
        listen(emptySet())
        exit = null
        for (c in connections) c.close()
    }

    private fun open(lan: Lan): Listener? {
        for (port in limits.ports) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(lan.address, port), BACKLOG) // this address only
            } catch (_: IOException) {
                quietly(socket)
                continue
            }
            return Listener(lan, socket).also { start("vpn-listen") { accept(it) } }
        }
        return null
    }

    private fun accept(listener: Listener) {
        while (true) {
            val client = try {
                listener.socket.accept()
            } catch (_: IOException) {
                if (listener.socket.isClosed) return
                continue
            }
            val from = client.inetAddress
            // Linux takes what comes for this address from other networks too.
            if (from == null || !admits(listener.lan, from) || connections.size >= limits.connections || connections.count { it.client.inetAddress == from } >= limits.perClient) {
                quietly(client)
                continue
            }
            val connection = Connection(client)
            connections += connection
            start("vpn-client") {
                try {
                    serve(connection, listener)
                } catch (_: IOException) {
                } catch (_: RuntimeException) { // of a socket that was closed meanwhile
                } finally {
                    connection.close()
                    connections -= connection
                }
            }
        }
    }

    // ------------------------------------------------------------ one client

    private fun serve(connection: Connection, listener: Listener) {
        val client = connection.client
        client.tcpNoDelay = true
        val patient = Patient(client, limits.headMs)
        val input = BufferedInputStream(patient, BUFFER)
        val output = client.getOutputStream()
        try {
            val head = HttpHead.read(input, limits.headBytes) ?: return
            patient.done()
            when (val target = Target.of(head)) {
                is Target.Own -> own(head, target, listener, output)
                is Target.Connect -> tunnel(connection, target, input, output)
                is Target.Forward -> forward(connection, head, target, input, output)
            }
        } catch (e: BadHttp) {
            refuse(output, e.status)
        } catch (_: SocketTimeoutException) {
            refuse(output, 408)
        }
    }

    private fun own(head: HttpHead, target: Target.Own, listener: Listener, output: OutputStream) {
        val address = listener.lan.address.hostAddress.orEmpty()
        val mine = head.all("host").singleOrNull()?.substringBefore(':') == address
        if (!mine || target.path != PAC_PATH || target.method !in listOf("GET", "HEAD")) return refuse(output, 404)
        val text = pac(address, listener.socket.localPort).toByteArray(Charsets.US_ASCII)
        val headers = listOf("Content-Type" to "application/x-ns-proxy-autoconfig", "Content-Length" to text.size.toString(), "Cache-Control" to "no-store", "Connection" to "close")
        HttpHead("", emptyList()).write(output, "HTTP/1.1 200 OK", headers)
        if (target.method == "GET") output.write(text)
    }

    private fun tunnel(connection: Connection, target: Target.Connect, input: InputStream, output: OutputStream) {
        val server = dial(connection, target.host, target.port)
        output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.flush()
        val moved = AtomicLong(now())
        connection.client.soTimeout = TICK_MS
        server.soTimeout = TICK_MS
        val back = start("vpn-back") {
            try {
                copy(server.getInputStream(), output, moved)
                connection.client.shutdownOutput()
            } catch (_: IOException) {
                connection.close()
            } catch (_: RuntimeException) {
                connection.close()
            }
        }
        try {
            copy(input, server.getOutputStream(), moved)
            server.shutdownOutput()
            back.join()
        } catch (_: SocketTimeoutException) { // both were silent for too long; nothing of HTTP may be said any more
        }
    }

    /** To the end of [from]. Throws when nothing has moved for too long, here and in the other direction. */
    private fun copy(from: InputStream, to: OutputStream, moved: AtomicLong) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val n = try {
                from.read(buffer)
            } catch (e: SocketTimeoutException) {
                if (now() - moved.get() >= limits.idleMs) throw e
                continue
            }
            if (n < 0) return
            to.write(buffer, 0, n)
            moved.set(now())
            moving()
        }
    }

    /** One request on each connection. */
    private fun forward(connection: Connection, head: HttpHead, target: Target.Forward, input: InputStream, output: OutputStream) {
        val body = head.requestBody()
        val server = dial(connection, target.host, target.port)
        server.soTimeout = limits.answerMs
        connection.client.soTimeout = limits.answerMs
        val up = server.getOutputStream()
        head.write(up, "${target.method} ${target.path} HTTP/1.1", listOf("Host" to target.authority) + head.without("host", "expect") + ("Connection" to "close"))
        if ("100-continue" in head.words("expect")) output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
        when (body) {
            is HttpHead.Body.None -> Unit
            is HttpHead.Body.Length -> whole(input, up, body.bytes)
            is HttpHead.Body.Chunked -> chunks(input, up)
        }
        up.flush()
        val down = BufferedInputStream(server.getInputStream(), BUFFER)
        var answer: HttpHead
        var status: Int
        do {
            answer = answer(down)
            status = ANSWER.matchEntire(answer.start)?.groupValues?.get(1)?.toInt() ?: throw BadHttp(502)
        } while (status in 100..199)
        answer.write(output, answer.start, answer.without() + ("Connection" to "close"))
        val length = if (target.method == "HEAD" || status == 204 || status == 304) 0L else answer.answerLength()
        try {
            copy(down, output, length ?: Long.MAX_VALUE)
            output.flush()
        } catch (_: SocketTimeoutException) { // the answer has begun; its end is missing, and the client sees that
        }
    }

    private fun answer(from: InputStream): HttpHead = try {
        HttpHead.read(from, ANSWER_HEAD_BYTES)
    } catch (_: SocketTimeoutException) {
        throw BadHttp(504)
    } catch (_: IOException) {
        null
    } ?: throw BadHttp(502)

    /** [length] bytes, or to the end. True: all of them. */
    private fun copy(from: InputStream, to: OutputStream, length: Long): Boolean {
        val buffer = ByteArray(BUFFER)
        var left = length
        while (left > 0) {
            val n = from.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) return false
            to.write(buffer, 0, n)
            left -= n
            moving()
        }
        return true
    }

    private fun whole(from: InputStream, to: OutputStream, length: Long) {
        if (!copy(from, to, length)) throw BadHttp(400)
    }

    private fun chunks(from: InputStream, to: OutputStream) {
        while (true) {
            val line = HttpHead.line(from, CHUNK_LINE_BYTES) ?: throw BadHttp(400)
            val size = line.substringBefore(';').trim().takeIf { CHUNK.matches(it) }?.toLong(16) ?: throw BadHttp(400)
            to.write("${size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
            if (size == 0L) break
            whole(from, to, size)
            if (HttpHead.line(from, 1)?.isEmpty() != true) throw BadHttp(400)
            to.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        // What may come after the last chunk is not passed on.
        var trailers = 0
        while (!HttpHead.line(from, CHUNK_LINE_BYTES).isNullOrEmpty()) if (++trailers > MAX_TRAILERS) throw BadHttp(431)
        to.write("\r\n".toByteArray(Charsets.US_ASCII))
    }

    /** Connects to an address that was looked at, so a name cannot mean another one a moment later. */
    private fun dial(connection: Connection, host: String, port: Int): Socket {
        val exit = exit ?: throw BadHttp(503)
        connection.exit = exit
        if (this.exit != exit) throw BadHttp(503) // gone in between
        val found = try {
            exit.resolve(host)
        } catch (_: IOException) {
            throw BadHttp(if (this.exit == exit) 502 else 503)
        }
        val addresses = found.filter { isPublic(it) && !isOwn(it) }
        if (addresses.isEmpty()) throw BadHttp(if (found.isEmpty()) 502 else 403)
        for (address in addresses.take(TRIES)) {
            val socket = try {
                exit.connect(address, port, limits.connectMs)
            } catch (_: IOException) {
                continue
            }
            connection.opened(socket)
            socket.tcpNoDelay = true
            return socket
        }
        throw BadHttp(if (this.exit == exit) 502 else 503)
    }

    private fun refuse(output: OutputStream, status: Int) {
        try {
            HttpHead("", emptyList()).write(output, "HTTP/1.1 $status ${REASONS[status] ?: "Refused"}", listOf("Content-Length" to "0", "Connection" to "close"))
        } catch (_: IOException) {
        }
    }

    /** The whole head of a request has [ms] together, however slowly its bytes come; after it the socket's own time counts. */
    private class Patient(private val socket: Socket, ms: Int) : InputStream() {
        private val input = socket.getInputStream()
        private val until = now() + ms
        private var first = true

        override fun read(): Int = throw UnsupportedOperationException() // a BufferedInputStream reads whole pieces

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (first) {
                val left = until - now()
                if (left <= 0) throw SocketTimeoutException()
                socket.soTimeout = left.toInt()
            }
            return input.read(b, off, len)
        }

        fun done() {
            first = false
        }
    }

    companion object {
        const val PAC_PATH = "/proxy.pac"
        val PORTS = 8787..8796
        private const val BACKLOG = 64
        private const val BUFFER = 16 * 1024
        private const val TICK_MS = 15_000
        private const val TRIES = 3
        private const val ANSWER_HEAD_BYTES = 64 * 1024
        private const val CHUNK_LINE_BYTES = 256
        private const val MAX_TRAILERS = 20
        private const val STACK_BYTES = 128L * 1024
        private val CHUNK = Regex("[0-9A-Fa-f]{1,15}")
        private val ANSWER = Regex("HTTP/1\\.[01] ([1-5][0-9]{2})( .*)?")
        private val REASONS = mapOf(
            400 to "Bad Request", 403 to "Forbidden", 404 to "Not Found", 408 to "Request Timeout", 431 to "Request Header Fields Too Large", 501 to "Not Implemented",
            502 to "Bad Gateway", 503 to "No VPN", 504 to "Gateway Timeout",
        )

        /** Never "or directly": what the VPN does not carry is not loaded. Only names of the shared network itself go there. */
        fun pac(address: String, port: Int) = """
            function FindProxyForURL(url, host) {
              if (isPlainHostName(host) || dnsDomainIs(host, ".local") || host == "$address") return "DIRECT";
              return "PROXY $address:$port";
            }
        """.trimIndent() + "\n"

        private fun now() = System.nanoTime() / 1_000_000

        private fun start(name: String, action: () -> Unit) = Thread(null, action, name, STACK_BYTES).apply {
            isDaemon = true
            start()
        }

        private fun quietly(socket: Closeable) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }
}
