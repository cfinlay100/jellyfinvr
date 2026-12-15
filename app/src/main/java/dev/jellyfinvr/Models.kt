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
)

/** One page of titles. [more] is true when the server has titles after this page. */
data class LibraryPage(val items: List<Title>, val more: Boolean)

data class LinkCode(val code: String, val secret: String) {
    override fun toString() = "LinkCode(redacted)"
}
