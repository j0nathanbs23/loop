package dev.tikplayer

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File

/**
 * Resolve a video link to a downloadable file via yt-dlp.
 *
 * The app never streams: on this network TikTok's CDN answers 403 to everything
 * that is not yt-dlp, so the file is fetched and played locally instead.
 */
object Resolver {

    data class Outcome(
        /** Null when yt-dlp picked a merged video+audio pair (YouTube). */
        val playUrl: String?,
        val videoId: String,
        val summary: String,
        val argsUsed: String,
        val millis: Long,
        /** The metadata this resolve already paid for, so the download does not
         *  have to extract the page a second time. */
        val infoJson: String?,
    )

    /** Muxed h264 mp4 -- what TikTok/Instagram/Facebook serve, and the codec the
     *  S20 FE certainly decodes in hardware. */
    private val MUXED_H264 = listOf("-f", "b[ext=mp4][vcodec^=h264][acodec!=none]")

    /** Best video + best audio, merged to mp4 (needs the bundled ffmpeg). */
    private val MERGE = listOf("-f", "bv*+ba/b", "--merge-output-format", "mp4")

    /** Same merge, sorted towards 720p: on a phone screen the extra pixels are
     *  invisible and the file is about half the size, which is most of the wait
     *  before playback starts. `res` measures the short side, so a vertical
     *  Short counts as 720p (720x1280) -- a `height<=720` filter would read
     *  that as 1280 and drop the video to a muxed 360p. */
    private val MERGE_720 = MERGE + listOf("-S", "res:720")

    /** Any muxed mp4, then any muxed container, then yt-dlp's own default. */
    private val MUXED_MP4 = listOf("-f", "b[ext=mp4][acodec!=none]")
    private val ANY_MUXED = listOf("-f", "b")

    /** TikTok / Instagram / Facebook: single-file first, merge as a fallback. */
    private val ATTEMPTS = listOf(MUXED_H264, MERGE, MUXED_MP4, ANY_MUXED, emptyList())

    /**
     * YouTube asks for the merge first, because [MUXED_H264] can never match it:
     * YouTube reports `avc1.*` codec strings and serves nothing above 360p as a
     * single file. Leading with the merge makes that explicit instead of relying
     * on the selector happening to fail, and keeps the 360p muxed formats as a
     * fallback for when ffmpeg is missing. The merge is capped at 720p so a
     * Short is not fetched at 1080p just to be shown on a phone.
     */
    private val YOUTUBE_ATTEMPTS = listOf(MERGE_720, MUXED_MP4, ANY_MUXED, emptyList())

    internal fun attemptsFor(pageUrl: String): List<List<String>> =
        if (IncomingLink.siteOf(pageUrl) == "youtube") YOUTUBE_ATTEMPTS else ATTEMPTS

    /** @throws Exception when every format selector fails. */
    fun resolve(pageUrl: String): Outcome {
        val attempts = attemptsFor(pageUrl)
        val failures = mutableListOf<String>()
        for (args in attempts) {
            try {
                return attempt(pageUrl, args)
            } catch (e: Exception) {
                failures += "${args.joinToString(" ").ifEmpty { "(default)" }} -> ${e.message}"
            }
        }
        throw IllegalStateException(
            "all ${attempts.size} format attempts failed:\n" + failures.joinToString("\n")
        )
    }

    private fun attempt(pageUrl: String, extraArgs: List<String>): Outcome {
        val request = YoutubeDLRequest(pageUrl).apply {
            addOption("--dump-json")
            addOption("--no-warnings")
            addOption("--no-playlist")
            extraArgs.chunked(2).forEach { if (it.size == 2) addOption(it[0], it[1]) }
        }

        val started = System.currentTimeMillis()
        val response = YoutubeDL.getInstance().execute(request)
        val millis = System.currentTimeMillis() - started

        val stdout = response.out?.trim().orEmpty()
        if (stdout.isEmpty()) {
            error("no stdout (exit=${response.exitCode}) stderr=${response.err?.take(800)}")
        }

        val json = stdout.lineSequence().firstOrNull { it.trimStart().startsWith("{") }
            ?: error("no JSON in stdout:\n${stdout.take(800)}")
        val obj = JSONObject(json)

        // A merged selection (e.g. YouTube's "137+251") reports its parts under
        // "requested_formats" and has no top-level "url" -- that is a success,
        // not a failure, so it must not abort the attempt.
        val playUrl = obj.optString("url").takeIf { it.isNotBlank() }

        val summary = buildString {
            appendLine("title    : ${obj.optString("title").take(90)}")
            appendLine("id       : ${obj.optString("id")}")
            appendLine("uploader : ${obj.optString("uploader")}${obj.optString("channel").takeIf { it.isNotBlank() }?.let { " / $it" } ?: ""}")
            appendLine("format   : ${obj.optString("format_id")}")
            appendLine("codec    : ${obj.optString("vcodec")} / ${obj.optString("acodec")}")
            appendLine("res      : ${obj.optString("resolution")}")
            appendLine("duration : ${obj.optDouble("duration", -1.0)}s")
            append("elapsed  : ${millis}ms")
        }

        return Outcome(
            playUrl = playUrl,
            videoId = obj.optString("id"),
            summary = summary,
            argsUsed = extraArgs.joinToString(" ").ifEmpty { "(default)" },
            millis = millis,
            infoJson = json,
        )
    }

    /**
     * Fetch the video file. Results are cached per site and video id, so
     * reopening the same clip is instant.
     *
     * [infoJson] is the metadata [resolve] already pulled. Handed back with
     * `--load-info-json` it skips a second extraction -- the slow half of a
     * YouTube open -- and yt-dlp downloads straight from the URLs in it. If that
     * run fails (an expired URL, say) the plain page URL is tried after it, so
     * the worst case is the old two-extraction behaviour.
     *
     * [processId] names the yt-dlp process so [cancel] can stop it from outside
     * the blocking call that started it.
     */
    fun download(
        pageUrl: String,
        videoId: String,
        cacheDir: File,
        processId: String,
        infoJson: String?,
        onProgress: (Int) -> Unit,
    ): File {
        // The site has to be part of the key: YouTube ids and Instagram
        // shortcodes are both 11 chars from the same alphabet.
        val outDir = File(cacheDir, "ytdl-${IncomingLink.siteOf(pageUrl)}-" + videoId.ifBlank { "unknown" })

        pickOutput(outDir)?.let { return it }

        val infoFile = infoJson?.let { File(cacheDir, outDir.name + ".info.json").apply { writeText(it) } }
        val sources = mutableListOf<List<String>>()
        if (infoFile != null) sources.add(listOf("--load-info-json", infoFile.absolutePath))
        sources.add(emptyList())

        val attempts = attemptsFor(pageUrl)
        val failures = mutableListOf<String>()
        try {
            for (source in sources) {
                for (args in attempts) {
                    try {
                        outDir.mkdirs()
                        outDir.listFiles()?.forEach { it.delete() }

                        val request = YoutubeDLRequest(pageUrl).apply {
                            addOption("--no-warnings")
                            addOption("--no-playlist")
                            addOption("-o", File(outDir, "video.%(ext)s").absolutePath)
                            source.chunked(2).forEach { addOption(it[0], it[1]) }
                            args.chunked(2).forEach { if (it.size == 2) addOption(it[0], it[1]) }
                        }
                        var lastPercent = -1
                        YoutubeDL.getInstance().execute(request, processId) { progress, _, _ ->
                            val percent = (progress * 100).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }

                        pickOutput(outDir)?.let { return it }
                        error("yt-dlp finished but wrote no file")
                    } catch (e: YoutubeDL.CanceledException) {
                        // A superseded run was stopped on purpose: retrying here
                        // would start the very download that was just cancelled.
                        throw e
                    } catch (e: Exception) {
                        val label = (source + args).joinToString(" ").ifEmpty { "(default)" }
                        failures += "$label -> ${e.message}"
                    }
                }
            }
            throw IllegalStateException("all download attempts failed:\n" + failures.joinToString("\n"))
        } finally {
            // Leaving anything behind is pointless: the metadata belongs to this
            // run, and a cancelled or failed fetch only leaves fragments.
            infoFile?.delete()
            if (pickOutput(outDir) == null) outDir.listFiles()?.forEach { it.delete() }
        }
    }

    /** One yt-dlp process id per run, so a superseded run's fetch can be killed
     *  by id even while the call that started it is still blocking. */
    fun downloadId(run: Int): String = "download-$run"

    /**
     * Stop the yt-dlp process a download is waiting on. The blocking call itself
     * cannot be interrupted, so the process it reads is killed and `execute`
     * throws [YoutubeDL.CanceledException] instead.
     */
    fun cancel(processId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }

    /**
     * The finished file is written as `video.<ext>`; while merging, yt-dlp first
     * writes fragments named `video.f137.mp4` / `video.f251.webm`. Only the exact
     * `video` name counts -- a fragment is video-only, so falling back to the
     * largest file would play a silent result.
     */
    internal fun pickOutput(dir: File): File? =
        dir.listFiles()
            ?.firstOrNull { it.isFile && it.length() > 0L && it.nameWithoutExtension == "video" }
}
