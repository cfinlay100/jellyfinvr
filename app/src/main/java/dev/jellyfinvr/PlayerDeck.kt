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
    private val hide = Runnable { collapse(true) }
    private val tabs = LinearLayout(context)
    private val pages = listOf(playback.controls(), ScrollView(context).apply { addView(screen) },
        ScrollView(context).apply { addView(cinema) })
    private val buttons = mutableListOf<Button>()
    private var touching = false
    private var hovering = false
    private var compact = true
    private var active = false
    private var playing = playback.running
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    init {
        orientation = VERTICAL
        setPadding(dp(24), dp(16), dp(24), dp(18))
        background = GradientDrawable().apply {
            cornerRadius = dp(34).toFloat()
            setColor(Color.argb(248, 23, 20, 29))
            setStroke(dp(2), Color.rgb(132, 100, 64))
        }
        addView(tabs)
        listOf("Playback", "Screen", "Cinema", "Done").forEachIndexed { index, label ->
            val button = Button(context).apply {
                theatreButton()
                text = label
                textSize = 23f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setOnClickListener { select(if (index == 3) null else index) }
            }
            tabs.addView(button, LayoutParams(0, dp(80), 1f))
            buttons.add(button)
        }
        pages.forEach { addView(it, LayoutParams(-1, -2)) }
        playback.onMore = { select(0) }
        playback.onBack = back
        playback.onHide = { collapse(true) }
        playback.onPlaying = { running ->
            playing = running
            if (!running && active) collapse(false)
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
                if (i == index) Color.rgb(133, 77, 43) else Color.rgb(56, 49, 62))
        }
        buttons.last().backgroundTintList = theatreTint(Color.rgb(42, 83, 84))
        playback.compact(compact)
        schedule()
    }

    fun open(lab: Boolean) {
        active = true
        touching = false
        hovering = false
        select(if (lab) 0 else null)
    }

    fun exit() {
        active = false
        handler.removeCallbacks(hide)
    }

    private fun schedule() {
        handler.removeCallbacks(hide)
        if (active && playing && compact && !touching && !hovering) handler.postDelayed(hide, 6000)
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
    intArrayOf(Color.rgb(118, 61, 33), Color.rgb(148, 94, 51), Color.rgb(118, 83, 58), color),
)
