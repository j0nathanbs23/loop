package dev.tikplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The two decisions that are easy to break and hard to notice: which file on
 * disk counts as the finished video, and which formats each site is asked for.
 */
class ResolverTest {

    @get:Rule
    val temp = TemporaryFolder()

    // ---- pickOutput: only the merged result may be played ----

    @Test
    fun pickOutputReturnsTheFinishedVideo() {
        val dir = temp.newFolder()
        File(dir, "video.mp4").writeBytes(ByteArray(16))

        assertEquals("video.mp4", Resolver.pickOutput(dir)?.name)
    }

    @Test
    fun pickOutputIgnoresMergedFragments() {
        // yt-dlp writes these while merging; the video-only one has no audio.
        val dir = temp.newFolder()
        File(dir, "video.f137.mp4").writeBytes(ByteArray(16))
        File(dir, "video.f251.webm").writeBytes(ByteArray(16))

        assertNull(Resolver.pickOutput(dir))
    }

    @Test
    fun pickOutputIgnoresAPartialDownload() {
        val dir = temp.newFolder()
        File(dir, "video.mp4.part").writeBytes(ByteArray(16))

        assertNull(Resolver.pickOutput(dir))
    }

    @Test
    fun pickOutputIgnoresAnEmptyFile() {
        val dir = temp.newFolder()
        File(dir, "video.mp4").createNewFile()

        assertNull(Resolver.pickOutput(dir))
    }

    @Test
    fun pickOutputOnAMissingDirectoryIsNull() {
        assertNull(Resolver.pickOutput(File(temp.root, "never-created")))
    }

    // ---- attemptsFor: the format each site is asked for, in order ----

    @Test
    fun youtubeLeadsWithTheMergeSortedTo720() {
        val first = Resolver.attemptsFor("https://www.youtube.com/shorts/abc123").first()

        assertEquals(
            listOf("-f", "bv*+ba/b", "--merge-output-format", "mp4", "-S", "res:720"),
            first,
        )
    }

    @Test
    fun youtubeCapIsASortNotAPixelHeightFilter() {
        val args = Resolver.attemptsFor("https://youtu.be/abc123").flatten()

        assertTrue("the 720p cap must be -S res:720, was: $args", "res:720" in args)
        assertTrue(
            "a height<= filter reads a vertical Short as 1280 and drops it to 360p",
            args.none { it.contains("height<=") },
        )
    }

    @Test
    fun youtubeKeepsMuxedFallbacksForWhenTheMergeFails() {
        val attempts = Resolver.attemptsFor("https://www.youtube.com/shorts/abc123")

        assertTrue(attempts.contains(listOf("-f", "b[ext=mp4][acodec!=none]")))
        assertTrue(attempts.contains(listOf("-f", "b")))
    }

    @Test
    fun otherSitesStillLeadWithAMuxedH264File() {
        assertEquals(
            listOf("-f", "b[ext=mp4][vcodec^=h264][acodec!=none]"),
            Resolver.attemptsFor("https://vm.tiktok.com/ZSabc123/").first(),
        )
    }

    @Test
    fun everySiteEndsWithNoSelectorAtAll() {
        listOf(
            "https://www.youtube.com/shorts/abc123",
            "https://www.instagram.com/reel/abc/",
            "https://www.facebook.com/watch/?v=1",
            "https://vm.tiktok.com/ZSabc123/",
        ).forEach { pageUrl ->
            assertEquals(pageUrl, emptyList<String>(), Resolver.attemptsFor(pageUrl).last())
        }
    }
}
