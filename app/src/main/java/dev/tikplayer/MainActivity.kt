package dev.tikplayer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import android.webkit.MimeTypeMap
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private const val EXAMPLE_URL =
    "https://www.tiktok.com/@scout2015/video/6718335390845095173"

class MainActivity : ComponentActivity() {

    private val incomingUrl = mutableStateOf<String?>(null)
    private val incomingTick = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consume(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0B0B0F)) {
                    ProbeScreen(incomingUrl.value, incomingTick.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consume(intent)
    }

    private fun consume(intent: Intent?) {
        val url = IncomingLink.from(intent) ?: return
        incomingUrl.value = url
        incomingTick.value += 1
    }
}

@Composable
private fun ProbeScreen(incoming: String?, incomingTick: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var ready by remember { mutableStateOf(false) }
    var initStatus by remember { mutableStateOf("initialising yt-dlp (first run unpacks python)…") }
    var busy by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf(EXAMPLE_URL) }
    var log by remember { mutableStateOf("") }
    var playerStatus by remember { mutableStateOf("") }
    var playUri by remember { mutableStateOf<String?>(null) }
    var playFile by remember { mutableStateOf<File?>(null) }
    var playId by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saveNote by remember { mutableStateOf("") }
    var overlayVisible by remember { mutableStateOf(true) }
    // Bumped by every play(): a superseded run must not write the status pill
    // or clear `busy` on behalf of the run that replaced it.
    val runSerial = remember { AtomicInteger(0) }

    fun say(line: String) {
        log = if (log.isEmpty()) line else "$log\n$line"
    }

    suspend fun play(raw: String) {
        val myRun = runSerial.incrementAndGet()
        // A superseded download is a blocking call nothing can interrupt, so it
        // is stopped by killing the yt-dlp process it was started with.
        Resolver.cancel(Resolver.downloadId(myRun - 1))
        busy = true
        // finally, not a trailing assignment: anything that escaped from here
        // left busy set, and with it the Play button dead until a restart.
        try {
            playUri = null
            playFile = null
            playId = ""
            saving = false
            saveNote = ""
            overlayVisible = true
            playerStatus = ""
            log = ""

            // Share buttons hand out wrappers as often as they hand out videos,
            // so the real link is worked out before yt-dlp sees anything.
            val unwrapped = withContext(Dispatchers.IO) { IncomingLink.unwrap(raw) }
            val target = unwrapped.url

            say("========== ${IncomingLink.siteOf(target)} link ==========")
            if (target == raw) {
                say("url: $target")
            } else {
                say("share link: $raw")
                url = target
            }
            // Only when a wrapper needed explaining: decoded twice, or a u= that
            // never became a URL.
            unwrapped.note?.let { say(it) }
            if (target != raw) say("unwrapped -> $target")
            val result = withContext(Dispatchers.IO) { runCatching { Resolver.resolve(target) } }

            result.onSuccess { resolved ->
                say("SUCCESS in ${resolved.millis}ms  [args: ${resolved.argsUsed}]")
                say(resolved.summary)
                say(
                    "playUrl : " + (resolved.playUrl?.take(120)
                        ?: "(merged video+audio — no single url)")
                )
                say("streaming skipped: the CDN refuses anything but yt-dlp, so the file is fetched")

                playerStatus = "resolved in ${resolved.millis}ms — fetching the file with yt-dlp…"
                val fetchStarted = System.currentTimeMillis()
                val fetched = withContext(Dispatchers.IO) {
                    runCatching {
                        Resolver.download(
                            target,
                            resolved.videoId,
                            context.cacheDir,
                            Resolver.downloadId(myRun),
                            resolved.infoJson,
                        ) { percent ->
                            // Called from yt-dlp's reader thread; snapshot state
                            // takes writes from any thread, the UI redraws.
                            if (runSerial.get() == myRun) {
                                playerStatus = "fetching the file… $percent%"
                            }
                        }
                    }
                }
                fetched.onSuccess { file ->
                    val fetchMillis = System.currentTimeMillis() - fetchStarted
                    say("fetched ${file.length() / 1024}KB in ${fetchMillis}ms -> ${file.name}")
                    playerStatus = "playing the downloaded copy…"
                    playFile = file
                    playId = resolved.videoId
                    playUri = Uri.fromFile(file).toString()
                }.onFailure { error ->
                    say("download failed: ${error.message}")
                    playerStatus = "download failed — see log"
                }
            }.onFailure { error ->
                say("FAILED\n${error.message}")
                playerStatus = "resolve failed: ${error.message?.take(120)}"
            }
        } finally {
            // A cancelled run still gets here, and it may do so after the run
            // that replaced it has set busy itself.
            if (runSerial.get() == myRun) busy = false
        }
    }

    // Saving the copy that is already on disk: nothing is re-fetched, the file
    // just gets published into the gallery.
    fun save(file: File) {
        saving = true
        saveNote = "saving…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { saveToGallery(context, file, playId) }
            }
            result.onSuccess { folder ->
                saveNote = "saved to $folder"
                playerStatus = "saved to $folder"
                say("saved -> $folder")
            }.onFailure { error ->
                saveNote = "save failed — see log"
                say("save failed: ${error.message}")
            }
            saving = false
        }
    }

    LaunchedEffect(Unit) {
        val started = System.currentTimeMillis()
        val result = withContext(Dispatchers.IO) {
            runCatching {
                YoutubeDL.getInstance().init(context.applicationContext)
                FFmpeg.getInstance().init(context.applicationContext)
            }
        }
        val elapsed = System.currentTimeMillis() - started
        result.onSuccess {
            ready = true
            initStatus = "yt-dlp + ffmpeg initialised in ${elapsed}ms"
        }.onFailure {
            initStatus = "INIT FAILED: ${it::class.simpleName}: ${it.message}"
        }
        say(initStatus)
    }

    LaunchedEffect(incomingTick, ready) {
        if (!ready || incomingTick == 0) return@LaunchedEffect
        val target = incoming?.trim().orEmpty()
        if (target.isEmpty()) return@LaunchedEffect
        url = target
        play(target)
    }

    val player = remember(playUri) {
        playUri?.let { uri ->
            buildPlayer(
                context = context,
                uri = uri,
                onEvent = { event ->
                    playerStatus = event
                    say(event)
                },
                onError = { error ->
                    playerStatus = "playback failed: ${error.errorCodeName}"
                    say("PLAYBACK FAILED -> ${error.errorCodeName}: ${error.message}")
                },
            )
        }
    }
    DisposableEffect(playUri) {
        player?.playWhenReady = true
        onDispose { player?.release() }
    }

    Box(modifier = Modifier.fillMaxSize()) {

        Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Loop",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { openLinkSettings(context) }) {
                    Text("Link settings", fontSize = 12.sp)
                }
            }

            Text(
                text = initStatus,
                fontSize = 11.sp,
                color = if (ready) Color(0xFF66D97F) else Color(0xFFFFB86B),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Video URL") },
                placeholder = { Text("TikTok / YouTube / Instagram / Facebook") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = {
                        val target = url.trim()
                        if (target.isEmpty()) return@Button
                        scope.launch { play(target) }
                    },
                    enabled = ready && !busy,
                ) {
                    Text(if (busy) "Working…" else "Play")
                }

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            busy = true
                            say("updating yt-dlp from stable channel…")
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    YoutubeDL.getInstance()
                                        .updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
                                }
                            }
                            result.onSuccess { say("yt-dlp updated (returned=$it)") }
                                .onFailure { say("update FAILED: ${it.message}") }
                            busy = false
                        }
                    },
                    enabled = ready && !busy,
                ) {
                    Text("Update yt-dlp")
                }

                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.padding(start = 4.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }

            if (playUri == null) {
                Text(
                    text = "Links only open here after Link settings → Open supported links → " +
                        "add tiktok.com / youtube.com / instagram.com / facebook.com " +
                        "(Android cannot verify domains we don't own).",
                    fontSize = 10.sp,
                    color = Color(0xFF8A8A96),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            if (playerStatus.isNotEmpty()) {
                Text(
                    text = playerStatus,
                    fontSize = 11.sp,
                    color = Color(0xFF9FD0FF),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "log",
                    fontSize = 11.sp,
                    color = Color(0xFF8A8A96),
                    modifier = Modifier.weight(1f),
                )
                if (player != null && !overlayVisible) {
                    TextButton(
                        onClick = {
                            overlayVisible = true
                            player.playWhenReady = true
                        },
                    ) {
                        Text("Show video", fontSize = 12.sp)
                    }
                }
                TextButton(
                    onClick = { copyToClipboard(context, log) },
                    enabled = log.isNotEmpty(),
                ) {
                    Text("Copy log", fontSize = 12.sp)
                }
            }

            // The player is a full-screen overlay, not a layout block, so the
            // log always keeps the whole screen below the controls.
            SelectionContainer(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF15151B), RoundedCornerShape(8.dp))
                    .padding(8.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = if (log.isEmpty()) "…" else log,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = Color(0xFFCFCFD8),
                )
            }
        }

        if (overlayVisible && player != null) {
            VideoOverlay(
                player = player,
                onClose = {
                    overlayVisible = false
                    player.pause()
                },
                onSave = {
                    val file = playFile
                    if (file != null && !saving) save(file)
                },
                saveLabel = if (saving) "Saving…" else "Save",
                message = saveNote,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Full-screen player with a close X. FIT keeps the whole frame visible (no
 * cropping of the caption/watermark); video is taller than a 20:9 screen so
 * this still fills the width, letterboxed against black.
 */
@Composable
private fun VideoOverlay(
    player: ExoPlayer,
    onClose: () -> Unit,
    onSave: () -> Unit,
    saveLabel: String,
    message: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    keepScreenOn = true
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setBackgroundColor(android.graphics.Color.BLACK)
                }
            },
            update = { view -> view.player = player },
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 40.dp, end = 16.dp)
                .size(36.dp)
                .clip(CircleShape)
                .background(Color(0xCC000000))
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Text("✕", color = Color.White, fontSize = 16.sp)
        }

        if (message.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(bottom = 96.dp, end = 16.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xCC000000))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = message,
                    color = Color.White,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Save sits bottom right, out of the way of the picture but reachable
        // one-handed; tapping it publishes the playing copy to the gallery.
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = 40.dp, end = 16.dp)
                .clip(RoundedCornerShape(50))
                .background(Color(0xCC000000))
                .clickable(onClick = onSave)
                .padding(horizontal = 18.dp, vertical = 12.dp),
        ) {
            Text(saveLabel, color = Color.White, fontSize = 14.sp)
        }
    }
}

/**
 * Publish a downloaded clip to the gallery so it survives the cache being
 * cleared. On Android 10+ an app may insert its own MediaStore rows without any
 * storage permission; the row stays hidden (IS_PENDING) until the copy finishes.
 */
private fun saveToGallery(context: Context, file: File, videoId: String): String {
    val extension = file.extension.ifBlank { "mp4" }
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "video/mp4"
    val folder = Environment.DIRECTORY_MOVIES + "/Loop"
    // MediaStore rejects names it cannot map to a file.
    val safeId = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "clip" }
    val name = "Loop-$safeId.$extension"

    val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, name)
        put(MediaStore.Video.Media.MIME_TYPE, mime)
        put(MediaStore.Video.Media.RELATIVE_PATH, folder)
        put(MediaStore.Video.Media.IS_PENDING, 1)
    }

    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        ?: error("MediaStore refused the insert")
    try {
        resolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        } ?: error("MediaStore gave no output stream")

        resolver.update(uri, ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }, null, null)
    } catch (e: Exception) {
        // Leave no half-written clip in the gallery.
        runCatching { resolver.delete(uri, null, null) }
        throw e
    }

    // The folder, not the name: MediaStore may have appended " (1)" to it.
    return folder
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Loop log", text))
}

private fun openLinkSettings(context: Context) {
    val packageUri = Uri.parse("package:${context.packageName}")
    val opened = runCatching {
        context.startActivity(Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, packageUri))
    }
    if (opened.isFailure) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
            )
        }
    }
}

private fun buildPlayer(
    context: Context,
    uri: String,
    onEvent: (String) -> Unit,
    onError: (PlaybackException) -> Unit,
): ExoPlayer = ExoPlayer.Builder(context).build().apply {
    addListener(object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            onEvent("player state=${playbackStateName(playbackState)}")
        }

        override fun onPlayerError(error: PlaybackException) {
            onError(error)
        }
    })
    setMediaItem(MediaItem.fromUri(uri))
    // Loop until the overlay is closed.
    repeatMode = Player.REPEAT_MODE_ONE
    prepare()
    playWhenReady = true
}

private fun playbackStateName(state: Int): String = when (state) {
    Player.STATE_IDLE -> "IDLE"
    Player.STATE_BUFFERING -> "BUFFERING"
    Player.STATE_READY -> "READY"
    Player.STATE_ENDED -> "ENDED"
    else -> state.toString()
}
