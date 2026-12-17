package dev.jellyfinvr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
    private val card = PreviewCard(context)
    private var cardHost: ViewGroup? = null

    /** Stills shown above the transport while the slider is dragged; null shows none. */
    var previews: ScrubPreview? = null
        set(value) {
            if (field === value) return
            hidePreview()
            field = value
            if (dragging && duration > 0) showPreview(target())
        }

    /** Whether the drag preview is up, and what it shows; for tests. */
    internal val previewShown get() = cardHost != null
    internal val previewCaption get() = card.caption
    internal val previewStill get() = card.still.still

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
        styleSlider(slider)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser && duration > 0) {
                    position.text = formatTime(target())
                    if (dragging) showPreview(target()) else seek(target())
                }
            }
            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
                if (duration > 0) showPreview(target())
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (dragging && duration > 0) seek(target())
                dragging = false
                hidePreview()
            }
        })
        update(0, 0)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun clock() = TextView(context).apply {
        textSize = 19f
        typeface = DeckStyle.MEDIUM
        // Tabular figures keep the clock from jittering as it counts.
        fontFeatureSettings = "tnum"
        maxLines = 1
    }

    private fun target() = (duration.toDouble() * slider.progress / slider.max).toLong()

    /**
     * Floats the still for [positionMs] over the transport below, centred on the knob, without
     * moving anything: the card lives in the parent's overlay and takes no input.
     */
    private fun showPreview(positionMs: Long) {
        val source = previews ?: return
        val host = parent as? ViewGroup ?: return
        if (cardHost !== host) {
            hidePreview()
            // A layout without a background skips its overlay when drawn in software.
            host.setWillNotDraw(false)
            host.overlay.add(card)
            cardHost = host
        }
        card.caption = listOfNotNull(formatTime(positionMs), source.caption(positionMs)?.takeIf { it.isNotBlank() })
            .joinToString("  ·  ")
        source.still(positionMs) { still -> if (cardHost != null) card.show(still) }
        place(host)
    }

    private fun place(host: ViewGroup) {
        val gap = dp(4)
        val below = host.height - bottom - gap
        val above = top - gap
        val height = minOf(dp(CARD_HEIGHT_DP), maxOf(below, above, dp(48)))
        val width = height * 16 / 9
        val usable = slider.width - slider.paddingLeft - slider.paddingRight
        val knob = left + slider.left + slider.paddingLeft + usable * slider.progress / slider.max
        val x = (knob - width / 2).coerceIn(0, maxOf(0, host.width - width))
        val y = when {
            below >= height -> bottom + gap
            above >= height -> top - gap - height
            else -> maxOf(0, host.height - height)
        }
        card.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        card.layout(x, y, x + width, y + height)
        card.invalidate()
    }

    private fun hidePreview() {
        previews?.cancel()
        cardHost?.overlay?.remove(card)
        cardHost = null
        card.show(null)
    }

    override fun onDetachedFromWindow() {
        hidePreview()
        super.onDetachedFromWindow()
    }

    fun update(currentMs: Long, durationMs: Long) {
        if (durationMs <= 0) {
            dragging = false
            hidePreview()
        }
        if (dragging) return
        duration = durationMs.coerceAtLeast(0)
        slider.isEnabled = duration > 0
        position.text = formatTime(currentMs.coerceAtLeast(0))
        length.text = if (duration > 0) formatTime(duration) else "--:--"
        slider.progress = if (duration > 0)
            (currentMs.coerceIn(0, duration).toDouble() / duration * slider.max).toInt() else 0
    }

    companion object {
        const val CLOCK_DP = 88
        const val SLIDER_DP = 56
        /** A thick rounded track with a cyan fill; the knob shows a bright rim while aimed at. */
        internal fun styleSlider(slider: SeekBar) {
            fun dp(value: Int) = (value * slider.resources.displayMetrics.density).toInt()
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

        const val TRACK_DP = 8
        const val KNOB_DP = 32
        /** Fits over the transport row below the timeline. */
        const val CARD_HEIGHT_DP = 99
    }
}

/** The drag preview: a still with the time (and chapter) on a scrim along its foot. */
private class PreviewCard(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    val still = StillDrawable(12 * density)
    var caption = ""
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DeckStyle.TEXT
        typeface = DeckStyle.MEDIUM
        textSize = 17 * density
        fontFeatureSettings = "tnum"
    }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        color = DeckStyle.CYAN
    }
    private val scrim = Paint()
    private val band get() = text.textSize * 1.9f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        scrim.shader = LinearGradient(0f, h - band, 0f, h.toFloat(),
            0, android.graphics.Color.argb(220, 8, 12, 18), Shader.TileMode.CLAMP)
    }

    fun show(bitmap: Bitmap?) {
        if (still.still === bitmap) return
        still.still = bitmap
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        still.setBounds(0, 0, width, height)
        still.draw(canvas)
        val label = TextUtils.ellipsize(caption, text, width - 20 * density, TextUtils.TruncateAt.END).toString()
        val baseline: Float
        if (still.still != null) {
            canvas.drawRect(0f, height - band, width.toFloat(), height.toFloat(), scrim)
            baseline = height - text.textSize * 0.55f
        } else {
            // Without a still, the time sits in the middle of the empty frame.
            baseline = height / 2f - (text.ascent() + text.descent()) / 2
        }
        canvas.drawText(label, (width - text.measureText(label)) / 2, baseline, text)
        val inset = frame.strokeWidth / 2
        canvas.drawRoundRect(inset, inset, width - inset, height - inset, 12 * density, 12 * density, frame)
    }
}

internal fun formatTime(ms: Long): String {
    val seconds = ms / 1000
    val minutes = seconds / 60
    return if (minutes < 60) String.format(Locale.ROOT, "%02d:%02d", minutes, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", minutes / 60, minutes % 60, seconds % 60)
}
