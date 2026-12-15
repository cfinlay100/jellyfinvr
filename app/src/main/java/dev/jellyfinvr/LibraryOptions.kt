package dev.jellyfinvr

/** Sort choices for browsable library sections, as keys the client and panel share. */
object LibrarySort {
    const val NAME = "name"
    const val ADDED = "added"
    const val RELEASED = "released"
    const val RATING = "rating"

    /** Keys and their labels, in the order the panel offers them. */
    val choices = listOf(NAME to "A–Z", ADDED to "Date added", RELEASED to "Release date", RATING to "Rating")

    /** Jellyfin's sortBy and sortOrder for [key], or null when the key is unknown. */
    internal fun query(key: String): Pair<String, String>? = when (key) {
        NAME -> "SortName" to "Ascending"
        ADDED -> "DateCreated,SortName" to "Descending,Ascending"
        RELEASED -> "PremiereDate,ProductionYear,SortName" to "Descending,Descending,Ascending"
        RATING -> "CommunityRating,SortName" to "Descending,Ascending"
        else -> null
    }
}

/** Watched and favourite filters for browsable library sections. */
object LibraryFilter {
    const val ALL = "all"
    const val UNWATCHED = "unwatched"
    const val WATCHED = "watched"
    const val FAVORITES = "favorites"

    val choices = listOf(ALL to "All", UNWATCHED to "Unwatched", WATCHED to "Watched", FAVORITES to "Favorites")

    /** Jellyfin's filters value for [key] (empty for all), or null when the key is unknown. */
    internal fun query(key: String): String? = when (key) {
        ALL -> ""
        UNWATCHED -> "IsUnplayed"
        WATCHED -> "IsPlayed"
        FAVORITES -> "IsFavorite"
        else -> null
    }
}

/** Which controls and membership rules each library section has. */
object LibrarySections {
    /** Sections whose order the viewer can change. */
    fun sortable(section: String) = section in setOf("movies", "series", "favorites", "collections", "playlists")

    /** The filter choices a section offers; empty when it has none. */
    fun filters(section: String): List<Pair<String, String>> = when (section) {
        "movies", "series" -> LibraryFilter.choices
        "favorites" -> LibraryFilter.choices.filter { it.first != LibraryFilter.FAVORITES }
        else -> emptyList()
    }

    /**
     * Whether [title] still belongs in [section] under [filter] after a favourite or watched change,
     * so a changed title can leave the grid at once instead of waiting for a reload.
     */
    fun keeps(section: String, filter: String, title: Title): Boolean {
        if (section == "favorites" && !title.favorite) return false
        if ((section == "resume" || section == "next") && title.played) return false
        if (section == "resume" && title.resumeMs <= 0) return false
        return when (filter) {
            LibraryFilter.UNWATCHED -> !title.played
            LibraryFilter.WATCHED -> title.played
            LibraryFilter.FAVORITES -> title.favorite
            else -> true
        }
    }
}
