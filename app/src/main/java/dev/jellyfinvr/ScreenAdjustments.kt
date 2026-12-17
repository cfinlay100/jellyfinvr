package dev.jellyfinvr

import android.content.Context
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/** Preview the value under the pointer, then move the scene once the grip on the slider ends. */
internal class ScreenAdjustments(
    context: Context,
    resize: (Float) -> Unit,
    distance: (Float) -> Unit,
    tilt: (Float) -> Unit,
) : LinearLayout(context) {

    class Adjustment(
        context: Context, name: String, val first: Int, val step: Int, last: Int,
        val format: (Int) -> String, val change: (Int) -> Unit,
    ) : LinearLayout(context) {
        private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
        private val value = TextView(context)
        private val bar = SeekBar(context)
        private var dragging = false
        private fun at(index: Int) = first + index * step

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            addView(TextView(context).apply {
                text = name
                textSize = 23f
                typeface = DeckStyle.MEDIUM
                setTextColor(DeckStyle.TEXT)
            }, LayoutParams(dp(165), -2))
            fun adjust(label: String, symbol: String, delta: Int) {
                addView(Button(context).apply {
                    theatreButton()
                    backgroundTintList = theatreTint(DeckStyle.SURFACE)
                    text = symbol
                    textSize = 31f
                    setTextColor(DeckStyle.TEXT)
                    contentDescription = "$label $name"
                    setOnClickListener { change(at((bar.progress + delta).coerceIn(0, bar.max))) }
                }, LayoutParams(dp(84), dp(84)))
            }
            adjust("Decrease", "−", -1)
            bar.apply {
                contentDescription = name
                max = (last - first) / step
                keyProgressIncrement = 1
                Timeline.styleSlider(this)
                setPadding(dp(32), 0, dp(32), 0)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
                    override fun onProgressChanged(bar: SeekBar, index: Int, user: Boolean) {
                        value.text = format(at(index))
                        if (user && !dragging) change(at(index))
                    }
                    override fun onStopTrackingTouch(bar: SeekBar) {
                        dragging = false
                        change(at(bar.progress))
                    }
                })
            }
            addView(bar, LayoutParams(0, dp(84), 1f))
            adjust("Increase", "+", 1)
            value.apply {
                textSize = 24f
                gravity = Gravity.END
                typeface = DeckStyle.MEDIUM
                setTextColor(DeckStyle.CYAN)
            }
            addView(value, LayoutParams(dp(140), -2))
        }

        fun display(number: Int) {
            if (dragging) return
            bar.progress = ((number - first).toFloat() / step).roundToInt()
            value.text = format(number)
        }
    }

    private val size = Adjustment(context, "Size", 60, 5, 150, { "$it%" }) { resize(it / 100f) }
    private val depth = Adjustment(context, "Distance", 250, 25, 500, { "%.2f m".format(it / 100f) }) { distance(it / 100f) }
    private val angle = Adjustment(context, "Tilt", 0, 5, 90, { "$it°" }) { tilt(it.toFloat()) }

    init {
        orientation = VERTICAL
        addView(size)
        addView(depth)
        addView(angle)
    }

    fun display(layout: ScreenLayout) {
        size.display((layout.size * 100).roundToInt())
        depth.display((layout.distance * 100).roundToInt())
        angle.display(layout.elevation.roundToInt())
    }
}

internal enum class ScreenTab(val label: String) {
    SIZE("Size & tilt"), FIT("Picture fit"), PRESETS("Presets"), CONTROLS("Controls")
}

internal class ScreenPages(context: Context, private val selected: (ScreenTab) -> Unit) : LinearLayout(context) {
    private val pages = ScreenTab.entries.associateWith { LinearLayout(context).apply { orientation = VERTICAL } }
    private val buttons = mutableMapOf<ScreenTab, Button>()
    operator fun get(tab: ScreenTab) = pages.getValue(tab)

    init {
        orientation = VERTICAL
        val row = LinearLayout(context)
        addView(row)
        pages.forEach { (tab, page) ->
            val button = Button(context).apply {
                theatreButton()
                text = tab.label
                isAllCaps = false
                textSize = 22f
                typeface = DeckStyle.MEDIUM
                setTextColor(DeckStyle.TEXT)
                setOnClickListener { select(tab) }
            }
            buttons[tab] = button
            row.addView(button, LayoutParams(0, (84 * resources.displayMetrics.density).roundToInt(), 1f))
            addView(page)
        }
        select(ScreenTab.SIZE)
    }

    private fun select(tab: ScreenTab) {
        pages.forEach { (key, page) ->
            page.visibility = if (key == tab) VISIBLE else GONE
            buttons.getValue(key).backgroundTintList =
                theatreTint(if (key == tab) DeckStyle.CYAN_DEEP else DeckStyle.SURFACE)
        }
        selected(tab)
    }
}
