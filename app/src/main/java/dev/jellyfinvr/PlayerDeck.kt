package dev.jellyfinvr

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.TextView
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView

/** One transport and timeline, shared between the compact bar and playback settings. */
internal class PlayerDeck(
    context: Context,
    private val playback: PlaybackController,
    screen: View,
    cinema: View,
    private val collapse: (Boolean) -> Unit,
    private val leaveSettings: () -> Unit,
    back: () -> Unit,
) : LinearLayout(context) {
    private val handler = Handler(Looper.getMainLooper())
    private val hide = Runnable {
        playback.closeVolume()
        collapse(true)
    }
    private enum class Page(val label: String) {
        BAR(""), MENU("Settings"), PLAYBACK("Playback"), SCREEN("Screen"), CINEMA("Cinema"),
        PICTURE("Picture"), SOUND("Sound"), ADVANCED("Advanced settings")
    }
    private var page = Page.BAR
    private val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val title = TextView(context).apply {
        typeface = DeckStyle.MEDIUM
        textSize = 26f
        setTextColor(DeckStyle.TEXT)
    }
    private val menu = LinearLayout(context).apply { orientation = VERTICAL }
    private val pages = mapOf(
        Page.PLAYBACK to playback.controls(),
        Page.SCREEN to ScrollView(context).apply { addView(screen) },
        Page.CINEMA to ScrollView(context).apply { addView(cinema) },
        Page.PICTURE to ScrollView(context).apply { addView(playback.picture) },
        Page.SOUND to ScrollView(context).apply { addView(playback.listening) },
    )
    private val up = glyphButton(context, Glyph.BACK, dp(31), DeckStyle.TEXT, DeckStyle.CYAN, dp(6)).apply {
        contentDescription = "Settings menu"
        backgroundTintList = theatreTint(DeckStyle.SURFACE)
        setOnClickListener { if (!playback.dismissPopup()) select(Page.MENU) }
    }
    private var touching = false
    private var hovering = false
    private var grabbing = false
    private var compact = true
    private var active = false
    private var playing = playback.running
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private val card = GradientDrawable().apply {
        cornerRadius = dp(34).toFloat()
        setColor(DeckStyle.INK)
        alpha = 248
        setStroke(dp(1), DeckStyle.TRACK)
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val popup = playback.volumePopupHeight
        val extra = if (popup > 0) popup + dp(18) else 0
        card.setBounds(0, 0, width, height - extra)
        card.draw(canvas)
        super.onDraw(canvas)
    }

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        setPadding(dp(24), dp(16), dp(24), dp(18))
        addView(header)
        header.addView(up, LayoutParams(dp(76), dp(76)))
        header.addView(title, LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        header.addView(glyphButton(context, Glyph.CLOSE, dp(30), DeckStyle.TEXT, DeckStyle.CYAN, dp(6)).apply {
            contentDescription = "Close settings"
            backgroundTintList = theatreTint(DeckStyle.SURFACE)
            setOnClickListener { select(Page.BAR) }
        }, LayoutParams(dp(76), dp(76)))
        addView(menu)
        pages.values.forEach { addView(it, LayoutParams(-1, -2)) }
        playback.onSpeedPicker = { open ->
            if (page == Page.PLAYBACK) title.text = if (open) "Playback speed" else page.label
        }
        playback.onCinema = { select(Page.CINEMA, shortcut = true) }
        playback.onSettings = { select(Page.MENU) }
        playback.onMore = { select(Page.PLAYBACK) }
        playback.onBack = back
        playback.onHide = { collapse(true) }
        playback.onAttention = { if (active) collapse(false) }
        playback.onPlaying = { running ->
            playing = running
            schedule()
        }
        select(Page.BAR)
    }

    private fun buildMenu() {
        menu.removeAllViews()
        val tiles = LinearLayout(context)
        menu.addView(tiles)
        fun tile(page: Page, icon: Int) {
            val symbol = requireNotNull(context.getDrawable(icon)).mutate().apply {
                setBounds(0, 0, dp(42), dp(42))
                setTint(DeckStyle.CYAN)
            }
            tiles.addView(Button(context).apply {
                theatreButton()
                isAllCaps = false
                typeface = DeckStyle.MEDIUM
                textSize = 22f
                text = page.label
                setTextColor(DeckStyle.TEXT)
                backgroundTintList = theatreTint(DeckStyle.SURFACE)
                setCompoundDrawables(null, symbol, null, null)
                compoundDrawablePadding = dp(10)
                setPadding(0, dp(28), 0, dp(20))
                setOnClickListener { select(page) }
            }, LayoutParams(0, dp(144), 1f))
        }
        tile(Page.PLAYBACK, R.drawable.menu_playback)
        tile(Page.SCREEN, R.drawable.menu_screen)
        tile(Page.CINEMA, R.drawable.menu_cinema)
        if (playback.alternatePlayer) tile(Page.PICTURE, R.drawable.menu_picture)
        else tile(Page.SOUND, R.drawable.menu_sound)
        if (playback.hasTitle) menu.addView(Button(context).apply {
            theatreButton()
            text = Page.ADVANCED.label
            isAllCaps = false
            textSize = 19f
            setTextColor(DeckStyle.MUTED)
            backgroundTintList = theatreTint(Color.TRANSPARENT)
            setOnClickListener { select(Page.ADVANCED) }
        }, LayoutParams(-1, dp(74)))
    }

    private var directCinema = false
    private fun select(next: Page, shortcut: Boolean = false) {
        directCinema = shortcut
        page = next
        compact = next == Page.BAR
        leaveSettings()
        // Close the previous page's temporary lists before reusing its panel.
        playback.compact(true)
        playback.showAdvanced(next == Page.ADVANCED)
        header.visibility = if (compact) GONE else VISIBLE
        title.text = next.label
        up.visibility = if (next == Page.MENU || directCinema) GONE else VISIBLE
        if (next == Page.MENU) buildMenu()
        menu.visibility = if (next == Page.MENU) VISIBLE else GONE
        val content = when (next) {
            Page.BAR, Page.ADVANCED -> Page.PLAYBACK
            else -> next
        }
        pages.forEach { (key, view) ->
            view.visibility = if (key == content) VISIBLE else GONE
            if (key == content) view.scrollTo(0, 0)
        }
        if (!compact && content == Page.PLAYBACK) playback.compact(false)
        schedule()
    }

    fun open(lab: Boolean) {
        active = true
        touching = false
        hovering = false
        select(if (lab) Page.PLAYBACK else Page.BAR)
    }

    fun goBack() {
        if (!active) return
        when {
            directCinema -> select(Page.BAR)
            page == Page.ADVANCED -> select(Page.MENU)
            playback.dismissPopup() -> schedule()
            page == Page.MENU -> select(Page.BAR)
            !compact -> select(Page.MENU)
            else -> playback.onBack()
        }
    }

    fun exit() {
        active = false
        handler.removeCallbacks(hide)
        playback.closeVolume()
    }

    fun setGrabbing(held: Boolean) {
        grabbing = held
        schedule()
    }

    private fun schedule() {
        handler.removeCallbacks(hide)
        if (active && playing && compact && !grabbing && !touching && !hovering) handler.postDelayed(hide, 6000)
    }

    fun restored() {
        // Hiding the deck can consume the pointer's exit event.
        hovering = false
        touching = false
        schedule()
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> hovering = true
            MotionEvent.ACTION_HOVER_EXIT -> hovering = false
        }
        schedule()
        return super.dispatchHoverEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        touching = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
        schedule()
        return super.dispatchTouchEvent(event)
    }
}

/** Keep controller hover and press feedback visible even on the dark theatre background. */
internal fun Button.theatreButton() {
    background = android.graphics.drawable.InsetDrawable(
        GradientDrawable().apply {
            cornerRadius = 14f * resources.displayMetrics.density
            setColor(Color.WHITE)
        }, (5 * resources.displayMetrics.density).toInt())
    stateListAnimator = null
    setPadding(0, 0, 0, 0)
}

internal fun theatreTint(color: Int) = ColorStateList(
    arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf(android.R.attr.state_hovered),
        intArrayOf(android.R.attr.state_focused), intArrayOf()),
    intArrayOf(DeckStyle.CYAN_DEEP, DeckStyle.HOVER, DeckStyle.HOVER, color),
)
