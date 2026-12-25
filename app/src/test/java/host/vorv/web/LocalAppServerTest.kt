package host.vorv.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class LocalAppServerTest {

    private fun project(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "webapp-${System.nanoTime()}")
        dir.mkdirs()
        File(dir, "index.html").writeText("<h1>hi</h1>")
        File(dir, "app.js").writeText("console.log('x')")
        File(dir, "assets").mkdirs()
        File(dir, "assets/style.css").writeText("body{}")
        return dir
    }

    private fun fetch(url: String): Pair<Int, String> {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 3000
        c.readTimeout = 3000
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
        c.disconnect()
        return code to body
    }

    @Test
    fun `serves the entry file on loopback`() {
        LocalAppServer(project()).start().use { server ->
            assertTrue(server.baseUrl.startsWith("http://127.0.0.1:"))
            val (code, body) = fetch(server.baseUrl + "index.html")
            assertEquals(200, code)
            assertEquals("<h1>hi</h1>", body)
        }
    }

    @Test
    fun `serves nested files with correct content type`() {
        LocalAppServer(project()).start().use { server ->
            val c = URI(server.baseUrl + "assets/style.css").toURL().openConnection() as HttpURLConnection
            assertEquals(200, c.responseCode)
            assertTrue(c.getHeaderField("Content-Type").startsWith("text/css"))
            assertEquals("no-store", c.getHeaderField("Cache-Control"))
            c.disconnect()
        }
    }

    @Test
    fun `directory requests serve index html`() {
        LocalAppServer(project()).start().use { server ->
            val (code, body) = fetch(server.baseUrl)
            assertEquals(200, code)
            assertEquals("<h1>hi</h1>", body)
        }
    }

    @Test
    fun `traversal outside the project is refused`() {
        LocalAppServer(project()).start().use { server ->
            val (code, _) = fetch(server.baseUrl + "../../../../etc/passwd")
            assertTrue("expected refusal, got $code", code == 403 || code == 404)
        }
    }

    @Test
    fun `encoded traversal is refused too`() {
        LocalAppServer(project()).start().use { server ->
            val (code, _) = fetch(server.baseUrl + "assets/%2e%2e/%2e%2e/%2e%2e/etc/passwd")
            assertTrue("expected refusal, got $code", code == 403 || code == 404)
        }
    }

    @Test
    fun `missing file is a 404 that names the path`() {
        LocalAppServer(project()).start().use { server ->
            val (code, body) = fetch(server.baseUrl + "nope.html")
            assertEquals(404, code)
            assertTrue(body.contains("nope.html"))
        }
    }

    @Test
    fun `only loopback is bound and closing stops the server`() {
        val server = LocalAppServer(project()).start()
        val port = server.port
        server.close()
        val failed = try {
            fetch("http://127.0.0.1:$port/index.html"); false
        } catch (e: Exception) {
            true
        }
        assertTrue("server should refuse connections after close", failed)
    }

    @Test
    fun `unknown extensions are not guessed as html`() {
        assertEquals("application/octet-stream", LocalAppServer.contentType("data.bin"))
        assertFalse(LocalAppServer.contentType("x.bin").startsWith("text/html"))
    }

    /** Sends a request line exactly as written — URI parsing would reject a bad escape. */
    private fun rawRequest(port: Int, target: String): String {
        java.net.Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 3000
            s.getOutputStream().apply {
                write("GET $target HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                flush()
            }
            return s.getInputStream().readBytes().decodeToString()
        }
    }

    @Test
    fun `a plus in a file name is a plus, not a space`() {
        // R-5: URLDecoder turned '+' into ' ', so every such file was a 404.
        val dir = project()
        File(dir, "a+b.txt").writeText("plus")
        LocalAppServer(dir).start().use { server ->
            assertEquals("plus", fetch(server.baseUrl + "a+b.txt").second)
            assertEquals("plus", fetch(server.baseUrl + "a%2Bb.txt").second)
        }
    }

    @Test
    fun `a malformed escape is a 400, not a dropped connection`() {
        // R-5: this used to throw out of the worker thread and close the socket.
        LocalAppServer(project()).start().use { server ->
            val response = rawRequest(server.port, "/a%zz")
            assertTrue("expected a 400, got: ${response.take(40)}", response.startsWith("HTTP/1.1 400"))
        }
    }

    /**
     * A-218: the resolver strips a query but no test sent one, and HEAD and
     * the 405 branch were never exercised.
     */
    @Test
    fun `a query string does not become part of the file name`() {
        LocalAppServer(project()).start().use { server ->
            assertEquals("<h1>hi</h1>", fetch(server.baseUrl + "index.html?v=1").second)
            assertEquals(200, fetch(server.baseUrl + "app.js?v=2").first)
        }
    }

    @Test
    fun `HEAD has the headers and no body`() {
        LocalAppServer(project()).start().use { server ->
            val c = URI(server.baseUrl + "index.html").toURL().openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            c.connectTimeout = 3000
            c.readTimeout = 3000
            assertEquals(200, c.responseCode)
            assertTrue("Content-Length still describes the body", (c.getHeaderField("Content-Length") ?: "0").toInt() > 0)
            val body = c.inputStream?.use { it.readBytes() } ?: ByteArray(0)
            assertEquals("HEAD must not send content", 0, body.size)
            c.disconnect()
        }
    }

    @Test
    fun `a POST is 405, not a served file`() {
        LocalAppServer(project()).start().use { server ->
            val c = URI(server.baseUrl + "index.html").toURL().openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 3000
            c.readTimeout = 3000
            c.outputStream.use { it.write("x".toByteArray()) }
            assertEquals(405, c.responseCode)
            c.disconnect()
        }
    }

    /**
     * A-260 (2026-12-14): the 405 was written after reading only the request
     * line, and the socket was closed with the rest of the request unread. A
     * loopback socket closed that way sends RST, so the client's own write
     * failed with "java.io.IOException: Error writing to server" and the 405
     * never arrived. It happened once in CI and passed on the rerun: a race
     * between the client's write and the server's close, which is the exact
     * shape of a flaky test that hides a real fault.
     *
     * This client sends the head, then waits for the server to answer before
     * sending the body it promised. A server that answers (or closes) first
     * fails here every time, not once in a while.
     */
    @Test
    fun `a refused method must not answer while the client is still sending`() {
        LocalAppServer(project()).start().use { server ->
            java.net.Socket("127.0.0.1", server.port).use { s ->
                val out = s.getOutputStream()
                out.write(
                    (
                        "POST /index.html HTTP/1.1\r\nHost: x\r\n" +
                            "Content-Length: 16\r\n\r\n"
                        ).toByteArray(),
                )
                out.flush()

                s.soTimeout = 1_000
                val answeredEarly = try {
                    s.getInputStream().read() >= 0
                } catch (_: java.net.SocketTimeoutException) {
                    false // the expected answer: the server is waiting for the body
                } catch (_: java.io.IOException) {
                    true // the server closed the connection instead
                }
                assertFalse(
                    "the server answered or closed before the promised body arrived: " +
                        "a refused method must read its body before it answers",
                    answeredEarly,
                )

                out.write("0123456789abcdef".toByteArray())
                out.flush()
                s.soTimeout = 5_000
                val response = s.getInputStream().readBytes().decodeToString()
                assertTrue(
                    "expected a 405, got: ${response.take(60)}",
                    response.startsWith("HTTP/1.1 405"),
                )
            }
        }
    }

    @Test
    fun `a file above the cap is refused instead of loaded into the heap`() {
        val dir = project()
        java.io.RandomAccessFile(File(dir, "huge.bin"), "rw").use { it.setLength(65L * 1024 * 1024) }
        LocalAppServer(dir).start().use { server ->
            assertEquals(413, fetch(server.baseUrl + "huge.bin").first)
        }
    }
}
