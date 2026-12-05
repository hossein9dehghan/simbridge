package dev.simbridge.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class HttpHeadTest {
    private fun head(text: String, limit: Int = 4096) = HttpHead.read(text.replace("\n", "\r\n").byteInputStream(Charsets.ISO_8859_1), limit)
    private fun status(action: () -> Unit) = assertThrows(BadHttp::class.java) { action() }.status
    private fun target(line: String) = Target.of(HttpHead(line, emptyList()))

    @Test fun heads() {
        val h = head("\nGET / HTTP/1.1\nHost: a\nX-Two:  b \nx-two:c\n\nbody")!!
        assertEquals("GET / HTTP/1.1", h.start)
        assertEquals(listOf("b", "c"), h.all("x-TWO"))
        assertNull("nobody there", head(""))
        for (bad in listOf("GET / HTTP/1.1\n", "GET / HTTP/1.1\nHost\n\n", "GET / HTTP/1.1\n folded\n\n", "GET / HTTP/1.1\nHost : a\n\n", "GET / HTTP/1.1\nA: \u0001\n\n", "GET / HTTP/1.1\nA: b\rC: d\n\n")) {
            assertEquals(bad, 400, status { head(bad) })
        }
    }

    @Test fun notLargerThanAllowed() {
        assertEquals(431, status { head("GET / HTTP/1.1\nA: ${"x".repeat(5_000)}\n\n") })
        assertEquals(431, status { head("GET / HTTP/1.1\n" + "A: ${"x".repeat(50)}\n".repeat(90) + "\n") })
        assertEquals(431, status { head("G".repeat(1_000_000)) })
        assertEquals(431, status { head("GET / HTTP/1.1\n" + "A: b\n".repeat(101) + "\n", 100_000) })
    }

    @Test fun targets() {
        assertEquals(Target.Connect("example.org", 443), target("CONNECT example.org:443 HTTP/1.1"))
        assertEquals(Target.Connect("2606:4700::1111", 443), target("CONNECT [2606:4700::1111]:443 HTTP/1.1"))
        assertEquals(Target.Forward("GET", "example.org", 80, "example.org", "/a?b=c"), target("GET http://example.org/a?b=c HTTP/1.1"))
        assertEquals(Target.Forward("POST", "example.org", 8080, "example.org:8080", "/"), target("POST http://example.org:8080 HTTP/1.0"))
        assertEquals(Target.Forward("GET", "example.org", 80, "example.org", "/?q"), target("GET HTTP://example.org?q#there HTTP/1.1"))
        assertEquals(Target.Own("GET", "/proxy.pac"), target("GET /proxy.pac HTTP/1.1"))
        val bad = listOf(
            "CONNECT example.org HTTP/1.1", "CONNECT example.org:0 HTTP/1.1", "CONNECT example.org:65536 HTTP/1.1", "CONNECT user@example.org:1 HTTP/1.1", "CONNECT exa mple:1 HTTP/1.1",
            "CONNECT http://example.org:1 HTTP/1.1", "CONNECT [::1:443 HTTP/1.1", "CONNECT :443 HTTP/1.1", "CONNECT a\u0000b:443 HTTP/1.1", "GET https://example.org/ HTTP/1.1", "GET ftp://example.org/ HTTP/1.1",
            "GET http://user:pass@example.org/ HTTP/1.1", "GET http:/// HTTP/1.1", "GET example.org HTTP/1.1", "get / HTTP/1.1", "GET / HTTP/2.0", "GET /", "", "* HTTP/1.1", "CONNECT example.org:+443 HTTP/1.1",
        )
        for (line in bad) assertEquals(line, 400, status { target(line) })
    }

    @Test fun whatTwoReadersCouldUnderstandDifferently() {
        fun body(vararg headers: Pair<String, String>) = HttpHead("", headers.toList()).requestBody()
        assertEquals(HttpHead.Body.None, body())
        assertEquals(HttpHead.Body.Length(5), body("Content-Length" to "5", "content-length" to "5"))
        assertEquals(HttpHead.Body.Chunked, body("Transfer-Encoding" to "Chunked"))
        assertEquals(400, status { body("Content-Length" to "5", "Content-Length" to "6") })
        assertEquals(400, status { body("Content-Length" to "5, 6") })
        assertEquals(400, status { body("Content-Length" to "+5") })
        assertEquals(400, status { body("Content-Length" to "-1") })
        assertEquals(400, status { body("Content-Length" to "9".repeat(19)) })
        assertEquals(400, status { body("Content-Length" to "5", "Transfer-Encoding" to "chunked") })
        assertEquals(501, status { body("Transfer-Encoding" to "gzip, chunked") })
        assertEquals(501, status { body("Transfer-Encoding" to "xchunked") })
    }

    @Test fun whatIsForOneConnectionOnlyStays() {
        val h = head("GET / HTTP/1.1\nProxy-Connection: keep-alive\nConnection: X-Mine, close\nX-Mine: 1\nProxy-Authorization: secret\nUpgrade: h2c\nTE: trailers\nAccept: */*\n\n")!!
        assertEquals(listOf("Accept" to "*/*"), h.without())
    }
}
