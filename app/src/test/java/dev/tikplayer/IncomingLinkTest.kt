package dev.tikplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * The share-link handling, tested on the JVM.
 *
 * `extract` and `siteOf` are plain string work; `unwrap` reads query parameters
 * through android.net.Uri, so these run under Robolectric with the app's own
 * minSdk rather than a bare JVM stub.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IncomingLinkTest {

    // ---- extract: a share sheet hands over a sentence, not a link ----

    @Test
    fun extractTakesTheUrlOutOfAShareSentence() {
        assertEquals(
            "https://vm.tiktok.com/ZSabc123/",
            IncomingLink.extract("Check this out: https://vm.tiktok.com/ZSabc123/ 😂"),
        )
    }

    @Test
    fun extractDropsTrailingPunctuation() {
        assertEquals(
            "https://youtu.be/abc123",
            IncomingLink.extract("watch (https://youtu.be/abc123)."),
        )
    }

    @Test
    fun extractReturnsNullWhenThereIsNoLink() {
        assertNull(IncomingLink.extract("no link here, just words"))
    }

    // ---- siteOf: the log, the cache key and the format choices hang off this ----

    @Test
    fun siteOfNamesTheSupportedSites() {
        assertEquals("tiktok", IncomingLink.siteOf("https://vm.tiktok.com/ZSabc123/"))
        assertEquals("youtube", IncomingLink.siteOf("https://www.youtube.com/shorts/abc123"))
        assertEquals("instagram", IncomingLink.siteOf("https://www.instagram.com/reel/abc/"))
        assertEquals("facebook", IncomingLink.siteOf("https://www.facebook.com/watch/?v=1"))
        assertEquals("facebook", IncomingLink.siteOf("https://fb.watch/abc/"))
        assertEquals("facebook", IncomingLink.siteOf("https://fb.me/abc"))
        assertEquals("unknown", IncomingLink.siteOf("https://example.com/v/1"))
    }

    // ---- unwrap: the wrapper hosts the share buttons actually send ----

    @Test
    fun unwrapReadsTheUParameterOfAFacebookWrapper() {
        val wrapped =
            "https://l.facebook.com/l.php?u=https%3A%2F%2Fwww.instagram.com%2Freel%2Fabc%2F"

        val result = IncomingLink.unwrap(wrapped)

        assertEquals("https://www.instagram.com/reel/abc/", result.url)
        assertNull(result.note)
    }

    @Test
    fun unwrapKeepsTheQueryOfTheInnerLink() {
        val wrapped =
            "https://l.facebook.com/l.php?u=https%3A%2F%2Fwww.facebook.com%2Fwatch%2F%3Fv%3D9"

        assertEquals(
            "https://www.facebook.com/watch/?v=9",
            IncomingLink.unwrap(wrapped).url,
        )
    }

    @Test
    fun unwrapDecodesAMessengerDoubleEncodedUParameter() {
        val wrapped = "https://l.facebook.com/l.php?u=" +
            "https%253A%252F%252Fwww.facebook.com%252Fwatch%252F%253Fv%253D123"

        val result = IncomingLink.unwrap(wrapped)

        assertEquals("https://www.facebook.com/watch/?v=123", result.url)
        assertEquals("double-encoded u=, decoded twice", result.note)
    }

    @Test
    fun unwrapExplainsAUParameterThatIsNotAUrl() {
        val wrapped = "https://l.instagram.com/?u=not-a-link"

        val result = IncomingLink.unwrap(wrapped)

        assertEquals(wrapped, result.url)
        assertTrue(
            "unexpected note: ${result.note}",
            result.note.orEmpty().startsWith("u= present, neither decode was a URL"),
        )
    }

    @Test
    fun unwrapFollowsAnFbMeRedirect() {
        val target = "https://www.facebook.com/watch/?v=123"

        val result = withShortener(redirectTo(target)) { IncomingLink.unwrap("http://fb.me/abc") }

        assertEquals(target, result.url)
        assertNull(result.note)
    }

    @Test
    fun unwrapResolvesARelativeRedirect() {
        // The follow-up request for fb.me/watch/?v=7 is answered with 200, so the
        // unwrapping stops instead of chasing the stub for another redirect.
        val result = withShortener(redirectTo("/watch/?v=7"), ok) {
            IncomingLink.unwrap("http://fb.me/abc")
        }

        assertEquals("http://fb.me/watch/?v=7", result.url)
        assertNull(result.note)
    }

    // ---- the fb.me branch talks HTTP, so these tests fake the shortener ----

    private val ok = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

    private fun redirectTo(location: String) =
        "HTTP/1.1 302 Found\r\n" +
            "Location: $location\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n"

    /**
     * Answer [responses] in order, one per request, on a loopback socket, and point
     * fb.me's requests at it through the proxy properties while [block] runs: the
     * URL keeps its real host and the stub plays the shortener.
     *
     * com.sun.net.httpserver is not on the android.jar classpath, so this is a raw
     * socket that speaks just enough HTTP to be answered.
     */
    private fun <T> withShortener(vararg responses: String, block: () -> T): T {
        val server = ServerSocket(0, responses.size, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            for (response in responses) {
                // The test makes exactly this many requests; if one of them is
                // missing the thread is left waiting, which cannot affect the run.
                server.accept().use { client ->
                    val reader = client.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    client.getOutputStream().apply {
                        write(response.toByteArray())
                        flush()
                    }
                }
            }
        }

        // Put back whatever the machine had, rather than assuming it had none.
        val previousHost = System.setProperty("http.proxyHost", "127.0.0.1")
        val previousPort = System.setProperty("http.proxyPort", server.localPort.toString())
        try {
            return block()
        } finally {
            if (previousHost == null) System.clearProperty("http.proxyHost")
            else System.setProperty("http.proxyHost", previousHost)
            if (previousPort == null) System.clearProperty("http.proxyPort")
            else System.setProperty("http.proxyPort", previousPort)
            server.close()
        }
    }

    @Test
    fun unwrapLeavesAPlainVideoLinkAlone() {
        val plain = "https://www.instagram.com/reel/abc/"

        val result = IncomingLink.unwrap(plain)

        assertEquals(plain, result.url)
        assertNull(result.note)
    }

    @Test
    fun unwrapLeavesAWrapperWithoutUAlone() {
        val wrapper = "https://l.instagram.com/"

        val result = IncomingLink.unwrap(wrapper)

        assertEquals(wrapper, result.url)
        assertNull(result.note)
    }
}
