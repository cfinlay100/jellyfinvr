package dev.jellyfinvr

import android.content.Context
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale

internal class Timeline(context: Context, private val seek: (Long) -> Unit) : LinearLayout(context) {
    private val position = clock()
    private val length = clock()
    private val slider = SeekBar(context)
    private var duration = 0L
    private var dragging = false

    init {
        gravity = Gravity.CENTER_VERTICAL
        position.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        length.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        position.setTextColor(DeckStyle.TEXT)
        length.setTextColor(DeckStyle.MUTED)
        addView(position, LayoutParams(dp(CLOCK_DP), LayoutParams.WRAP_CONTENT))
        addView(slider, LayoutParams(0, dp(SLIDER_DP), 1f))
        addView(length, LayoutParams(dp(CLOCK_DP), LayoutParams.WRAP_CONTENT))
        slider.max = 10_000
        styleSlider()
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser && duration > 0) {
                    position.text = formatTime(target())
                    if (!dragging) seek(target())
                }
            }
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (dragging && duration > 0) seek(target())
                dragging = false
            }
        })
        update(0, 0)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** A thick rounded track with a cyan fill; the knob shows a bright rim while aimed at. */
    private fun styleSlider() {
        fun bar(color: Int) = GradientDrawable().apply {
            cornerRadius = dp(TRACK_DP).toFloat()
            setColor(color)
        }
        slider.progressDrawable = LayerDrawable(arrayOf(bar(DeckStyle.TRACK),
            ClipDrawable(bar(DeckStyle.CYAN), Gravity.START, ClipDrawable.HORIZONTAL))).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        slider.minHeight = dp(TRACK_DP)
        slider.maxHeight = dp(TRACK_DP)
        // Every state is the same size so the knob never shifts; a thinner ink rim reads as larger.
        fun knob(fill: Int, rim: Int, rimDp: Int) = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(dp(KNOB_DP), dp(KNOB_DP))
            setColor(fill)
            setStroke(dp(rimDp), rim)
        }
        slider.thumb = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), knob(DeckStyle.MUTED, DeckStyle.INK, 9))
            addState(intArrayOf(android.R.attr.state_pressed), knob(DeckStyle.CYAN_BRIGHT, DeckStyle.CYAN, 3))
            addState(intArrayOf(android.R.attr.state_hovered), knob(DeckStyle.CYAN, DeckStyle.CYAN_BRIGHT, 3))
            addState(intArrayOf(), knob(DeckStyle.CYAN, DeckStyle.INK, 7))
        }
        slider.splitTrack = false
        slider.background = null
        slider.setPadding(dp(KNOB_DP / 2 + 2), 0, dp(KNOB_DP / 2 + 2), 0)
    }

    private fun clock() = TextView(context).apply {
        textSize = 19f
        typeface = DeckStyle.MEDIUM
        // Tabular figures keep the clock from jittering as it counts.
        fontFeatureSettings = "tnum"
        maxLines = 1
    }

    private fun target() = (duration.toDouble() * slider.progress / slider.max).toLong()

    fun update(currentMs: Long, durationMs: Long) {
        if (durationMs <= 0) dragging = false
        if (dragging) return
        duration = durationMs.coerceAtLeast(0)
        slider.isEnabled = duration > 0
        position.text = formatTime(currentMs.coerceAtLeast(0))
        length.text = if (duration > 0) formatTime(duration) else "--:--"
        slider.progress = if (duration > 0)
            (currentMs.coerceIn(0, duration).toDouble() / duration * slider.max).toInt() else 0
    }

    private companion object {
        const val CLOCK_DP = 88
        const val SLIDER_DP = 56
        const val TRACK_DP = 8
        const val KNOB_DP = 32
    }
}

internal fun formatTime(ms: Long): String {
    val seconds = ms / 1000
    val minutes = seconds / 60
    return if (minutes < 60) String.format(Locale.ROOT, "%02d:%02d", minutes, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", minutes / 60, minutes % 60, seconds % 60)
}
