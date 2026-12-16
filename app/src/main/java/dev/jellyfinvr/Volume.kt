package dev.jellyfinvr

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** The player's own loudness, 0–100% of the headset's volume. It never boosts past the source. */
internal object Volume {
    const val MAX = 100
    const val DEFAULT = 100

    fun clamp(percent: Int) = percent.coerceIn(0, MAX)

    /**
     * Linear gain for Media3. mpv's 0–100 volume is cubic, so both engines sound alike at the
     * same percentage.
     */
    fun gain(percent: Int): Float {
        val fraction = clamp(percent) / MAX.toFloat()
        return fraction * fraction * fraction
    }

    fun label(percent: Int) = if (clamp(percent) == 0) "Muted" else "${clamp(percent)}%"
}

/** Remembers the volume between titles, engines and sessions. */
internal class VolumeStore(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

    fun load(): Int = Volume.clamp(prefs.getInt(KEY, Volume.DEFAULT))
    fun save(percent: Int) = prefs.edit().putInt(KEY, Volume.clamp(percent)).apply()

    private companion object {
        const val KEY = "volume"
    }
}

/**
 * The compact bar's volume slider. Changes reach [onChange] live while dragging, and [onCommit]
 * once on release (or straight away for key presses), so the saved value isn't rewritten per pixel.
 */
internal class QuickVolume(
    context: Context,
    private val onChange: (Int) -> Unit,
    private val onCommit: (Int) -> Unit,
    onClose: () -> Unit,
) : LinearLayout(context) {
    private val amount = TextView(context).apply {
        textSize = 26f
        typeface = DeckStyle.MEDIUM
        setTextColor(DeckStyle.CYAN)
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        maxLines = 1
        minEms = 3
    }
    private val slider = SeekBar(context).apply {
        max = Volume.MAX
        contentDescription = "Volume"
        // A thick rounded track whose empty part still stands out from the card.
        progressDrawable = LayerDrawable(arrayOf(
            pill(EMPTY_TRACK),
            ClipDrawable(pill(DeckStyle.CYAN), Gravity.START, ClipDrawable.HORIZONTAL),
        )).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(DeckStyle.CYAN_BRIGHT)
            setStroke(dp(3), DeckStyle.INK)
            setSize(dp(34), dp(34))
        }
        minHeight = dp(12)
        maxHeight = dp(12)
        setPadding(dp(26), 0, dp(26), 0)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                showAmount(value)
                if (!user) return
                onChange(value)
                if (!dragging) onCommit(value)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                onCommit(bar.progress)
            }
        })
    }

    val open get() = visibility == VISIBLE

    init {
        orientation = VERTICAL
        visibility = GONE
        setPadding(dp(18), dp(8), dp(10), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(DeckStyle.SURFACE)
            setStroke(dp(2), DeckStyle.CYAN_DEEP)
        }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = "Volume"
                textSize = 21f
                typeface = DeckStyle.MEDIUM
                letterSpacing = 0.02f
                setTextColor(DeckStyle.TEXT)
                maxLines = 1
            })
            addView(slider, LayoutParams(0, dp(80), 1f))
            addView(amount)
            addView(glyphButton(context, Glyph.CLOSE, dp(30), DeckStyle.TEXT, DeckStyle.CYAN, dp(6)).apply {
                backgroundTintList = theatreTint(DeckStyle.TRACK)
                setOnClickListener { onClose() }
            }, LayoutParams(dp(80), dp(80)).apply { setMargins(dp(10), 0, 0, 0) })
        })
        addView(TextView(context).apply {
            text = "Tap the speaker again for audio tracks"
            textSize = 18f
            typeface = DeckStyle.REGULAR
            setTextColor(DeckStyle.MUTED)
            setPadding(0, 0, 0, dp(2))
        })
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(6).toFloat()
        setColor(color)
    }

    private fun showAmount(percent: Int) {
        amount.text = Volume.label(percent)
        slider.stateDescription = Volume.label(percent)
    }

    fun show(percent: Int) {
        slider.progress = Volume.clamp(percent)
        showAmount(slider.progress)
        visibility = VISIBLE
    }

    fun hide() {
        visibility = GONE
    }

    private companion object {
        val EMPTY_TRACK = Color.rgb(70, 89, 115)
    }
}
