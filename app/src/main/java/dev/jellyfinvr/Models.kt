package dev.jellyfinvr

data class Account(
    val server: String, val userId: String, val name: String, val token: String, val deviceId: String
) {
    override fun toString() = "Account(redacted)"
}

data class Title(
    val id: String, val name: String, val type: String, val overview: String,
    val imageTag: String?, val resumeMs: Long, val durationMs: Long,
    val played: Boolean, val favorite: Boolean, val subtitle: String,
    /** A parent's portrait poster (a series for its seasons and episodes), when it has one. */
    val posterId: String? = null, val posterTag: String? = null,
    /** The series an episode belongs to, so playback can find the next episode. */
    val seriesId: String? = null,
)

/** A genre or person to browse by: the server's id and display name. */
data class Facet(val id: String, val name: String)

/** A cast member and the part they play, when known. */
data class CastMember(val person: Facet, val role: String)

/** What the details page shows beyond the [Title] itself. */
data class TitleDetails(
    val tagline: String = "",
    val genres: List<Facet> = emptyList(),
    val cast: List<CastMember> = emptyList(),
    /** How many versions (media sources) the server has, such as 4K and 1080p files. */
    val versions: Int = 0,
)

/** A named point in a title the viewer can jump to. */
data class Chapter(val name: String, val startMs: Long)

/** A part of a title the viewer may want to skip, from the server's media segments. */
data class Segment(val kind: Kind, val startMs: Long, val endMs: Long) {
    enum class Kind { INTRO, OUTRO }
}

/** One page of titles. [more] is true when the server has titles after this page. */
data class LibraryPage(val items: List<Title>, val more: Boolean)

data class LinkCode(val code: String, val secret: String) {
    override fun toString() = "LinkCode(redacted)"
}
