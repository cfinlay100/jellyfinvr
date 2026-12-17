package dev.jellyfinvr

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Floating library surface. Construct and call its public methods on the main thread. */
class LibraryPanel(
    private val context: Context,
    private val account: Account,
    private val onPlay: (Title, Boolean) -> Unit,
    private val onAccounts: () -> Unit,
    private val onExpired: () -> Unit = onAccounts,
    private val musicPlayer: (Context, MusicClient) -> MusicPlayback = ::Media3MusicPlayer,
) {
  private val midnight = DeckStyle.INK
  private val surface = DeckStyle.PANEL
  private val raised = DeckStyle.SURFACE
  private val aqua = DeckStyle.CYAN
  private val ink = DeckStyle.TEXT
  private val muted = DeckStyle.MUTED
  private val warning = DeckStyle.WARNING
  private val main = Handler(Looper.getMainLooper())
  private val client = JellyfinClient(account.server, account.deviceId)
  /** Null when the account can't be used for music; Music then stays hidden. */
  private val music = runCatching { MusicClient(account) }.getOrNull()
  /** Created on the first song and kept while the library is open, so music plays on while browsing. */
  private var player: MusicPlayback? = null
  /** The songs of the open album. */
  private var tracks = emptyList<MusicTrack>()
  private val requests: ExecutorService = Executors.newFixedThreadPool(2)
  private val posters = ThreadPoolExecutor(
      3, 3, 15, TimeUnit.SECONDS, ArrayBlockingQueue(48),
      ThreadPoolExecutor.DiscardPolicy(),
  )
  private val images = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
  }
  @Volatile private var closed = false
  private var recovering = false
  private var generation = 0
  private val pending = mutableListOf<Future<*>>()
  private var imageGeneration = 0
  private var loading = false
  private var items = emptyList<Title>()
  private var selected: Title? = null
  private var detailVersion = 0
  private var mutationBusy = false
  private var detailMessage = ""
  /** A favourite or watched change was saved; the current view reloads when details close. */
  private var stale = false
  /** Details already fetched this session, by title id, with the title's trailers. */
  private val detailsCache = mutableMapOf<String, Pair<TitleDetails, List<Title>>>()
  /** Trailer links no app could open this session, so they aren't offered again. */
  private val unopenableLinks = mutableSetOf<String>()
  private data class Location(
      val section: String,
      val heading: String,
      val parentId: String? = null,
      val query: String = "",
      val sort: String = LibrarySort.NAME,
      val filter: String = LibraryFilter.ALL,
      var page: Int = 0,
      var scroll: Int = 0,
  )
  /** One row of the home view. */
  private inner class Shelf(val section: String, val title: String) {
    var items = emptyList<Title>()
    var state = SHELF_LOADING
    val view = column()
  }
  private val shelves = listOf(
      Shelf("resume", "Continue watching"),
      Shelf("next", "Next up"),
      Shelf("latest", "Recently added"),
      Shelf("suggested", "Suggested for you"),
  )
  /** The shelves whose state decides the home messages; suggestions are a bonus that may be absent. */
  private val coreShelves get() = shelves.filter { it.section != "suggested" }
  private var location = Location("home", "Home")
  private val history = ArrayDeque<Location>()
  private val remembered = mutableMapOf<String, Location>()
  private val navButtons = mutableMapOf<String, Button>()
  private val root: LinearLayout = object : LinearLayout(context) {
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
      if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) focus.hide()
      return super.dispatchTouchEvent(event)
    }
  }
  val view: View get() = root
  private val focus = PanelFocus(root) { preferredFocus() }
  /** The card that opened the details, focused again when they close. */
  private var returnTo: String? = null
  private val body = FrameLayout(context)
  private val browse = LinearLayout(context)
  private val heading = label("", 29, ink, true)
  private val subtitle = label("", 15, muted)
  private val back = button("‹  Back") { goBack() }
  private val search = EditText(context)
  private val searchRow = LinearLayout(context)
  private val controls = HorizontalScrollView(context)
  private val chips = LinearLayout(context)
  private val message = label("", 17, muted)
  private val progress = ProgressBar(context)
  private val scroll = ScrollView(context)
  private val grid = LinearLayout(context)
  private val empty = LinearLayout(context)
  private val emptyTitle = label("", 25, ink, true)
  private val emptyText = label("", 18, muted)
  private val retry = button("Try again") { load() }
  private val emptyAction = button("Browse movies", true) { navigate("movies", "Movies") }
  private val pager = LinearLayout(context)
  private val previous = button("‹  Previous") { changePage(-1) }
  private val next = button("Next  ›") { changePage(1) }
  private val pageLabel = label("Page 1", 17, muted)
  private var detail: View? = null
  private val musicBar = LinearLayout(context)
  private val musicTitle = label("", 18, ink, true)
  private val musicDetail = label("", 14, muted)
  private val musicPrevious = button("‹‹  Previous") { player?.previous() }
  private val musicToggle = button("Pause", true) { player?.toggle() }
  private val musicNext = button("Next  ››") { player?.next() }
  private val musicQuieter = button("Vol −") { player?.let { it.setVolume(it.state.volume - VOLUME_STEP) } }
  private val musicLevel = label("", 15, muted)
  private val musicLouder = button("Vol +") { player?.let { it.setVolume(it.state.volume + VOLUME_STEP) } }
  private val musicStop = button("Stop") { player?.release() }

  init {
    root.orientation = LinearLayout.HORIZONTAL
    root.layoutParams = ViewGroup.LayoutParams(dp(1200), dp(720))
    root.background = shape(midnight, 24)
    root.clipToOutline = true
    buildRail()
    root.addView(body, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
    buildBrowse()
    load()
    checkMusic()
  }

  /** Shows Music in the rail when the server has a music library. Not cancelled by reloads. */
  private fun checkMusic() {
    val source = music ?: return
    try {
      requests.submit {
        val found = try { source.hasMusic() } catch (_: Exception) { false }
        if (found) post { navButtons["music"]?.visibility = View.VISIBLE }
      }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
    }
  }

  /** Pauses the music, such as when the app loses focus or a video starts. */
  fun pauseMusic() {
    player?.pause()
  }

  fun refresh() {
    if (closed || mutationBusy) return
    location.scroll = scroll.scrollY
    hideDetails()
    load()
  }

  /**
   * Moves or activates the controller highlight for a D-pad key code. Returns false when the key
   * was not used, such as left or right while the search field takes typing.
   */
  fun navigate(keyCode: Int): Boolean = !closed && focus.navigate(keyCode)

  /** Hides the controller highlight until the next stick input. */
  fun hideFocus() = focus.hide()

  /** Shows the controller highlight as soon as the library offers a target. */
  fun revealFocus() = focus.reveal()

  /** The view under the controller highlight, or null when it is hidden. */
  internal val focusedView: View? get() = focus.focused

  private fun preferredFocus(): List<View> {
    detail?.let { panel ->
      return listOfNotNull(panel.findViewWithTag("detail:primary"), panel.findViewWithTag("detail:back"))
    }
    val chosen = navButtons[history.firstOrNull()?.section ?: location.section]
    val opener = returnTo?.let { root.findViewWithTag<View>(it) }
    if (loading) return listOfNotNull(opener)
    val content = if (empty.visibility == View.VISIBLE) listOf(retry, emptyAction) else firstTiles(grid)
    return listOfNotNull(opener) + content + listOfNotNull(chosen)
  }

  /** Clickable views of [group] in layout order: shelf and grid tiles first. */
  private fun firstTiles(group: ViewGroup): List<View> {
    val found = mutableListOf<View>()
    fun visit(view: View) {
      if (view.visibility != View.VISIBLE) return
      if (view.isClickable && view.tag?.toString()?.startsWith("title:") == true) found += view
      if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
    }
    visit(group)
    return found
  }

  fun close() {
    if (closed) return
    closed = true
    generation++
    imageGeneration++
    cancelRequests()
    requests.shutdownNow()
    posters.shutdownNow()
    main.removeCallbacksAndMessages(null)
    player?.onChange = null
    player?.release()
    player = null
    synchronized(images) { images.evictAll() }
    clearImages(root)
    focus.dispose()
    root.removeAllViews()
  }

  private fun railIcon(section: String) = when (section) {
    "home" -> R.drawable.rail_home
    "resume" -> R.drawable.rail_resume
    "next" -> R.drawable.rail_next
    "latest" -> R.drawable.rail_latest
    "movies" -> R.drawable.rail_movies
    "series" -> R.drawable.rail_series
    "collections" -> R.drawable.rail_collections
    "playlists" -> R.drawable.rail_playlists
    "music" -> R.drawable.rail_music
    "favorites" -> R.drawable.rail_favorites
    "search" -> R.drawable.rail_search
    else -> 0
  }

  private fun buildRail() {
    val rail = column().apply {
      background = shape(surface, 0)
      setPadding(dp(18), dp(22), dp(18), dp(18))
    }
    root.addView(rail, LinearLayout.LayoutParams(dp(236), ViewGroup.LayoutParams.MATCH_PARENT))
    rail.addView(row().apply {
      addView(ImageView(context).apply {
        setImageResource(R.drawable.launcher_visor)
        scaleX = 1.5f
        scaleY = 1.5f
      }, linear(54, 54))
      addView(label("Finema", 24, ink, true), linear(-2, -2).apply { leftMargin = dp(8) })
    })
    rail.addView(space(8))
    val navScroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
    val nav = column()
    navScroll.addView(nav, ViewGroup.LayoutParams(-1, -2))
    rail.addView(navScroll, LinearLayout.LayoutParams(-1, 0, 1f))
    SECTIONS.forEach { (section, title) ->
      val item = button(title) { navigate(section, title) }.apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        textSize = 16f
        setPadding(dp(10), 0, dp(4), 0)
        setCompoundDrawablesRelativeWithIntrinsicBounds(railIcon(section), 0, 0, 0)
        compoundDrawablePadding = dp(11)
      }
      navButtons[section] = item
      item.tag = "nav:$section"
      if (section == "music") item.visibility = View.GONE
      nav.addView(item, linear(-1, 42).apply { bottomMargin = dp(5) })
    }
    rail.addView(button("${account.name}  ·  Accounts", false) {
      if (!closed) onAccounts()
    }.apply { textSize = 14f; tag = "rail:accounts" }, linear(-1, 44).apply { topMargin = dp(8) })
  }

  private fun buildBrowse() {
    browse.orientation = LinearLayout.VERTICAL
    browse.setPadding(dp(28), dp(20), dp(28), dp(16))
    body.addView(browse, FrameLayout.LayoutParams(-1, -1))
    val header = row()
    val titles = column()
    titles.addView(heading)
    titles.addView(subtitle, linear(-1, 28))
    header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
    header.addView(back.apply { tag = "header:back" }, linear(108, 48))
    header.addView(button("Refresh") { refresh() }.apply { tag = "header:refresh" }, linear(112, 48).apply {
      leftMargin = dp(12)
    })
    browse.addView(header, linear(-1, 76))
    searchRow.gravity = Gravity.CENTER_VERTICAL
    search.hint = "Search films, series, episodes…"
    search.setTextColor(ink)
    search.setHintTextColor(muted)
    search.textSize = 20f
    search.isSingleLine = true
    search.imeOptions = EditorInfo.IME_ACTION_SEARCH
    search.inputType = android.text.InputType.TYPE_CLASS_TEXT
    search.background = shape(surface, 12, DeckStyle.TRACK)
    search.setPadding(dp(16), 0, dp(16), 0)
    search.setOnEditorActionListener { _, action, event ->
      if (action == EditorInfo.IME_ACTION_SEARCH ||
          (event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
              event.action == android.view.KeyEvent.ACTION_UP)) {
        submitSearch()
        true
      } else false
    }
    searchRow.addView(search, LinearLayout.LayoutParams(0, dp(52), 1f))
    search.tag = "search:field"
    searchRow.addView(button("Search", true) { submitSearch() }.apply { tag = "search:go" }, linear(120, 52).apply {
      leftMargin = dp(12)
    })
    browse.addView(searchRow, linear(-1, 64))
    controls.isHorizontalScrollBarEnabled = false
    chips.orientation = LinearLayout.HORIZONTAL
    chips.gravity = Gravity.CENTER_VERTICAL
    controls.addView(chips, ViewGroup.LayoutParams(-2, -1))
    browse.addView(controls, linear(-1, 52))
    val status = row()
    status.addView(message, LinearLayout.LayoutParams(0, dp(34), 1f))
    status.addView(progress, linear(24, 24))
    browse.addView(status, linear(-1, 40))
    val stage = FrameLayout(context)
    browse.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
    scroll.isFillViewport = true
    scroll.clipToPadding = false
    scroll.setPadding(0, 0, dp(4), dp(8))
    grid.orientation = LinearLayout.VERTICAL
    scroll.addView(grid, ViewGroup.LayoutParams(-1, -2))
    stage.addView(scroll, FrameLayout.LayoutParams(-1, -1))
    empty.orientation = LinearLayout.VERTICAL
    empty.gravity = Gravity.CENTER
    empty.addView(emptyTitle)
    empty.addView(emptyText, linear(-2, -2).apply { topMargin = dp(14) })
    empty.addView(retry, linear(176, 52).apply { topMargin = dp(26) })
    empty.addView(emptyAction, linear(196, 52).apply { topMargin = dp(12) })
    emptyText.gravity = Gravity.CENTER
    stage.addView(empty, FrameLayout.LayoutParams(-1, -1))
    buildMusicBar()
    pager.orientation = LinearLayout.HORIZONTAL
    pager.gravity = Gravity.CENTER_VERTICAL
    pager.addView(previous, linear(146, 48))
    pager.addView(pageLabel.apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, dp(48), 1f))
    pager.addView(next, linear(146, 48))
    browse.addView(pager, linear(-1, 56).apply { topMargin = dp(8) })
  }

  /** Now playing, with the music controls. Shown while songs are queued, on every library screen. */
  private fun buildMusicBar() {
    musicBar.orientation = LinearLayout.HORIZONTAL
    musicBar.gravity = Gravity.CENTER_VERTICAL
    musicBar.background = shape(surface, 14)
    musicBar.setPadding(dp(16), dp(8), dp(10), dp(8))
    musicBar.visibility = View.GONE
    val text = column()
    listOf(musicTitle, musicDetail).forEach {
      it.maxLines = 1
      it.ellipsize = TextUtils.TruncateAt.END
      text.addView(it, linear(-1, -2))
    }
    musicDetail.setPadding(0, dp(4), 0, 0)
    musicBar.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
    musicLevel.gravity = Gravity.CENTER
    listOf(
        musicPrevious to 118, musicToggle to 96, musicNext to 104,
        musicQuieter to 72, musicLevel to 64, musicLouder to 72, musicStop to 72,
    ).forEach { (view, width) ->
      musicBar.addView(view, linear(width, 48).apply { leftMargin = dp(8) })
    }
    musicPrevious.tag = "music:previous"
    musicToggle.tag = "music:toggle"
    musicNext.tag = "music:next"
    musicQuieter.tag = "music:quieter"
    musicLouder.tag = "music:louder"
    musicStop.tag = "music:stop"
    browse.addView(musicBar, linear(-1, 66).apply { topMargin = dp(8) })
  }

  private fun renderMusicBar() {
    val state = player?.state ?: MusicState()
    val track = state.current
    musicBar.visibility = if (track == null) View.GONE else View.VISIBLE
    if (track == null) return
    musicTitle.text = track.name.ifBlank { "Untitled" }
    musicDetail.text = when {
      state.error != null -> state.error
      state.ended -> "End of album"
      else -> listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString("  ·  ")
    }
    musicDetail.setTextColor(if (state.error != null) warning else muted)
    musicToggle.text = if (state.playing) "Pause" else "Play"
    musicPrevious.isEnabled = state.hasPrevious
    musicNext.isEnabled = state.hasNext
    musicQuieter.isEnabled = state.volume > 0
    musicLouder.isEnabled = state.volume < Volume.MAX
    musicLevel.text = Volume.label(state.volume)
  }

  private fun playTrack(index: Int) {
    if (closed || index !in tracks.indices) return
    val source = music ?: return
    val playback = player ?: musicPlayer(context, source).also { created ->
      player = created
      created.onChange = { if (!closed) musicChanged() }
    }
    playback.play(tracks, index)
  }

  private var playingId: String? = null

  /** Updates the bar, and the open album's list when the current song changes. */
  private fun musicChanged() {
    renderMusicBar()
    val now = player?.state?.current?.id
    if (now != playingId) {
      playingId = now
      if (location.section == "album" && !loading && tracks.isNotEmpty()) renderTracks()
    }
  }

  private fun loadAlbum(ticket: Int) {
    val source = music
    val albumId = location.parentId
    tracks = emptyList()
    if (source == null || albumId == null) {
      loading = false
      progress.visibility = View.GONE
      showEmpty("Couldn’t open this album", "Return to Music and choose another album.", false)
      return
    }
    submit {
      try {
        val result = source.tracks(albumId)
        post {
          if (ticket != generation) return@post
          loading = false
          progress.visibility = View.GONE
          tracks = result
          renderTracks()
          val total = result.sumOf { it.durationMs }
          message.text = if (result.isEmpty()) "No songs" else
            listOf("${result.size} ${if (result.size == 1) "song" else "songs"}", duration(total))
                .filter { it.isNotBlank() }.joinToString("  ·  ") + "  ·  Choose a song to play the album from there"
          if (result.isEmpty()) showEmpty("No songs here", "This album has nothing this app can play.", false)
        }
      } catch (error: Exception) {
        post {
          if (ticket != generation) return@post
          loading = false
          progress.visibility = View.GONE
          if (!sessionExpired(error)) {
            message.text = "Album unavailable"
            showEmpty("Couldn’t load this album", "Check your server connection and try again.", true)
          }
        }
      }
    }
  }

  /** The open album's songs as rows; the playing one is marked. */
  private fun renderTracks() {
    grid.removeAllViews()
    val playing = player?.state?.current?.id
    val discs = tracks.mapNotNull { it.disc }.distinct().size > 1
    tracks.forEachIndexed { index, track ->
      val current = track.id == playing
      val line = row().apply {
        background = interactive(if (current) DeckStyle.SELECTED else surface)
        setPadding(dp(16), 0, dp(18), 0)
        isFocusable = true
        isClickable = true
        tag = "title:${track.id}"
        contentDescription = "Play ${track.name}${if (current) ", now playing" else ""}"
        setOnClickListener { playTrack(index) }
      }
      val number = when {
        current -> "▶"
        track.number == null -> "${index + 1}"
        discs && track.disc != null -> "${track.disc}.${track.number}"
        else -> "${track.number}"
      }
      line.addView(label(number, 16, if (current) aqua else muted, true), linear(52, -2))
      val text = column()
      text.addView(label(track.name.ifBlank { "Untitled" }, 18, if (current) aqua else ink, true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
      })
      if (track.artist.isNotBlank()) text.addView(label(track.artist, 14, muted).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(4), 0, 0)
      })
      line.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
      line.addView(label(if (track.durationMs > 0) position(track.durationMs) else "", 15, muted), linear(-2, -2))
      grid.addView(line, linear(-1, 60).apply { bottomMargin = dp(6) })
    }
    scroll.post { if (!closed) scroll.scrollTo(0, location.scroll) }
  }

  private fun navigate(section: String, title: String) {
    if (closed || mutationBusy) return
    location.scroll = scroll.scrollY
    val top = history.firstOrNull() ?: location
    remembered[top.section] = top.copy()
    history.clear()
    hideKeyboard()
    hideDetails()
    returnTo = null
    location = remembered[section]?.copy() ?: Location(section, title)
    search.setText(location.query)
    load()
  }

  private fun submitSearch() {
    if (closed || mutationBusy) return
    hideKeyboard()
    location = Location("search", "Search library", query = search.text.toString().trim())
    history.clear()
    hideDetails()
    load()
  }

  private fun choose(sort: String = location.sort, filter: String = location.filter) {
    if (closed || mutationBusy || (sort == location.sort && filter == location.filter)) return
    location = location.copy(sort = sort, filter = filter, page = 0, scroll = 0)
    load()
  }

  private fun changePage(delta: Int) {
    if (loading || closed || mutationBusy) return
    location.page = (location.page + delta).coerceAtLeast(0)
    location.scroll = 0
    load()
  }

  fun goBack() {
    if (closed || mutationBusy) return
    if (search.hasFocus()) {
      hideKeyboard()
      return
    }
    if (selected != null) closeDetails()
    else if (history.isNotEmpty()) {
      location = history.removeLast()
      load()
    } else if (location.section != "home") navigate("home", "Home")
  }

  private fun openChildren(title: Title) {
    if (closed || mutationBusy) return
    location.scroll = scroll.scrollY
    history.addLast(location.copy())
    val section = when {
      title.type.equals("Playlist", true) -> "playlist"
      title.type == MUSIC_ALBUM -> "album"
      else -> "children"
    }
    location = Location(section, title.name, title.id)
    returnTo = null
    stale = false
    hideDetails()
    load()
  }

  /** Lists the films and series of a genre or person, with Back returning to the details' view. */
  private fun openFacet(section: String, facet: Facet) {
    if (closed || mutationBusy) return
    location.scroll = scroll.scrollY
    history.addLast(location.copy())
    location = Location(section, facet.name, facet.id)
    returnTo = null
    stale = false
    hideDetails()
    load()
  }

  private fun updateHeader() {
    heading.text = location.heading
    subtitle.text = when {
      history.isNotEmpty() -> "${history.first().heading}  /  ${location.heading}"
      location.section == "search" -> "Find your next great watch"
      else -> "${account.name}’s library"
    }
    back.visibility = if (history.isNotEmpty()) View.VISIBLE else View.GONE
    searchRow.visibility = if (location.section == "search") View.VISIBLE else View.GONE
    pager.visibility = if (location.section == "home" || location.section == "album") View.GONE else View.VISIBLE
    renderControls()
    val active = history.firstOrNull()?.section ?: location.section
    navButtons.forEach { (section, button) ->
      val chosen = section == active
      button.background = interactive(if (chosen) DeckStyle.SELECTED else Color.TRANSPARENT)
      button.setTextColor(if (chosen) aqua else muted)
      button.compoundDrawableTintList = button.textColors
      button.isSelected = chosen
    }
  }

  /** Sort and filter chips for the sections that offer them. */
  private fun renderControls() {
    chips.removeAllViews()
    val sortable = LibrarySections.sortable(location.section)
    val filters = LibrarySections.filters(location.section)
    controls.visibility = if (sortable || filters.isNotEmpty()) View.VISIBLE else View.GONE
    fun group(name: String, choices: List<Pair<String, String>>, current: String, pick: (String) -> Unit) {
      if (chips.childCount > 0) chips.addView(View(context), linear(18, 1))
      chips.addView(label(name.uppercase(), 11, muted, true).apply { letterSpacing = .12f },
          linear(-2, -2).apply { rightMargin = dp(8) })
      choices.forEach { (key, text) ->
        val on = key == current
        chips.addView(button(text, on) { pick(key) }.apply {
          tag = "chip:$name:$key"
          textSize = 14f
          isSelected = on
          contentDescription = "$name: $text${if (on) ", selected" else ""}"
          setPadding(dp(14), 0, dp(14), 0)
        }, LinearLayout.LayoutParams(-2, dp(40)).apply { rightMargin = dp(6) })
      }
    }
    if (sortable) group("Sort", LibrarySort.choices, location.sort) { choose(sort = it) }
    if (filters.isNotEmpty()) group("Show", filters, location.filter) { choose(filter = it) }
  }

  private fun cancelRequests() {
    pending.forEach { it.cancel(true) }
    pending.clear()
  }

  private fun submit(task: () -> Unit) {
    if (closed) return
    try {
      pending += requests.submit(task)
    } catch (_: java.util.concurrent.RejectedExecutionException) {
    }
    pending.removeAll { it.isDone }
  }

  private fun load() {
    if (closed || recovering) return
    val ticket = ++generation
    imageGeneration++
    posters.queue.clear()
    cancelRequests()
    stale = false
    loading = true
    items = emptyList()
    grid.removeAllViews()
    empty.visibility = View.GONE
    progress.visibility = View.VISIBLE
    message.text = "Loading your library…"
    previous.isEnabled = false
    next.isEnabled = false
    pageLabel.text = "Page ${location.page + 1}"
    updateHeader()
    if (location.section == "home") {
      loadHome(ticket)
      return
    }
    if (location.section == "album") {
      loadAlbum(ticket)
      return
    }
    if (location.section == "search" && location.query.isBlank()) {
      loading = false
      progress.visibility = View.GONE
      showEmpty("Something in mind?", "Search your library by title.", false)
      message.text = "Search Jellyfin"
      return
    }
    val requested = location.copy()
    submit {
      try {
        val result = if (requested.section == "music") {
          requireNotNull(music).albums(requested.page * PAGE_SIZE, PAGE_SIZE)
        } else client.page(account, requested.section, requested.parentId,
            requested.query, requested.page * PAGE_SIZE, PAGE_SIZE, requested.sort, requested.filter)
        post {
          if (ticket != generation) return@post
          loading = false
          progress.visibility = View.GONE
          tracks = emptyList()
          items = result.items
          renderGrid()
          showGridStatus(requested, result.more)
        }
      } catch (error: Exception) {
        post {
          if (ticket != generation) return@post
          loading = false
          progress.visibility = View.GONE
          if (!sessionExpired(error)) {
            message.text = "Library unavailable"
            showEmpty("Couldn’t load your library", "Check your server connection and try again.", true)
            previous.isEnabled = requested.page > 0
          }
        }
      }
    }
  }

  private fun showGridStatus(requested: Location, more: Boolean) {
    val first = requested.page * PAGE_SIZE
    message.text = if (items.isEmpty()) "No titles on this page" else
      "${first + 1}–${first + items.size}  ·  ${if (requested.section == "search") "Search results" else "Your collection"}"
    empty.visibility = View.GONE
    if (items.isEmpty()) {
      val filtered = requested.filter != LibraryFilter.ALL
      showEmpty(
          when {
            requested.page > 0 -> "You’ve reached the end"
            filtered -> "No matches"
            else -> "Nothing here yet"
          },
          when {
            requested.page > 0 -> "Use Previous to return to your collection."
            requested.section == "search" -> "Try a different title or a shorter search."
            filtered -> "Nothing matches this filter. Choose All to see everything."
            requested.section == "playlist" || requested.section == "children" ->
              "There’s nothing here this app can play."
            else -> "Choose another collection, or refresh after adding titles."
          }, false)
    }
    previous.isEnabled = requested.page > 0
    next.isEnabled = more
  }

  private fun loadHome(ticket: Int) {
    message.text = "Picking up where you left off…"
    grid.removeAllViews()
    shelves.forEach { shelf ->
      (shelf.view.parent as? ViewGroup)?.removeView(shelf.view)
      grid.addView(shelf.view, LinearLayout.LayoutParams(-1, -2))
      fetchShelf(shelf, ticket)
    }
    scroll.post { if (!closed) scroll.scrollTo(0, location.scroll) }
  }

  private fun fetchShelf(shelf: Shelf, ticket: Int) {
    shelf.state = SHELF_LOADING
    shelf.items = emptyList()
    renderShelf(shelf)
    homeStatus()
    submit {
      try {
        val result = client.page(account, shelf.section, start = 0, limit = SHELF_SIZE)
        post {
          if (ticket != generation) return@post
          shelf.items = result.items
          shelf.state = SHELF_READY
          renderShelf(shelf)
          homeStatus()
        }
      } catch (error: Exception) {
        post {
          if (ticket != generation || sessionExpired(error)) return@post
          shelf.state = if (shelf.section == "suggested") SHELF_READY else SHELF_FAILED
          renderShelf(shelf)
          homeStatus()
        }
      }
    }
  }

  private fun homeStatus() {
    if (location.section != "home") return
    val busy = shelves.any { it.state == SHELF_LOADING }
    loading = busy
    progress.visibility = if (busy) View.VISIBLE else View.GONE
    empty.visibility = View.GONE
    if (busy) return
    when {
      coreShelves.all { it.state == SHELF_FAILED } -> {
        message.text = "Library unavailable"
        showEmpty("Couldn’t load your library", "Check your server connection and try again.", true)
      }
      coreShelves.all { it.state == SHELF_READY && it.items.isEmpty() } -> {
        message.text = "Nothing in progress yet"
        showEmpty("Your library is ready", "Nothing is in progress or newly added. Browse your movies to start watching.",
            false, action = true)
      }
      else -> message.text = "Hold grip to move · Stick to browse · A or X to select"
    }
  }

  private fun renderShelf(shelf: Shelf) {
    val container = shelf.view
    clearImages(container)
    container.removeAllViews()
    if (shelf.state == SHELF_READY && shelf.items.isEmpty()) {
      container.visibility = View.GONE
      return
    }
    container.visibility = View.VISIBLE
    val top = row()
    top.addView(label(shelf.title, 21, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
    if (SECTIONS.any { it.first == shelf.section }) top.addView(button("See all  ›") {
      navigate(shelf.section, SECTIONS.first { it.first == shelf.section }.second)
    }.apply { textSize = 16f; setTextColor(aqua); background = interactive(Color.TRANSPARENT); tag = "more:${shelf.section}" }, linear(112, 40))
    container.addView(top, linear(-1, 44))
    when (shelf.state) {
      SHELF_LOADING -> container.addView(label("Loading ${shelf.title.lowercase()}…", 16, muted).apply {
        gravity = Gravity.CENTER_VERTICAL
      }, linear(-1, 72))
      SHELF_FAILED -> {
        val line = row()
        line.addView(label("Couldn’t load ${shelf.title.lowercase()}.", 16, warning), LinearLayout.LayoutParams(0, -2, 1f))
        line.addView(button("Try again") { if (!mutationBusy) fetchShelf(shelf, generation) }.apply {
          tag = "retry:${shelf.section}"
        }, linear(132, 44))
        container.addView(line, linear(-1, 72))
      }
      else -> {
        val strip = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false }
        val cards = row().apply { gravity = Gravity.TOP }
        strip.addView(cards, ViewGroup.LayoutParams(-2, -2))
        val playable = shelf.section == "resume" || shelf.section == "next"
        val height = if (playable) 164 else SHELF_ART + 84
        shelf.items.forEachIndexed { index, title ->
          val view = if (playable) watchCard(title) else card(title, SHELF_ART, 0)
          cards.addView(view, linear(if (playable) 447 else SHELF_WIDTH, height).apply {
            if (index > 0) leftMargin = dp(14)
          })
        }
        container.addView(strip, linear(-1, height))
      }
    }
    container.addView(space(18))
  }

  /** The whole watch card is one target for both pointing and stick navigation. */
  private fun watchCard(title: Title): View {
    val resume = title.resumeMs > 0
    val container = CONTAINERS.any { title.type.equals(it, true) }
    val action = if (container) "Browse" else if (resume) "Resume" else "Play"
    val card = row().apply {
      background = interactive(surface)
      setPadding(dp(4), dp(4), dp(18), dp(4))
      isFocusable = true
      tag = "title:${title.id}"
      contentDescription = "$action ${title.name}"
      setOnClickListener {
        if (!mutationBusy) {
          if (container) openChildren(title) else onPlay(title, resume)
        }
      }
    }
    val (art, image, placeholder) = artwork(title, 10, compact = true)
    card.addView(art, linear(104, 156))
    loadPoster(image, placeholder, title, wide = false)
    card.gravity = Gravity.CENTER_VERTICAL
    val info = column()
    card.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(18) })
    info.addView(label(title.name, 22, ink, true).apply {
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
    }, linear(-1, 32))
    info.addView(label(title.subtitle.ifBlank { typeName(title) }, 16, muted).apply {
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
    }, linear(-1, 25))
    if (resume && title.durationMs > 0) {
      val progress = row().apply { setBackgroundColor(raised) }
      val fraction = (title.resumeMs.toDouble() / title.durationMs).coerceIn(.01, 1.0).toFloat()
      progress.weightSum = 1f
      progress.addView(View(context).apply { setBackgroundColor(aqua) }, LinearLayout.LayoutParams(0, -1, fraction))
      info.addView(progress, linear(-1, 4).apply { topMargin = dp(4) })
    }
    val actions = row()
    info.addView(actions, linear(-1, 52).apply { topMargin = dp(12) })
    actions.addView(label(action, 16, midnight, true).apply {
      gravity = Gravity.CENTER
      background = shape(aqua, 25)
    }, linear(118, 46))
    val remaining = title.durationMs - title.resumeMs
    val caption = when {
      resume && remaining > 0 -> duration(remaining) + " left"
      resume -> position(title.resumeMs)
      else -> duration(title.durationMs)
    }
    actions.addView(label(caption, 15, muted).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
    return card
  }

  private fun showEmpty(title: String, description: String, canRetry: Boolean, action: Boolean = false) {
    emptyTitle.text = title
    emptyText.text = description
    retry.visibility = if (canRetry) View.VISIBLE else View.GONE
    emptyAction.visibility = if (action) View.VISIBLE else View.GONE
    empty.visibility = View.VISIBLE
  }

  /** Episodes of one season read best as wide stills; everything else as posters. */
  private fun wideGrid() = location.section == "children" && items.isNotEmpty() &&
      items.all { it.type.equals("Episode", true) }

  private fun renderGrid() {
    clearImages(grid)
    grid.removeAllViews()
    val wide = wideGrid()
    val columns = if (wide) 3 else 4
    val art = if (wide) 168 else 286
    items.chunked(columns).forEach { chunk ->
      val line = row()
      line.gravity = Gravity.TOP
      chunk.forEachIndexed { index, title ->
        line.addView(card(title, art, if (wide) 1 else -1), LinearLayout.LayoutParams(0, dp(art + 92), 1f).apply {
          if (index > 0) leftMargin = dp(14)
        })
      }
      repeat(columns - chunk.size) { line.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply {
        leftMargin = dp(14)
      }) }
      grid.addView(line, linear(-1, art + 106))
    }
    scroll.post { if (!closed) scroll.scrollTo(0, location.scroll) }
  }

  /** A title tile. [style] is 1 for wide art, -1 for posters in a grid, 0 for posters on a shelf. */
  private fun card(title: Title, artHeight: Int, style: Int): View {
    val tile = column().apply {
      background = interactive(surface)
      setPadding(dp(8), dp(8), dp(8), dp(9))
      isFocusable = true
      isClickable = true
      tag = "title:${title.id}"
      contentDescription = listOf(title.name, title.subtitle,
          if (title.resumeMs > 0) "continue watching" else "",
          if (title.played) "watched" else "", if (title.favorite) "favourite" else "")
          .filter { it.isNotBlank() }.joinToString(", ")
      setOnClickListener { if (title.type == MUSIC_ALBUM) openChildren(title) else showDetails(title) }
    }
    val (art, image, placeholder) = artwork(title, 10, compact = true)
    tile.addView(art, linear(-1, artHeight))
    loadPoster(image, placeholder, title, wide = style == 1)
    val badges = listOfNotNull(
        if (title.favorite) "♥" else null,
        if (title.played) "WATCHED" else null,
    ).joinToString("  ")
    if (badges.isNotBlank()) art.addView(label(badges, 11, aqua, true).apply {
      setPadding(dp(8), dp(5), dp(8), dp(5))
      background = shape(Color.argb(230, 10, 22, 31), 8)
    }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
      setMargins(dp(6), dp(6), dp(6), 0)
    })
    if (title.resumeMs > 0 && title.durationMs > 0) {
      val track = LinearLayout(context).apply { setBackgroundColor(DeckStyle.TRACK) }
      val fraction = (title.resumeMs.toDouble() / title.durationMs).coerceIn(.01, .99).toFloat()
      track.addView(View(context).apply { setBackgroundColor(aqua) }, LinearLayout.LayoutParams(0, -1, fraction))
      track.addView(View(context), LinearLayout.LayoutParams(0, -1, 1f - fraction))
      art.addView(track, FrameLayout.LayoutParams(-1, dp(5), Gravity.BOTTOM))
    }
    tile.addView(label(title.name, if (style == 0) 15 else 17, ink, true).apply {
      maxLines = 2
      ellipsize = TextUtils.TruncateAt.END
    }, linear(-1, if (style == 0) 40 else 46).apply { topMargin = dp(7) })
    tile.addView(label(title.subtitle.ifBlank { typeName(title) }, 13, muted).apply {
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
    }, linear(-1, 20))
    return tile
  }

  /**
   * Artwork frame with a quiet named placeholder underneath, shown until (or instead of) the
   * image. Each title gets its own tint, so missing art never repeats one big glyph.
   */
  private fun artwork(title: Title, radius: Int, compact: Boolean): Triple<FrameLayout, ImageView, View> {
    val hue = (((title.id.hashCode() * -1640531535) ushr 1) % 360).toFloat()
    val art = FrameLayout(context).apply {
      background = shape(raised, radius)
      clipToOutline = true
    }
    val placeholder = column().apply {
      gravity = Gravity.CENTER
      setPadding(dp(14), dp(14), dp(14), dp(14))
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
      background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
          Color.HSVToColor(floatArrayOf(hue, .38f, .34f)), Color.HSVToColor(floatArrayOf((hue + 40) % 360, .45f, .18f))))
    }
    if (compact) placeholder.addView(label(title.name.take(1).uppercase(), 38, ink, true).apply {
      gravity = Gravity.CENTER
    })
    placeholder.addView(label(typeName(title).uppercase(), 11, aqua, true).apply {
      letterSpacing = .14f
      gravity = Gravity.CENTER
    })
    if (!compact) placeholder.addView(label(title.name, 23, ink, true).apply {
      gravity = Gravity.CENTER
      maxLines = 4
      ellipsize = TextUtils.TruncateAt.END
    }, linear(-1, -2).apply { topMargin = dp(8) })
    art.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
    val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    art.addView(image, FrameLayout.LayoutParams(-1, -1))
    return Triple(art, image, placeholder)
  }

  private fun typeName(title: Title) = when (title.type) {
    "BoxSet" -> "Collection"
    MUSIC_ALBUM -> "Album"
    "" -> "Title"
    else -> title.type
  }

  private fun showDetails(title: Title) {
    if (closed || mutationBusy) return
    selected = title
    returnTo = "title:${title.id}"
    detailMessage = ""
    renderDetails()
  }

  private fun renderDetails() {
    val title = selected ?: return
    detail?.let { clearImages(it); body.removeView(it) }
    val version = ++detailVersion
    val panel = column().apply {
      background = shape(midnight, 0)
      setPadding(dp(28), dp(20), dp(28), dp(24))
    }
    detail = panel
    body.addView(panel, FrameLayout.LayoutParams(-1, -1))
    val top = row()
    top.addView(button("‹  Library") { closeDetails() }.apply { tag = "detail:back" }, linear(136, 50))
    top.addView(label("TITLE DETAILS", 13, muted, true).apply {
      gravity = Gravity.CENTER_VERTICAL or Gravity.END
      letterSpacing = .12f
    }, LinearLayout.LayoutParams(0, dp(50), 1f))
    panel.addView(top, linear(-1, 72))
    val content = row().apply { gravity = Gravity.TOP }
    panel.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
    val (art, poster, placeholder) = artwork(title, 16, compact = false)
    content.addView(art, linear(260, 390))
    loadPoster(poster, placeholder, title, wide = false)
    val detailScroll = ScrollView(context)
    content.addView(detailScroll, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = dp(28) })
    val text = column()
    detailScroll.addView(text)
    text.addView(label(typeName(title).uppercase(), 12, aqua, true).apply { letterSpacing = .14f })
    text.addView(label(title.name, 31, ink, true), linear(-1, -2).apply { topMargin = dp(10) })
    val tagline = label("", 18, aqua).apply {
      setTypeface(typeface, Typeface.ITALIC)
      visibility = View.GONE
    }
    text.addView(tagline, linear(-1, -2).apply { topMargin = dp(8) })
    text.addView(label(listOf(title.subtitle, duration(title.durationMs)).filter { it.isNotBlank() }.joinToString("  ·  "), 17, muted),
        linear(-1, -2).apply { topMargin = dp(10); bottomMargin = dp(20) })
    val container = CONTAINERS.any { title.type.equals(it, true) }
    if (container) {
      text.addView(button(when {
        title.type.equals("Series", true) -> "Browse seasons & episodes"
        title.type.equals("Season", true) -> "Browse episodes"
        else -> "Browse titles"
      }, true) {
        openChildren(title)
      }.apply { tag = "detail:primary" }, linear(-1, 56))
    } else {
      val play = row()
      play.addView(button(if (title.resumeMs > 0) "Resume  ·  ${position(title.resumeMs)}" else "Play now", true) {
        if (!closed && !mutationBusy) onPlay(selected ?: title, title.resumeMs > 0)
      }.apply { tag = "detail:primary" }, LinearLayout.LayoutParams(0, dp(56), 1f))
      if (title.resumeMs > 0) play.addView(button("Start over") {
        if (!closed && !mutationBusy) onPlay(selected ?: title, false)
      }.apply { tag = "detail:restart" }, linear(140, 56).apply { leftMargin = dp(10) })
      trailerSlot = play
      text.addView(play)
    }
    val actions = row()
    val favorite = button(if (title.favorite) "♥  Favorited" else "♡  Favorite") {
      mutate(title, version, true)
    }
    val watched = button(if (title.played) "✓  Watched" else "Mark watched") {
      mutate(title, version, false)
    }
    favorite.tag = "detail:favorite"
    watched.tag = "detail:watched"
    favorite.isEnabled = !mutationBusy
    watched.isEnabled = !mutationBusy
    actions.addView(favorite, LinearLayout.LayoutParams(0, dp(52), 1f))
    actions.addView(watched, LinearLayout.LayoutParams(0, dp(52), 1f).apply { leftMargin = dp(10) })
    text.addView(actions, linear(-1, 52).apply { topMargin = dp(12) })
    text.addView(label(if (mutationBusy) "Saving…" else detailMessage, 15,
        if (detailMessage.startsWith("Couldn’t")) warning else aqua),
        linear(-1, -2).apply { topMargin = dp(10); bottomMargin = dp(14) })
    text.addView(label("THE STORY", 12, muted, true).apply { letterSpacing = .14f })
    text.addView(label(title.overview.ifBlank { "No overview is available for this title." }, 19, ink).apply {
      setLineSpacing(dp(5).toFloat(), 1f)
    }, linear(-1, -2).apply { topMargin = dp(10) })
    val facts = column()
    text.addView(facts, linear(-1, -2).apply { topMargin = dp(18) })
    val trailers = trailerSlot
    trailerSlot = null
    loadDetails(title, version, tagline, facts, trailers)
  }

  /** Where the Trailer button goes for the details being built; null for containers. */
  private var trailerSlot: LinearLayout? = null

  /** Genres, cast, versions and trailers arrive after the page opens; a failure leaves them out. */
  private fun loadDetails(title: Title, version: Int, tagline: TextView, facts: LinearLayout, trailerSlot: LinearLayout?) {
    val cached = detailsCache[title.id]
    if (cached != null) {
      showDetailFacts(cached.first, cached.second, tagline, facts, trailerSlot)
      return
    }
    detailTask?.cancel(true)
    detailTask = requests.submit {
      // Skip work for details the viewer already left.
      if (closed || version != detailVersion) return@submit
      var expired: Exception? = null
      fun <T> fetch(block: () -> T): T? = try {
        block()
      } catch (error: Exception) {
        if (error.message == JellyfinClient.SESSION_EXPIRED) expired = error
        null
      }
      val info = fetch { client.details(account, title.id) }
      val trailers = if (trailerSlot == null || expired != null) emptyList() else fetch { client.trailers(account, title.id) }
      post {
        expired?.let { if (sessionExpired(it)) return@post }
        // Only complete answers are kept, so a failed lookup is tried again next time.
        if (info != null && trailers != null) detailsCache[title.id] = info to trailers
        if (version != detailVersion || selected?.id != title.id) return@post
        showDetailFacts(info ?: TitleDetails(), trailers.orEmpty(), tagline, facts, trailerSlot)
      }
    }
  }

  /** The running details lookup, cancelled when details close or another title opens. */
  private var detailTask: Future<*>? = null

  private fun showDetailFacts(
      info: TitleDetails, trailers: List<Title>, tagline: TextView, facts: LinearLayout, trailerSlot: LinearLayout?,
  ) {
    if (info.tagline.isNotEmpty()) {
      tagline.text = info.tagline
      tagline.visibility = View.VISIBLE
    }
    // A trailer on the server plays in the app; otherwise a link on an approved site opens in the browser.
    val local = trailers.firstOrNull()
    val link = info.remoteTrailers.firstOrNull { it.url !in unopenableLinks }
    if (local != null) {
      trailerSlot?.addView(button("▶  Trailer") {
        if (!closed && !mutationBusy) onPlay(local, false)
      }.apply { tag = "detail:trailer" }, linear(140, 56).apply { leftMargin = dp(10) })
    } else if (link != null) {
      trailerSlot?.addView(button("Trailer on ${link.provider}  ↗") {
        if (!closed && !mutationBusy) openTrailerLink(link)
      }.apply {
        tag = "detail:trailer-link"
        contentDescription = "Opens the ${link.provider} trailer in the browser"
        setPadding(dp(16), 0, dp(16), 0)
      }, LinearLayout.LayoutParams(-2, dp(56)).apply { leftMargin = dp(10) })
    }
    fun chips(heading: String, list: List<Pair<String, () -> Unit>>, tagPrefix: String) {
      if (list.isEmpty()) return
      facts.addView(label(heading, 12, muted, true).apply { letterSpacing = .14f },
          linear(-1, -2).apply { topMargin = dp(14) })
      val strip = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
      val line = row()
      strip.addView(line, ViewGroup.LayoutParams(-2, -2))
      list.forEachIndexed { index, (text, action) ->
        line.addView(button(text, action = action).apply {
          maxLines = 2
          tag = "$tagPrefix$index"
          setPadding(dp(16), 0, dp(16), 0)
        }, LinearLayout.LayoutParams(-2, dp(56)).apply { if (index > 0) leftMargin = dp(10) })
      }
      facts.addView(strip, linear(-1, 56).apply { topMargin = dp(8) })
    }
    chips("GENRES", info.genres.map { it.name to { openFacet("genre", it) } }, "detail:genre:")
    chips("CAST", info.cast.take(MAX_CAST).map { member ->
      (if (member.role.isEmpty()) member.person.name else "${member.person.name}\n${member.role}") to
          { openFacet("person", member.person) }
    }, "detail:cast:")
    if (info.versions > 1) {
      facts.addView(label("${info.versions} versions available. Playback uses the server's default.", 15, muted),
          linear(-1, -2).apply { topMargin = dp(14) })
    }
  }

  /** Opens [link] in the browser, or says so and stops offering it when no app can open it. */
  private fun openTrailerLink(link: ExternalTrailer) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link.url)).addCategory(Intent.CATEGORY_BROWSABLE)
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
      context.startActivity(intent)
      return
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
    }
    unopenableLinks += link.url
    detailMessage = "Couldn’t open the ${link.provider} trailer. No browser is available."
    renderDetails()
  }

  private fun mutate(title: Title, version: Int, favorite: Boolean) {
    if (closed || mutationBusy || version != detailVersion) return
    mutationBusy = true
    renderDetails()
    // Not tracked in pending: a reload must never cancel a save and leave the panel busy.
    requests.submit {
      try {
        if (favorite) client.favorite(account, title.id, !title.favorite)
        else client.watched(account, title.id, !title.played)
        val updated = if (favorite) title.copy(favorite = !title.favorite)
          else title.copy(played = !title.played, resumeMs = if (!title.played) 0 else title.resumeMs)
        post {
          mutationBusy = false
          applyChange(updated)
          if (selected?.id == updated.id) {
            selected = updated
            detailMessage = "Saved to your library"
            renderDetails()
          }
        }
      } catch (error: Exception) {
        post {
          mutationBusy = false
          if (!sessionExpired(error) && selected?.id == title.id) {
            detailMessage = "Couldn’t save. Check your connection and try again."
            renderDetails()
          }
        }
      }
    }
  }

  /**
   * Shows a saved change at once, dropping the title where it no longer belongs (an unfavourited
   * title in Favorites, a watched one in Continue watching), and marks the view for a reload when
   * details close so server-side effects such as a new Next up episode appear.
   */
  private fun applyChange(updated: Title) {
    stale = true
    fun List<Title>.apply(section: String, filter: String) = mapNotNull {
      if (it.id != updated.id) it else updated.takeIf { title -> LibrarySections.keeps(section, filter, title) }
    }
    if (location.section == "home") {
      shelves.forEach { shelf ->
        if (shelf.state != SHELF_READY || shelf.items.none { it.id == updated.id }) return@forEach
        shelf.items = shelf.items.apply(shelf.section, LibraryFilter.ALL)
        renderShelf(shelf)
      }
      homeStatus()
    } else if (!loading && items.any { it.id == updated.id }) {
      location.scroll = scroll.scrollY
      items = items.apply(location.section, location.filter)
      renderGrid()
      if (items.isEmpty()) showGridStatus(location, false) else empty.visibility = View.GONE
    }
  }

  /** Leaves details by the viewer's choice; reloads the view if a change was saved there. */
  private fun closeDetails() {
    if (mutationBusy) return
    hideDetails()
    if (stale && !closed) {
      location.scroll = scroll.scrollY
      load()
    }
  }

  private fun hideDetails() {
    if (mutationBusy) return
    selected = null
    detailVersion++
    detailTask?.cancel(true)
    detailTask = null
    detail?.let { clearImages(it); body.removeView(it) }
    detail = null
  }

  /**
   * Picks the art for a tile: on posters, an episode shows its series poster; on wide tiles, its
   * own still. Either falls back to the other.
   */
  private fun artSource(title: Title, wide: Boolean): Pair<String, String>? {
    val own = title.imageTag?.let { title.id to it }
    val parent = if (title.posterId != null && title.posterTag != null) title.posterId to title.posterTag else null
    return if (!wide && title.type.equals("Episode", true)) parent ?: own else own ?: parent
  }

  private fun loadPoster(target: ImageView, placeholder: View, title: Title, wide: Boolean) {
    val (id, tag) = artSource(title, wide) ?: return
    val key = "$id:$tag"
    fun show(bitmap: Bitmap) {
      // Keep the frame's shape: crop art of the same orientation, letterbox the rest.
      val landscape = bitmap.width > bitmap.height
      target.scaleType = if (landscape == wide) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
      target.setImageBitmap(bitmap)
      placeholder.visibility = View.INVISIBLE
    }
    images.get(key)?.let { show(it); return }
    val ticket = imageGeneration
    posters.execute {
      try {
        if (closed || ticket != imageGeneration) return@execute
        val bitmap = images.get(key) ?: run {
          val bytes = client.image(account, id, tag) ?: return@execute
          if (closed || ticket != imageGeneration) return@execute
          val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
          var sample = 1
          while (bounds.outWidth / sample > 768 || bounds.outHeight / sample > 768) sample *= 2
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
          }) ?: return@execute
        }
        if (closed || ticket != imageGeneration) return@execute
        synchronized(images) {
          if (!closed && ticket == imageGeneration) images.put(key, bitmap)
        }
        post { if (ticket == imageGeneration) show(bitmap) }
      } catch (error: Exception) {
        if (error.message?.contains("Session expired", true) == true) post { sessionExpired(error) }
      }
    }
  }

  private fun sessionExpired(error: Exception): Boolean {
    if (error.message?.contains("Session expired", true) != true) return false
    if (!recovering) {
      recovering = true
      generation++
      imageGeneration++
      onExpired()
    }
    return true
  }

  private fun post(action: () -> Unit) {
    if (!closed) main.post { if (!closed) action() }
  }

  private fun clearImages(view: View) {
    if (view is ImageView) view.setImageDrawable(null)
    if (view is ViewGroup) for (i in 0 until view.childCount) clearImages(view.getChildAt(i))
  }

  private fun hideKeyboard() {
    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
        ?.hideSoftInputFromWindow(search.windowToken, 0)
    search.clearFocus()
  }

  private fun dp(value: Int): Int = if (value < 0) value else
    (value * context.resources.displayMetrics.density + .5f).toInt()
  private fun linear(width: Int, height: Int) = LinearLayout.LayoutParams(dp(width), dp(height))
  private fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
  private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private fun space(height: Int) = View(context).apply { layoutParams = linear(1, height) }
  private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(context).apply {
    text = value
    textSize = size.toFloat()
    setTextColor(color)
    includeFontPadding = false
    if (bold) typeface = DeckStyle.MEDIUM
  }
  private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(context).apply {
    text = value
    textSize = 16f
    isAllCaps = false
    typeface = DeckStyle.MEDIUM
    setTextColor(if (primary) midnight else ink)
    background = interactive(if (primary) aqua else raised)
    minWidth = 0
    minimumWidth = 0
    minHeight = 0
    minimumHeight = 0
    setPadding(dp(10), 0, dp(10), 0)
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
    stateListAnimator = null
    setOnClickListener { if (!closed) action() }
  }
  private fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
    if (stroke != null) setStroke(dp(1), stroke)
  }
  private fun interactive(color: Int) = StateListDrawable().apply {
    addState(intArrayOf(-android.R.attr.state_enabled), shape(Color.rgb(30, 41, 53), 12))
    addState(intArrayOf(android.R.attr.state_pressed), shape(
        if (color == aqua) DeckStyle.CYAN_BRIGHT else DeckStyle.HOVER, 12, aqua))
    addState(intArrayOf(android.R.attr.state_focused), shape(color, 12, aqua))
    addState(intArrayOf(android.R.attr.state_hovered), shape(if (color == aqua) DeckStyle.CYAN_BRIGHT else DeckStyle.HOVER, 12, aqua))
    addState(intArrayOf(), shape(color, 12))
  }
  private fun duration(ms: Long): String {
    if (ms <= 0) return ""
    val minutes = ms / 60_000
    return if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "${minutes.coerceAtLeast(1)}m"
  }
  private fun position(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1_000
    return if (seconds >= 3_600) "%d:%02d:%02d".format(seconds / 3_600, seconds / 60 % 60, seconds % 60)
      else "%d:%02d".format(seconds / 60, seconds % 60)
  }

  private companion object {
    const val PAGE_SIZE = 24
    const val SHELF_SIZE = 12
    const val SHELF_WIDTH = 186
    const val SHELF_ART = 260
    const val SHELF_LOADING = 0
    const val SHELF_READY = 1
    const val SHELF_FAILED = 2
    val SECTIONS = listOf(
        "home" to "Home",
        "resume" to "Continue watching",
        "next" to "Up next",
        "latest" to "Recently added",
        "movies" to "Movies",
        "series" to "Series",
        "collections" to "Collections",
        "playlists" to "Playlists",
        "music" to "Music",
        "favorites" to "Favorites",
        "search" to "Search library",
    )
    const val MAX_CAST = 12
    const val MUSIC_ALBUM = "MusicAlbum"
    const val VOLUME_STEP = 10
    val CONTAINERS = listOf("Series", "Season", "BoxSet", "Folder", "CollectionFolder", "Playlist")
  }
}
