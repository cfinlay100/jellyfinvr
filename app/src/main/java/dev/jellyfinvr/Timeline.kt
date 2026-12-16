package dev.jellyfinvr

import android.content.Context
import android.graphics.Color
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
        addView(position)
        addView(slider, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(length)
        slider.max = 10_000
        val brass = android.content.res.ColorStateList.valueOf(Color.rgb(239, 188, 117))
        slider.thumbTintList = brass
        slider.progressTintList = brass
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

    private fun clock() = TextView(context).apply {
        textSize = 20f
        setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.MONOSPACE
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
}

internal fun formatTime(ms: Long): String {
    val seconds = ms / 1000
    val minutes = seconds / 60
    return if (minutes < 60) String.format(Locale.ROOT, "%02d:%02d", minutes, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", minutes / 60, minutes % 60, seconds % 60)
}
