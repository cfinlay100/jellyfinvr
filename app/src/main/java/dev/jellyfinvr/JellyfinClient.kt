package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Blocking Jellyfin API client. Call it from a worker thread.
 *
 * Every request goes to [server], the normalized base URL, and redirects are refused, so a
 * session token is only ever sent to the address the user entered. Failed requests throw
 * [IOException] with a message that is safe to show; a rejected session is exactly
 * [SESSION_EXPIRED].
 */
class JellyfinClient(server: String, val deviceId: String) {
    private val base: HttpUrl = normalize(server)

    /** The normalized server address, without a trailing slash. Stored in [Account.server]. */
    val server: String = base.toString().trimEnd('/')

    init {
        require(deviceId.matches(SAFE_VALUE)) { "Invalid device ID" }
    }

    fun login(username: String, password: String): Account {
        require(username.isNotBlank()) { "Enter a username" }
        val body = JSONObject().put("Username", username).put("Pw", password)
        val response = call(post(url("Users", "AuthenticateByName"), json(body)), null, error = { code ->
            when (code) {
                400, 401 -> "Incorrect username or password"
                403 -> "This account can't sign in"
                else -> null
            }
        })
        return account(parse(response, JSONObject::class.java))
    }

    fun beginQuickConnect(): LinkCode {
        val response = call(post(url("QuickConnect", "Initiate"), EMPTY), null, error = ::quickConnectError)
        val json = parse(response, JSONObject::class.java)
        val code = json.string("Code")
        val secret = json.string("Secret")
        if (code == null || secret == null || !secret.matches(SAFE_VALUE)) throw unexpected()
        return LinkCode(code, secret)
    }

    /** Checks once. Returns null until the code is approved from another signed-in device. */
    fun pollQuickConnect(link: LinkCode): Account? {
        require(link.secret.matches(SAFE_VALUE)) { "Invalid Quick Connect code" }
        val state = url("QuickConnect", "Connect").newBuilder()
            .addQueryParameter("secret", link.secret).build()
        val json = parse(call(get(state), null, error = ::quickConnectError), JSONObject::class.java)
        if (json.opt("Authenticated") != true) return null
        val body = JSONObject().put("Secret", link.secret)
        val response = call(post(url("Users", "AuthenticateWithQuickConnect"), json(body)), null, error = ::quickConnectError)
        return account(parse(response, JSONObject::class.java))
    }

    /** Revokes the session on the server. An already expired session counts as signed out. */
    fun logout(account: Account) {
        try {
            call(post(url("Sessions", "Logout"), EMPTY), account)
        } catch (e: IOException) {
            if (e.message != SESSION_EXPIRED) throw e
        }
    }

    /**
     * One page of a library section: resume, next, latest, suggested, movies, series, favorites,
     * collections, playlists, search, children, playlist, genre or person. genre and person take
     * the genre's or person's id as [parentId] and list their films and series. [parentId] limits a section to a library; children
     * and playlist need it (a series lists its seasons, a season its episodes, a collection its
     * titles, a playlist its entries in order). Search with a blank [query] returns nothing.
     * [sort] and [filter] take [LibrarySort] and [LibraryFilter] keys and apply to the browsable
     * sections. Music, photos and books are dropped: this client only plays video.
     */
    fun list(
        account: Account,
        section: String,
        parentId: String? = null,
        query: String = "",
        start: Int = 0,
        limit: Int = 24,
        sort: String = LibrarySort.NAME,
        filter: String = LibraryFilter.ALL,
    ): List<Title> = page(account, section, parentId, query, start, limit, sort, filter).items

    /** Like [list], and also says whether the server has more titles after this page. */
    fun page(
        account: Account,
        section: String,
        parentId: String? = null,
        query: String = "",
        start: Int = 0,
        limit: Int = 24,
        sort: String = LibrarySort.NAME,
        filter: String = LibraryFilter.ALL,
    ): LibraryPage {
        require(start >= 0) { "start must not be negative" }
        require(limit in 1..MAX_PAGE) { "limit must be 1..$MAX_PAGE" }
        val order = requireNotNull(LibrarySort.query(sort)) { "Unknown sort: $sort" }
        val flags = requireNotNull(LibraryFilter.query(filter)) { "Unknown filter: $filter" }
        val parent = parentId?.let(::itemId)
        var scoped = true
        val url = when (section) {
            "resume" -> items(account, "UserItems", "Resume").page(start, limit)
                .addQueryParameter("mediaTypes", "Video")
            "next" -> items(account, "Shows", "NextUp").page(start, limit)
            "suggested" -> {
                // Recommendations come in a few categories with no paging; one page holds them all.
                if (start > 0) return LibraryPage(emptyList(), false)
                return LibraryPage(suggested(account, limit), false)
            }
            "genre", "person" -> {
                requireNotNull(parent) { "$section needs a parentId" }
                scoped = false
                library(account, "Movie,Series", order, flags)
                    .addQueryParameter(if (section == "genre") "genreIds" else "personIds", parent)
                    .page(start, limit)
            }
            "latest" -> {
                // Latest has no offset; fetch up to the end of the page and drop the start.
                if (start + limit > MAX_PAGE) return LibraryPage(emptyList(), false)
                items(account, "Items", "Latest").addQueryParameter("limit", (start + limit).toString())
            }
            "movies" -> library(account, "Movie", order, flags).page(start, limit)
            "series" -> library(account, "Series", order, flags).page(start, limit)
            "favorites" -> library(account, "Movie,Series,Season,Episode", order,
                listOf("IsFavorite", flags).filter { it.isNotEmpty() }.joinToString(",")).page(start, limit)
            "collections" -> library(account, "BoxSet", order, flags).page(start, limit)
            "playlists" -> library(account, "Playlist", order, flags).page(start, limit)
            "search" -> {
                val term = query.trim()
                if (term.isEmpty()) return LibraryPage(emptyList(), false)
                items(account, "Items").addQueryParameter("searchTerm", term.take(MAX_QUERY))
                    .addQueryParameter("recursive", "true")
                    .addQueryParameter("includeItemTypes", "Movie,Series,Episode")
                    .page(start, limit)
            }
            "children" -> {
                requireNotNull(parent) { "children needs a parentId" }
                items(account, "Items")
                    .addQueryParameter("sortBy", "ParentIndexNumber,IndexNumber,SortName")
                    .addQueryParameter("sortOrder", "Ascending")
                    .page(start, limit)
            }
            "playlist" -> {
                // Entries keep the playlist's own order; the playlist is a path segment.
                requireNotNull(parent) { "playlist needs a parentId" }
                scoped = false
                items(account, "Playlists", parent, "Items").page(start, limit)
            }
            else -> throw IllegalArgumentException("Unknown section: $section")
        }.apply { if (parent != null && scoped) addQueryParameter("parentId", parent) }.build()
        val response = call(get(url), account)
        val total: Int?
        val items = if (section == "latest") {
            total = null
            parse(response, JSONArray::class.java)
        } else {
            val json = parse(response, JSONObject::class.java)
            total = (json.opt("TotalRecordCount") as? Number)?.toInt()
            json.optJSONArray("Items") ?: throw unexpected()
        }
        val titles = try {
            (0 until items.length()).map { items.getJSONObject(it) }.filter(::isVideo).map(::title)
        } catch (e: JSONException) {
            throw unexpected(e)
        }
        return if (section == "latest") {
            LibraryPage(titles.drop(start), items.length() >= start + limit && start + limit < MAX_PAGE)
        } else {
            LibraryPage(titles, if (total != null) start + items.length() < total else items.length() >= limit)
        }
    }

    /**
     * The primary image, or the parent's poster when the title has none ([Title.posterTag]), or
     * null when neither exists.
     */
    fun image(account: Account, title: Title): ByteArray? = when {
        title.imageTag != null -> image(account, title.id, title.imageTag)
        title.posterId != null && title.posterTag != null -> image(account, title.posterId, title.posterTag)
        else -> null
    }

    /** The primary image of item [id] with image [tag], or null when the server has none. */
    fun image(account: Account, id: String, tag: String): ByteArray? {
        val url = url("Items", itemId(id), "Images", "Primary").newBuilder()
            .addQueryParameter("tag", tag)
            .addQueryParameter("maxWidth", IMAGE_WIDTH.toString())
            .addQueryParameter("quality", "90")
            .build()
        val (code, body) = send(get(url), account, MAX_IMAGE_BYTES)
        return when {
            body != null -> body
            code == 404 -> null
            else -> throw failure(code, account)
        }
    }

    /**
     * The intro and credits of item [id], in start order. Servers older than Jellyfin 10.10 have
     * no media segments and return an empty list.
     */
    fun segments(account: Account, id: String): List<Segment> {
        val url = url("MediaSegments", itemId(id)).newBuilder()
            .addQueryParameter("includeSegmentTypes", "Intro")
            .addQueryParameter("includeSegmentTypes", "Outro")
            .build()
        val (code, body) = send(get(url), account, MAX_JSON_BYTES)
        if (body == null) {
            if (code == 404) return emptyList()
            throw failure(code, account)
        }
        val items = parse(body, JSONObject::class.java).optJSONArray("Items") ?: throw unexpected()
        return (0 until items.length()).mapNotNull { index ->
            val json = items.optJSONObject(index) ?: return@mapNotNull null
            val kind = when (json.string("Type")) {
                "Intro" -> Segment.Kind.INTRO
                "Outro" -> Segment.Kind.OUTRO
                else -> return@mapNotNull null
            }
            val start = (json.long("StartTicks") ?: return@mapNotNull null) / TICKS_PER_MS
            val end = (json.long("EndTicks") ?: return@mapNotNull null) / TICKS_PER_MS
            if (start < 0 || end <= start) null else Segment(kind, start, end)
        }.sortedBy { it.startMs }
    }

    /**
     * Films picked for this user from their watching, flattened from the server's categories.
     * Servers without recommendations return an empty list.
     */
    private fun suggested(account: Account, limit: Int): List<Title> {
        val url = url("Movies", "Recommendations").newBuilder()
            .addQueryParameter("userId", account.userId)
            .addQueryParameter("categoryLimit", "4")
            .addQueryParameter("itemLimit", limit.toString())
            .addQueryParameter("fields", "Overview")
            .build()
        val (code, body) = send(get(url), account, MAX_JSON_BYTES)
        if (body == null) {
            if (code == 404) return emptyList()
            throw failure(code, account)
        }
        val categories = parse(body, JSONArray::class.java)
        return try {
            (0 until categories.length())
                .flatMap { index ->
                    val list = categories.getJSONObject(index).optJSONArray("Items") ?: JSONArray()
                    (0 until list.length()).map { list.getJSONObject(it) }
                }
                .filter(::isVideo).map(::title).distinctBy { it.id }.take(limit)
        } catch (e: JSONException) {
            throw unexpected(e)
        }
    }

    /** Tagline, genres, cast and versions for the details page. */
    fun details(account: Account, id: String): TitleDetails {
        val json = single(account, id, "Taglines,Genres,People,MediaSources,RemoteTrailers") ?: return TitleDetails()
        fun facets(key: String) = json.optJSONArray(key)?.let { list ->
            (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { item ->
                val facetId = item.string("Id")?.takeIf { it.matches(ID) } ?: return@mapNotNull null
                val name = item.string("Name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                item to Facet(facetId, name)
            }
        }.orEmpty()
        val cast = facets("People")
            .filter { (item, _) -> item.string("Type") == null || item.string("Type") == "Actor" || item.string("Type") == "GuestStar" }
            .map { (item, person) -> CastMember(person, item.string("Role")?.trim().orEmpty()) }
            .distinctBy { it.person.id }
        return TitleDetails(
            tagline = json.optJSONArray("Taglines")?.let { (it.opt(0) as? String)?.trim() }.orEmpty(),
            genres = facets("GenreItems").map { it.second }.distinctBy { it.id },
            cast = cast,
            versions = json.optJSONArray("MediaSources")?.length() ?: 0,
            remoteTrailers = json.optJSONArray("RemoteTrailers")?.let { list ->
                ExternalTrailers.all((0 until list.length()).map { list.optJSONObject(it)?.string("Url") })
            }.orEmpty(),
        )
    }

    /** The trailers stored with item [id] on the server, playable like any title. */
    fun trailers(account: Account, id: String): List<Title> {
        val url = url("Items", itemId(id), "LocalTrailers").newBuilder()
            .addQueryParameter("userId", account.userId)
            .build()
        val (code, body) = send(get(url), account, MAX_JSON_BYTES)
        if (body == null) {
            if (code == 404) return emptyList()
            throw failure(code, account)
        }
        val list = parse(body, JSONArray::class.java)
        return try {
            (0 until list.length()).map { title(list.getJSONObject(it)) }
        } catch (e: JSONException) {
            throw unexpected(e)
        }
    }

    /**
     * The external SRT, WebVTT, ASS and SSA subtitles stored beside item [id]'s media source
     * [mediaSourceId], or, when null, beside the original file that playback streams (the source
     * whose id is the item's, else the first). Embedded, image and other subtitle formats are left
     * out, and so are the server's file paths and delivery URLs. An unknown source has none.
     */
    fun externalSubtitles(
        account: Account,
        id: String,
        mediaSourceId: String? = null,
        timeoutMs: Long? = null,
    ): List<ExternalSubtitle> {
        val wanted = mediaSourceId?.let(::itemId)
        val sources = single(account, id, "MediaSources", timeoutMs)?.optJSONArray("MediaSources") ?: return emptyList()
        val list = (0 until sources.length()).mapNotNull(sources::optJSONObject)
        fun JSONObject.isSource(other: String) = string("Id")?.replace("-", "").equals(other.replace("-", ""), ignoreCase = true)
        val source = if (wanted != null) {
            list.firstOrNull { it.isSource(wanted) }
        } else {
            list.firstOrNull { it.isSource(id) } ?: list.firstOrNull()
        } ?: return emptyList()
        val sourceId = source.string("Id")?.takeIf { it.matches(ID) } ?: return emptyList()
        val streams = source.optJSONArray("MediaStreams") ?: return emptyList()
        return (0 until streams.length()).mapNotNull(streams::optJSONObject)
            .mapNotNull { ExternalSubtitle.parse(sourceId, it) }
            .distinctBy { it.index }
    }

    /**
     * The text of [subtitle], an external subtitle of item [id], in its own format. Throws
     * [IOException] when it is gone, larger than [maxBytes], or takes longer than [timeoutMs].
     */
    fun subtitle(account: Account, id: String, subtitle: ExternalSubtitle, maxBytes: Long, timeoutMs: Long): ByteArray {
        require(subtitle.index in 0..ExternalSubtitle.MAX_INDEX) { "Invalid subtitle" }
        require(maxBytes in 1..MAX_SUBTITLE_BYTES) { "maxBytes must be 1..$MAX_SUBTITLE_BYTES" }
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        val url = url(
            "Videos", itemId(id), itemId(subtitle.mediaSourceId), "Subtitles", subtitle.index.toString(),
            "Stream.${subtitle.format.extension}",
        )
        val (code, body) = send(get(url), account, maxBytes, timeoutMs)
        return body ?: throw failure(code, account, error = { if (it == 404) "These subtitles are no longer available" else null })
    }

    /** Item [id] with the extra [fields], or null when the server doesn't list it. */
    private fun single(account: Account, id: String, fields: String, timeoutMs: Long? = null): JSONObject? {
        val url = url("Items").newBuilder()
            .addQueryParameter("userId", account.userId)
            .addQueryParameter("ids", itemId(id))
            .addQueryParameter("fields", fields)
            .build()
        val (code, body) = send(get(url), account, MAX_JSON_BYTES, timeoutMs)
        val items = parse(body ?: throw failure(code, account), JSONObject::class.java).optJSONArray("Items")
            ?: throw unexpected()
        return items.optJSONObject(0)
    }

    /** Asks the server how item [id] should be played for the device described by [body]. */
    fun playbackInfo(account: Account, id: String, body: JSONObject): JSONObject {
        val url = url("Items", itemId(id), "PlaybackInfo").newBuilder()
            .addQueryParameter("UserId", account.userId)
            .build()
        return parse(call(post(url, json(body)), account), JSONObject::class.java)
    }

    /**
     * The chapters of item [id] in time order, or an empty list when it has none. A chapter the
     * server extracted a still for carries its [ChapterImage].
     */
    fun chapters(account: Account, id: String): List<Chapter> {
        val chapters = single(account, id, "Chapters")?.optJSONArray("Chapters") ?: return emptyList()
        return (0 until chapters.length()).mapNotNull { index ->
            val json = chapters.optJSONObject(index) ?: return@mapNotNull null
            val start = (json.long("StartPositionTicks") ?: return@mapNotNull null) / TICKS_PER_MS
            // The image is addressed by the chapter's place in the server's list, before sorting.
            val image = json.string("ImageTag")?.takeIf { index < MAX_CHAPTERS && it.matches(IMAGE_TAG) }
                ?.let { ChapterImage(index, it) }
            if (start < 0) null else Chapter(json.string("Name")?.trim().orEmpty(), start, image)
        }.sortedBy { it.startMs }.distinctBy { it.startMs }
    }

    /** The still for a chapter of item [id], at most [PREVIEW_WIDTH] wide, or null when the server has none. */
    fun chapterImage(account: Account, id: String, image: ChapterImage): ByteArray? {
        require(image.index in 0 until MAX_CHAPTERS && image.tag.matches(IMAGE_TAG)) { "Invalid chapter image" }
        val url = url("Items", itemId(id), "Images", "Chapter", image.index.toString()).newBuilder()
            .addQueryParameter("tag", image.tag)
            .addQueryParameter("maxWidth", PREVIEW_WIDTH.toString())
            .addQueryParameter("quality", "80")
            .build()
        return preview(url, account)
    }

    /**
     * The trickplay stills of item [id] for its own media source (or its first, when the server
     * keys them differently), at the width nearest [PREVIEW_WIDTH]. Null when the server has none,
     * including servers older than Jellyfin 10.9.
     */
    fun trickplay(account: Account, id: String): Trickplay? {
        val sources = single(account, id, "Trickplay")?.optJSONObject("Trickplay") ?: return null
        val keys = sources.keys().asSequence().toList()
        val source = keys.firstOrNull { it.equals(id, ignoreCase = true) } ?: keys.firstOrNull() ?: return null
        if (!source.matches(ID)) return null
        val widths = sources.optJSONObject(source) ?: return null
        return widths.keys().asSequence().mapNotNull { widths.optJSONObject(it) }.mapNotNull { info ->
            val width = info.long("Width")?.toInt() ?: return@mapNotNull null
            val height = info.long("Height")?.toInt() ?: return@mapNotNull null
            val across = info.long("TileWidth")?.toInt() ?: return@mapNotNull null
            val down = info.long("TileHeight")?.toInt() ?: return@mapNotNull null
            val count = info.long("ThumbnailCount")?.toInt() ?: return@mapNotNull null
            val interval = info.long("Interval") ?: return@mapNotNull null
            val valid = width in 16..MAX_TRICKPLAY_EDGE && height in 9..MAX_TRICKPLAY_EDGE &&
                across in 1..MAX_TILE_GRID && down in 1..MAX_TILE_GRID &&
                width * across <= MAX_TILE_EDGE && height * down <= MAX_TILE_EDGE &&
                count in 1..MAX_TRICKPLAY_STILLS && interval in 100L..3_600_000L
            if (valid) Trickplay(source, width, height, across, down, count, interval) else null
        }.minByOrNull { kotlin.math.abs(it.width - PREVIEW_WIDTH) }
    }

    /** Tile [index] of [trickplay] for item [id], or null when the server doesn't have it. */
    fun trickplayTile(account: Account, id: String, trickplay: Trickplay, index: Int): ByteArray? {
        require(index in 0 until trickplay.tiles && trickplay.mediaSourceId.matches(ID)) { "Invalid trickplay tile" }
        val url = url("Videos", itemId(id), "Trickplay", trickplay.width.toString(), "$index.jpg").newBuilder()
            .addQueryParameter("mediaSourceId", trickplay.mediaSourceId)
            .build()
        return preview(url, account)
    }

    /** A preview image; a missing one is null, not an error. */
    private fun preview(url: HttpUrl, account: Account): ByteArray? {
        val (code, body) = send(get(url), account, MAX_PREVIEW_BYTES)
        return when {
            body != null -> body
            code == 404 -> null
            else -> throw failure(code, account)
        }
    }

    /** The episode after [episode] in its series, or null for the last one or a non-episode. */
    fun nextEpisode(account: Account, episode: Title): Title? {
        if (episode.type != "Episode") return null
        val series = episode.seriesId ?: return null
        val url = items(account, "Shows", itemId(series), "Episodes")
            .addQueryParameter("startItemId", itemId(episode.id))
            .addQueryParameter("limit", "2")
            .build()
        val items = parse(call(get(url), account), JSONObject::class.java).optJSONArray("Items") ?: throw unexpected()
        val titles = try {
            (0 until items.length()).map { title(items.getJSONObject(it)) }
        } catch (e: JSONException) {
            throw unexpected(e)
        }
        // The list starts at the current episode; anything else means the server ignored startItemId.
        if (titles.firstOrNull()?.id != episode.id) return null
        return titles.getOrNull(1)
    }

    fun favorite(account: Account, id: String, value: Boolean) =
        mark(account, "UserFavoriteItems", id, value)

    fun watched(account: Account, id: String, value: Boolean) =
        mark(account, "UserPlayedItems", id, value)

    private fun mark(account: Account, path: String, id: String, value: Boolean) {
        val url = url(path, itemId(id)).newBuilder().addQueryParameter("userId", account.userId).build()
        val request = Request.Builder().url(url).apply { if (value) post(EMPTY) else delete() }.build()
        call(request, account)
    }

    private fun items(account: Account, vararg path: String): HttpUrl.Builder =
        url(*path).newBuilder()
            .addQueryParameter("userId", account.userId)
            .addQueryParameter("fields", "Overview")
            .addQueryParameter("enableUserData", "true")
            .addQueryParameter("enableImageTypes", "Primary")
            .addQueryParameter("imageTypeLimit", "1")

    private fun library(
        account: Account,
        types: String,
        order: Pair<String, String>,
        filters: String,
    ): HttpUrl.Builder = items(account, "Items")
        .addQueryParameter("includeItemTypes", types)
        .addQueryParameter("recursive", "true")
        .addQueryParameter("sortBy", order.first)
        .addQueryParameter("sortOrder", order.second)
        .apply { if (filters.isNotEmpty()) addQueryParameter("filters", filters) }

    private fun HttpUrl.Builder.page(start: Int, limit: Int) =
        addQueryParameter("startIndex", start.toString()).addQueryParameter("limit", limit.toString())

    private fun url(vararg segments: String): HttpUrl =
        base.newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()

    private fun get(url: HttpUrl) = Request.Builder().url(url).get().build()

    private fun post(url: HttpUrl, body: RequestBody) = Request.Builder().url(url).post(body).build()

    private fun json(body: JSONObject) = body.toString().toRequestBody(JSON)

    /** Sends [request] and returns the body, or throws [IOException] with a displayable message. */
    private fun call(
        request: Request,
        account: Account?,
        maxBytes: Long = MAX_JSON_BYTES,
        error: (Int) -> String? = { null },
    ): ByteArray {
        val (code, body) = send(request, account, maxBytes)
        return body ?: throw failure(code, account, error)
    }

    private fun failure(code: Int, account: Account?, error: (Int) -> String? = { null }) =
        IOException(error(code) ?: when {
            code == 401 && account != null -> SESSION_EXPIRED
            code in 300..399 -> "The server redirected the request. Enter the server's final address."
            code == 401 || code == 403 -> "The server refused the request (HTTP $code)"
            code == 404 -> "This item is no longer available"
            code >= 500 -> "The server had a problem (HTTP $code). Try again later."
            else -> "The server rejected the request (HTTP $code)"
        })

    /**
     * Sends [request] with this device's identity and, after sign-in, the account's token.
     * Returns the status and, for a success, the body. Transport errors become [network] errors
     * so raw messages, which can contain URLs, never reach the UI. [timeoutMs] replaces the
     * whole-call timeout for this request.
     */
    private fun send(request: Request, account: Account?, maxBytes: Long, timeoutMs: Long? = null): Pair<Int, ByteArray?> {
        if (account != null) {
            // Never send a token to a server other than the one that issued it.
            require(account.server == server) { "Account belongs to another server" }
            require(account.token.matches(SAFE_VALUE)) { "Invalid session" }
            require(account.deviceId.matches(SAFE_VALUE)) { "Invalid device ID" }
            require(account.userId.matches(ID)) { "Invalid user ID" }
        }
        val signed = request.newBuilder()
            .header("Authorization", authorization(account?.deviceId ?: deviceId, account?.token))
            .build()
        val (code, body) = try {
            val call = http.newCall(signed)
            if (timeoutMs != null) call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            call.execute().use { response ->
                response.code to if (response.isSuccessful) read(response, maxBytes) else null
            }
        } catch (e: IOException) {
            throw network(e)
        }
        if (code in 200..299 && body == null) throw IOException("The server sent too much data")
        return code to body
    }

    /** The body, or null if it is larger than [maxBytes]. */
    private fun read(response: Response, maxBytes: Long): ByteArray? {
        val source = response.body?.source() ?: return ByteArray(0)
        val buffer = Buffer()
        while (buffer.size <= maxBytes) {
            if (source.read(buffer, 64 * 1024L) == -1L) return buffer.readByteArray()
        }
        return null
    }

    private fun authorization(device: String, token: String?): String {
        val token = if (token == null) "" else """, Token="$token""""
        return """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="$device", Version="$VERSION"$token"""
    }

    private fun account(json: JSONObject): Account {
        val user = json.optJSONObject("User") ?: throw unexpected()
        val userId = user.string("Id")
        val name = user.string("Name")
        val token = json.string("AccessToken")
        if (userId == null || !userId.matches(ID) || name == null || token == null || !token.matches(SAFE_VALUE)) {
            throw unexpected()
        }
        return Account(server, userId, name, token, deviceId)
    }

    private fun quickConnectError(code: Int) = when (code) {
        401, 403 -> "Quick Connect isn't enabled on this server"
        404 -> "This Quick Connect code has expired. Start again."
        else -> null
    }

    companion object {
        const val SESSION_EXPIRED = "Session expired"
        private const val VERSION = BuildConfig.VERSION_NAME
        private const val MAX_PAGE = 200
        private const val MAX_QUERY = 200
        private const val IMAGE_WIDTH = 720
        private const val MAX_JSON_BYTES = 8L * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 16L * 1024 * 1024
        private const val TICKS_PER_MS = 10_000L
        /** Preview stills on the timeline and in the chapter list. */
        const val PREVIEW_WIDTH = 320
        private const val MAX_PREVIEW_BYTES = 4L * 1024 * 1024
        private const val MAX_SUBTITLE_BYTES = 16L * 1024 * 1024
        private const val MAX_CHAPTERS = 500
        private const val MAX_TRICKPLAY_EDGE = 1920
        private const val MAX_TILE_GRID = 32
        private const val MAX_TILE_EDGE = 8192
        private const val MAX_TRICKPLAY_STILLS = 1_000_000
        private val IMAGE_TAG = Regex("[A-Za-z0-9]{1,128}")
        private val JSON = "application/json".toMediaType()
        private val EMPTY = ByteArray(0).toRequestBody(null)
        private val SAFE_VALUE = Regex("[A-Za-z0-9._~-]{1,512}")
        private val ID = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        private val http = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

        /**
         * Accepts HTTPS, or plain HTTP to 127.0.0.1 only (adb reverse and tests). Keeps the base
         * path, drops a trailing `/web/...` page pasted from a browser, and rejects credentials
         * and queries.
         */
        internal fun normalize(input: String): HttpUrl {
            val url = input.trim().toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Enter a server address starting with https://")
            require(url.isHttps || url.host == "127.0.0.1") { "Use an https:// server address" }
            require(url.username.isEmpty() && url.password.isEmpty()) { "Remove the username from the server address" }
            require(url.query == null) { "Remove the ?query from the server address" }
            val segments = url.encodedPathSegments.filter { it.isNotEmpty() }
                .let { path -> path.lastIndexOf("web").let { if (it < 0) path else path.take(it) } }
            return url.newBuilder().encodedPath("/").fragment(null).apply {
                segments.forEach { addEncodedPathSegment(it) }
            }.build()
        }

        private fun itemId(id: String): String {
            require(id.matches(ID)) { "Invalid item ID" }
            return id
        }

        private val NOT_VIDEO = setOf(
            "Audio", "AudioBook", "Book", "MusicAlbum", "MusicArtist", "MusicGenre", "Photo", "PhotoAlbum",
        )

        /** False for music, photos and books, which this client can't play. */
        private fun isVideo(json: JSONObject): Boolean =
            json.string("Type") !in NOT_VIDEO && json.string("MediaType") !in setOf("Audio", "Photo", "Book")

        private fun title(json: JSONObject): Title {
            val id = json.string("Id")?.takeIf { it.matches(ID) } ?: throw unexpected()
            val type = json.string("Type") ?: ""
            val user = json.optJSONObject("UserData")
            // Seasons and episodes without art fall back to the series poster, then any parent's.
            val seriesPoster = json.string("SeriesId")?.takeIf { it.matches(ID) }
                ?.let { series -> json.string("SeriesPrimaryImageTag")?.let { series to it } }
            val parentPoster = json.string("ParentPrimaryImageItemId")?.takeIf { it.matches(ID) }
                ?.let { parent -> json.string("ParentPrimaryImageTag")?.let { parent to it } }
            val poster = (seriesPoster ?: parentPoster)?.takeIf { it.first != id }
            return Title(
                id = id,
                name = json.string("Name") ?: "",
                type = type,
                overview = json.string("Overview") ?: "",
                imageTag = json.optJSONObject("ImageTags")?.string("Primary"),
                resumeMs = (user?.long("PlaybackPositionTicks") ?: 0L) / TICKS_PER_MS,
                durationMs = (json.long("RunTimeTicks") ?: 0L) / TICKS_PER_MS,
                played = user?.opt("Played") == true,
                favorite = user?.opt("IsFavorite") == true,
                subtitle = subtitle(json, type),
                posterId = poster?.first,
                posterTag = poster?.second,
                seriesId = json.string("SeriesId")?.takeIf { it.matches(ID) },
            )
        }

        private fun subtitle(json: JSONObject, type: String): String {
            val series = json.string("SeriesName")
            val year = json.long("ProductionYear")?.toString()
            return when (type) {
                "Episode" -> {
                    val season = json.long("ParentIndexNumber")
                    val episode = json.long("IndexNumber")
                    val number = when {
                        season != null && episode != null -> "S$season:E$episode"
                        episode != null -> "E$episode"
                        else -> null
                    }
                    listOfNotNull(series, number).joinToString(" · ")
                }
                "Season" -> series ?: ""
                "BoxSet" -> "Collection"
                "Playlist" -> "Playlist"
                else -> year ?: ""
            }
        }

        // Android's org.json turns JSON null into the string "null"; read types explicitly.
        private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotEmpty() }

        private fun JSONObject.long(key: String) = (opt(key) as? Number)?.toLong()

        private fun <T> parse(bytes: ByteArray, type: Class<T>): T = try {
            val text = bytes.toString(Charsets.UTF_8).trim()
            type.cast(if (type == JSONArray::class.java) JSONArray(text) else JSONObject(text))
        } catch (e: JSONException) {
            throw unexpected(e)
        }

        private fun unexpected(cause: Throwable? = null) =
            IOException("The server sent an unexpected response. Check that this is a Jellyfin server.", cause)

        private fun network(e: IOException): IOException = IOException(
            when (e) {
                is UnknownHostException -> "Can't find that server. Check the address."
                is SSLPeerUnverifiedException, is SSLHandshakeException -> "The server's certificate isn't trusted"
                is SSLException -> "A secure connection to the server failed"
                is SocketTimeoutException, is InterruptedIOException -> "The server took too long to respond"
                is ConnectException, is NoRouteToHostException -> "Can't reach the server. Check that it's running."
                else -> "The connection to the server failed"
            },
            e,
        )
    }
}
