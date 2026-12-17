package dev.jellyfinvr

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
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
    private val tabs = LinearLayout(context)
    private val pages = listOf(playback.controls(), ScrollView(context).apply { addView(screen) },
        ScrollView(context).apply { addView(cinema) },
        ScrollView(context).apply { addView(playback.picture) },
        ScrollView(context).apply { addView(playback.listening) })
    private val buttons = mutableListOf<Button>()
    private var touching = false
    private var hovering = false
    private var grabbing = false
    private var compact = true
    private var active = false
    private var playing = playback.running
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private val card = GradientDrawable().apply {
        cornerRadius = dp(34).toFloat()
        setColor(Color.argb(246, 16, 23, 34))
        setStroke(dp(2), Color.rgb(56, 84, 108))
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
        addView(tabs)
        listOf("Playback", "Screen", "Cinema", "Picture", "Sound", "Close settings").forEachIndexed { index, label ->
            val button = Button(context).apply {
                theatreButton()
                text = label
                textSize = 20f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setOnClickListener { select(if (index == pages.size) null else index) }
            }
            tabs.addView(button, LayoutParams(0, dp(80), 1f))
            buttons.add(button)
        }
        pages.forEach { addView(it, LayoutParams(-1, -2)) }
        playback.onMore = { select(0) }
        playback.onBack = back
        playback.onHide = { collapse(true) }
        playback.onAttention = { if (active) collapse(false) }
        playback.onPlaying = { running ->
            playing = running
            schedule()
        }
        select(null)
    }

    private fun select(index: Int?) {
        compact = index == null
        leaveSettings()
        tabs.visibility = if (compact) GONE else VISIBLE
        pages.forEachIndexed { i, page ->
            page.visibility = if (i == (index ?: 0)) VISIBLE else GONE
            buttons[i].backgroundTintList = theatreTint(
                if (i == index) Color.rgb(5, 102, 131) else Color.rgb(32, 46, 65))
        }
        buttons.last().backgroundTintList = theatreTint(Color.rgb(23, 72, 93))
        playback.compact(compact)
        schedule()
    }

    fun open(lab: Boolean) {
        active = true
        touching = false
        hovering = false
        select(if (lab) 0 else null)
    }

    fun goBack() {
        if (!active) return
        when {
            playback.dismissPopup() -> schedule()
            !compact -> select(null)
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
            cornerRadius = 21f * resources.displayMetrics.density
            setColor(Color.WHITE)
        }, (5 * resources.displayMetrics.density).toInt())
    stateListAnimator = null
    setPadding(0, 0, 0, 0)
}

internal fun theatreTint(color: Int) = ColorStateList(
    arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf(android.R.attr.state_hovered),
        intArrayOf(android.R.attr.state_focused), intArrayOf()),
    intArrayOf(Color.rgb(9, 105, 147), Color.rgb(31, 107, 148), Color.rgb(43, 78, 113), color),
)
