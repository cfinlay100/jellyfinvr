package dev.jellyfinvr

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** Apply expensive room changes once on release, with a live percentage while dragging. */
internal class HouseLights(context: Context, initial: Int, applyLevel: (Int) -> Unit) : LinearLayout(context) {
    private val label = TextView(context).apply {
        textSize = 23f
        setTextColor(Color.rgb(255, 218, 161))
        minEms = 11
    }
    private var caption = "House lights"
    fun orbit(enabled: Boolean) {
        caption = if (enabled) "Sky brightness" else "House lights"
        val bar = getChildAt(1) as SeekBar
        label.text = "$caption   ${bar.progress}%"
        label.setTextColor(if (enabled) DeckStyle.CYAN else Color.rgb(255, 218, 161))
        bar.contentDescription = caption
    }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = (88 * resources.displayMetrics.density).toInt()
        addView(label)
        addView(SeekBar(context).apply {
            max = 100
            progress = initial.coerceIn(0, 100)
            label.text = "$caption   $progress%"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                private var dragging = false
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    label.text = "$caption   $value%"
                    if (user && !dragging) applyLevel(value)
                }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    dragging = false
                    applyLevel(bar.progress)
                }
            })
            contentDescription = "Cinema house lights"
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    }
}
