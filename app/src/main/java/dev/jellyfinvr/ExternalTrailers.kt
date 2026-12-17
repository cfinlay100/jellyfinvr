package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Turns the trailer links Jellyfin stores for a title (its RemoteTrailers) into links that are
 * safe to hand to the browser.
 *
 * Only video pages on approved sites are accepted, and each link is rebuilt as an HTTPS address
 * from the video id alone, so nothing else from the stored link (extra query parameters,
 * credentials, ports, fragments or other schemes) ever reaches the browser.
 */
object ExternalTrailers {
    private const val MAX_LENGTH = 2048
    private val YOUTUBE_ID = Regex("[A-Za-z0-9_-]{11}")
    private val VIMEO_ID = Regex("[1-9][0-9]{0,11}")
    private val YOUTUBE_HOSTS = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com",
        "youtube-nocookie.com", "www.youtube-nocookie.com",
    )
    private val YOUTUBE_PATHS = setOf("shorts", "embed", "v", "live")
    private val VIMEO_HOSTS = setOf("vimeo.com", "www.vimeo.com")

    /** The safe link for [raw], or null when it isn't a video page on an approved site. */
    fun parse(raw: String?): ExternalTrailer? {
        val text = raw?.trim() ?: return null
        if (text.isEmpty() || text.length > MAX_LENGTH || text.any { it.code <= 0x20 || it.code >= 0x7f }) return null
        // Accepts only http and https.
        val url = text.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (url.port != HttpUrl.defaultPort(url.scheme)) return null
        val path = url.encodedPathSegments.filter { it.isNotEmpty() }
        return when (url.host) {
            in YOUTUBE_HOSTS -> youtube(when {
                path == listOf("watch") -> url.queryParameter("v")
                path.size == 2 && path[0] in YOUTUBE_PATHS -> path[1]
                else -> null
            })
            "youtu.be" -> youtube(path.singleOrNull())
            in VIMEO_HOSTS -> vimeo(path.singleOrNull())
            "player.vimeo.com" -> vimeo(path.takeIf { it.size == 2 && it[0] == "video" }?.get(1))
            else -> null
        }
    }

    /** The distinct safe links among [raw], in the server's order. */
    fun all(raw: List<String?>): List<ExternalTrailer> = raw.mapNotNull(::parse).distinct()

    private fun youtube(id: String?) = id?.takeIf { it.matches(YOUTUBE_ID) }
        ?.let { ExternalTrailer("YouTube", "https://www.youtube.com/watch?v=$it") }

    private fun vimeo(id: String?) = id?.takeIf { it.matches(VIMEO_ID) }
        ?.let { ExternalTrailer("Vimeo", "https://vimeo.com/$it") }
}
