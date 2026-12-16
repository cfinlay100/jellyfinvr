package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalTrailersTest {
    private val youtube = ExternalTrailer("YouTube", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")

    @Test fun commonYouTubeLinksBecomeOneHttpsWatchLink() {
        listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "http://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "  https://youtube.com/watch?feature=share&v=dQw4w9WgXcQ  ",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ&t=42s#comments",
            "https://WWW.YOUTUBE.COM/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/watch/?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?si=tracking",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
            "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
            "https://www.youtube.com:443/watch?v=dQw4w9WgXcQ",
        ).forEach { assertEquals(it, youtube, ExternalTrailers.parse(it)) }
    }

    @Test fun vimeoVideoPagesAreAccepted() {
        val vimeo = ExternalTrailer("Vimeo", "https://vimeo.com/76979871")
        assertEquals(vimeo, ExternalTrailers.parse("https://vimeo.com/76979871"))
        assertEquals(vimeo, ExternalTrailers.parse("https://player.vimeo.com/video/76979871?h=abc"))
        assertNull(ExternalTrailers.parse("https://vimeo.com/channels/staffpicks"))
        assertNull(ExternalTrailers.parse("https://vimeo.com/076979871"))
    }

    @Test fun anythingElseIsRefused() {
        listOf(
            null, "", "   ", "not a link", "dQw4w9WgXcQ",
            "javascript:alert(1)", "intent://www.youtube.com/watch?v=dQw4w9WgXcQ#Intent;scheme=https;end",
            "file:///sdcard/trailer.mp4", "content://media/trailer", "vnd.youtube:dQw4w9WgXcQ",
            "ftp://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://user:pass@www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com:8443/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com.evil.example/watch?v=dQw4w9WgXcQ",
            "https://evil.example/www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://notyoutube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQx",
            "https://www.youtube.com/watch?v=dQw4w9W%2FcQ",
            "https://www.youtube.com/watch",
            "https://www.youtube.com/channel/UCabcdefghijk",
            "https://www.youtube.com/redirect?q=https://evil.example",
            "https://youtu.be/dQw4w9WgXcQ/extra",
            "https://youtu.be/%64Qw4w9WgXcQ",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ\nhttps://evil.example",
            "https://www.yoùtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&x=" + "a".repeat(2100),
            "https://jellyfin.example/Videos/abc/stream?api_key=secret",
        ).forEach { assertNull(it.toString(), ExternalTrailers.parse(it)) }
    }

    @Test fun duplicatesAndInvalidEntriesAreDropped() {
        assertEquals(
            listOf(youtube, ExternalTrailer("Vimeo", "https://vimeo.com/1")),
            ExternalTrailers.all(listOf(
                "javascript:alert(1)", null,
                "https://youtu.be/dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "https://vimeo.com/1",
            )),
        )
    }
}
