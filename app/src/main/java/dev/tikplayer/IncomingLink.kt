package dev.tikplayer

import android.content.Intent
import android.net.Uri
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * Pulls a URL out of whatever the system hands us.
 *
 * Share buttons send ACTION_SEND text/plain with a sentence wrapped around the
 * link ("Check this out: https://vm.tiktok.com/ZS.../"), so the text has to be
 * searched, not used as-is.
 */
object IncomingLink {

    private val URL = Regex("""https?://[^\s"'<>]+""")
    private val TRAILING = charArrayOf('.', ',', ')', ']', '!', '?', ';', ':')

    /** Hosts that only wrap the real link in a `u=` query parameter. */
    private val WRAPPERS = setOf("l.instagram.com", "l.facebook.com", "lm.facebook.com")

    /** Hosts that answer with an HTTP redirect rather than a video page. */
    private val SHORTENERS = setOf("fb.me", "www.fb.me")

    private const val MAX_HOPS = 3

    /** fb.me and Instagram check the client before they answer, so they need a
     *  browser UA. */
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; SM-G780G) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /**
     * The link to hand yt-dlp, and one line for the log when a wrapper had to
     * explain itself: a `u=` decoded twice, or a `u=` that never became a URL.
     */
    data class Unwrapped(val url: String, val note: String? = null)

    fun from(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(::extract)
            else -> null
        }
    }

    fun extract(text: String): String? =
        URL.find(text)?.value?.trimEnd(*TRAILING)?.takeIf { it.isNotBlank() }

    /** For the log, so a failure is obvious about which site broke. */
    fun siteOf(url: String): String = when {
        url.contains("tiktok.com") -> "tiktok"
        url.contains("youtu") -> "youtube"
        url.contains("instagram.com") -> "instagram"
        url.contains("facebook.com") || url.contains("fb.watch") || url.contains("fb.me") ->
            "facebook"
        else -> "unknown"
    }

    /**
     * Follow a share wrapper to the video it points at.
     *
     * The apps share the wrapper, not the video: Instagram and Facebook put the
     * real address in a percent-encoded `u=` parameter, and fb.me is a shortener
     * with no page of its own. Handing either to yt-dlp downloads a redirect
     * page instead of a video, so the real link is worked out first.
     *
     * Never throws: a wrapper it cannot follow is returned as-is, with a `note`
     * for the log saying why, and yt-dlp gets it unchanged.
     */
    fun unwrap(url: String): Unwrapped {
        var current = Unwrapped(url)
        repeat(MAX_HOPS) {
            val next = runCatching { nextHop(current.url) }.getOrNull() ?: return current
            // A redirect that only changes the query is the same page again
            // (Facebook bounces /share/ links to themselves with a `wtsid`), and
            // a `u=` that would not decode also comes back as the same URL: in
            // both cases the note it arrived with is all there is to say.
            if (pageOf(next.url) == pageOf(current.url)) {
                return Unwrapped(current.url, next.note ?: current.note)
            }
            current = Unwrapped(next.url, next.note ?: current.note)
        }
        return current
    }

    /** One step towards the real video, or null when this is already it. */
    private fun nextHop(url: String): Unwrapped? {
        val uri = Uri.parse(url)
        return when (uri.host?.lowercase().orEmpty()) {
            in WRAPPERS -> uri.getQueryParameter("u")?.let { uParam(url, it) }
            in SHORTENERS -> redirectTarget(url)?.let { Unwrapped(it) }
            else -> null
        }
    }

    /**
     * Messenger double-encodes the target: `?u=https%253A%252F%252F...` arrives
     * here already decoded once, as `https%3A%2F%2F...`, which is not a URL yet.
     * The second decode only runs when the first value was not one.
     */
    private fun uParam(url: String, value: String): Unwrapped? =
        asHttpUrl(value)?.let { Unwrapped(it) }
            ?: reDecode(value)?.let { Unwrapped(it, "double-encoded u=, decoded twice") }
            ?: Unwrapped(url, "u= present, neither decode was a URL: ${value.take(80)}")

    private fun reDecode(value: String): String? =
        // A '+' still there after the first decode is a literal plus, not a space.
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }
            .getOrNull()?.let(::asHttpUrl)

    private fun pageOf(url: String): String =
        runCatching { Uri.parse(url).let { "${it.host}${it.path}" } }.getOrDefault(url)

    private fun asHttpUrl(value: String): String? =
        value.trim().takeIf { it.startsWith("http://") || it.startsWith("https://") }

    private fun redirectTarget(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", BROWSER_UA)

            if (connection.responseCode !in 300..399) return null
            val location = connection.getHeaderField("Location") ?: return null
            // Relative Locations are allowed by the spec.
            return URL(URL(url), location).toString()
        } finally {
            connection.disconnect()
        }
    }
}
