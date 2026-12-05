package dev.simbridge.vpn

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The other side does not keep to HTTP, or to our limits. Holds nothing of what it sent. */
internal class BadHttp(val status: Int) : IOException("bad http")

/** The first lines of a request or an answer. Names keep their spelling and their order. */
internal class HttpHead(val start: String, val headers: List<Pair<String, String>>) {
    fun all(name: String): List<String> = headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    /** The lists of all such headers together, in small letters. */
    fun words(name: String): List<String> = all(name).flatMap { it.split(',') }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    /** Without what is only for this connection. */
    fun without(vararg more: String): List<Pair<String, String>> {
        val gone = HOP + words("connection") + more
        return headers.filter { it.first.lowercase() !in gone }
    }

    fun write(to: OutputStream, start: String, headers: List<Pair<String, String>>) {
        val text = buildString {
            append(start).append("\r\n")
            for ((name, value) in headers) append(name).append(": ").append(value).append("\r\n")
            append("\r\n")
        }
        to.write(text.toByteArray(Charsets.ISO_8859_1))
        to.flush()
    }

    /** What follows the head. */
    sealed interface Body {
        data object None : Body
        data class Length(val bytes: Long) : Body
        data object Chunked : Body
    }

    /** Anything that two readers could understand differently is refused. */
    fun requestBody(): Body {
        val coding = words("transfer-encoding")
        val lengths = all("content-length").map { it.trim() }
        return when {
            coding.isNotEmpty() && lengths.isNotEmpty() -> throw BadHttp(400)
            coding == listOf("chunked") -> Body.Chunked
            coding.isNotEmpty() -> throw BadHttp(501)
            lengths.isEmpty() -> Body.None
            else -> Body.Length(length(lengths))
        }
    }

    /** Null: until the other side ends the connection. */
    fun answerLength(): Long? {
        val lengths = all("content-length").map { it.trim() }
        return if (lengths.isEmpty() || words("transfer-encoding").isNotEmpty()) null else length(lengths)
    }

    private fun length(texts: List<String>): Long = texts.distinct().singleOrNull()?.takeIf { DIGITS.matches(it) }?.toLong() ?: throw BadHttp(400)

    companion object {
        private val HOP = setOf("connection", "proxy-connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "upgrade")
        private val DIGITS = Regex("[0-9]{1,18}")
        private val NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        private val VALUE = Regex("[\\t\\x20-\\x7e\\x80-\\xff]*")
        private const val MAX_HEADERS = 100

        /** Null: the other side ended before it began. [limit]: bytes. */
        fun read(from: InputStream, limit: Int): HttpHead? {
            val lines = ArrayList<String>()
            var left = limit
            while (true) {
                val line = line(from, left) ?: if (lines.isEmpty()) return null else throw BadHttp(400)
                left -= line.length + 2
                if (line.isEmpty()) {
                    if (lines.isEmpty()) continue // an empty line before a request is allowed
                    break
                }
                lines += line
                if (lines.size > MAX_HEADERS + 1) throw BadHttp(431)
            }
            return HttpHead(
                lines[0],
                lines.drop(1).map { line ->
                    val colon = line.indexOf(':')
                    val name = if (colon > 0) line.substring(0, colon) else throw BadHttp(400)
                    val value = line.substring(colon + 1).trim(' ', '\t')
                    if (!NAME.matches(name) || !VALUE.matches(value)) throw BadHttp(400)
                    name to value
                },
            )
        }

        /** Without its end. Null: the stream ended before it. */
        fun line(from: InputStream, limit: Int): String? {
            val line = StringBuilder()
            while (true) {
                when (val byte = from.read()) {
                    -1 -> if (line.isEmpty()) return null else throw BadHttp(400)
                    '\n'.code -> return line.removeSuffix("\r").toString().also { if ('\r' in it) throw BadHttp(400) }
                    else -> line.append(byte.toChar())
                }
                if (line.length > limit) throw BadHttp(431)
            }
        }
    }
}

/** Where a request of a client goes. */
internal sealed interface Target {
    /** A tunnel. */
    data class Connect(val host: String, val port: Int) : Target

    /** [path] as the server gets it. */
    data class Forward(val method: String, val host: String, val port: Int, val authority: String, val path: String) : Target

    /** To the proxy itself. */
    data class Own(val method: String, val path: String) : Target

    companion object {
        private val REQUEST = Regex("([A-Z]{1,20}) ([\\x21-\\x7e]+) HTTP/1\\.[01]")
        private val NAME = Regex("[A-Za-z0-9_]([A-Za-z0-9_.-]{0,252})")
        private val PORT = Regex("[0-9]{1,5}")
        private val V6 = Regex("\\[([0-9A-Fa-f:.]{2,45})]")

        fun of(head: HttpHead): Target {
            val (method, target) = REQUEST.matchEntire(head.start)?.destructured ?: throw BadHttp(400)
            if (method == "CONNECT") {
                val (host, port) = authority(target, null) ?: throw BadHttp(400)
                return Connect(host, port)
            }
            if (target.startsWith("/")) return Own(method, target)
            if (!target.startsWith("http://", ignoreCase = true)) throw BadHttp(400)
            val rest = target.substring("http://".length).substringBefore('#')
            val end = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
            val (host, port) = authority(rest.substring(0, end), 80) ?: throw BadHttp(400)
            val path = rest.substring(end).let { if (it.startsWith("/")) it else "/$it" }
            return Forward(method, host, port, rest.substring(0, end), path)
        }

        private fun authority(text: String, defaultPort: Int?): Pair<String, Int>? {
            if ('@' in text) return null
            val bracket = text.lastIndexOf(']')
            val colon = text.indexOf(':', if (bracket < 0) 0 else bracket)
            val host = if (colon < 0) text else text.substring(0, colon)
            val port = if (colon < 0) defaultPort else text.substring(colon + 1).takeIf { PORT.matches(it) }?.toInt()
            if (port == null || port !in 1..65_535) return null
            V6.matchEntire(host)?.let { return it.groupValues[1] to port }
            return if (NAME.matches(host)) host to port else null
        }
    }
}
