package dev.jellyfinvr

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.widget.Button

/** Colours and type shared by the library, sign-in and player. */
internal object DeckStyle {
    val CYAN = Color.rgb(104, 222, 245)
    val CYAN_BRIGHT = Color.rgb(156, 241, 255)
    val CYAN_PRESSED = Color.rgb(34, 186, 222)
    /** Fill for a chosen option; white text stays readable on it. */
    val CYAN_DEEP = Color.rgb(57, 76, 137)
    val INK = Color.rgb(12, 15, 26)
    val SURFACE = Color.rgb(33, 40, 60)
    val TRACK = Color.rgb(61, 72, 99)
    val TEXT = Color.rgb(236, 243, 250)
    val MUTED = Color.rgb(167, 180, 205)
    val PANEL = Color.rgb(22, 28, 45)
    val SELECTED = Color.rgb(35, 51, 81)
    val HOVER = Color.rgb(49, 72, 111)
    val WARNING = Color.rgb(255, 196, 92)

    val MEDIUM: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    val REGULAR: Typeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }

    /** The play circle brightens when aimed at, so its dark glyph always stays legible. */
    fun accentTint() = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf(android.R.attr.state_hovered), intArrayOf()),
        intArrayOf(CYAN_PRESSED, CYAN_BRIGHT, CYAN),
    )
}

/** Transport symbols. [label] is what the button announces, and what tests look for. */
internal enum class Glyph(val label: String) {
    PLAY("Play"), PAUSE("Pause"), REPLAY("Replay"),
    REWIND("−10 s"), FORWARD("+10 s"),
    BACK("Back"), HIDE("Hide"), CINEMA("Cinema"), SETTINGS("More"),
    AUDIO("Audio"), SUBTITLES("Subtitles"),
    CLOSE("Close volume"),
}

/**
 * Draws one [Glyph] centred in its bounds, on a 24-unit grid scaled to [sizePx]. The colour
 * switches to [hot] while the button is aimed at or pressed.
 */
internal class GlyphDrawable(
    glyph: Glyph,
    private val sizePx: Int,
    private val idle: Int,
    private val hot: Int = idle,
) : Drawable() {
    var glyph = glyph
        set(value) {
            if (field == value) return
            field = value
            invalidateSelf()
        }
    /** The interval shown inside the skip arrows. */
    var seconds = 10
        set(value) {
            if (field == value) return
            field = value
            invalidateSelf()
        }
    private var color = idle
    private val path = Path()
    private val arc = RectF(4f, 4f, 20f, 20f)
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    /** Filled shapes with softened corners. */
    private val rounded = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.6f
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val digits = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx
    override fun isStateful() = idle != hot

    override fun onStateChange(state: IntArray): Boolean {
        val lit = state.any { it == android.R.attr.state_hovered || it == android.R.attr.state_pressed }
        val next = if (lit) hot else idle
        if (next == color) return false
        color = next
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        val unit = sizePx / 24f
        val left = bounds.exactCenterX() - sizePx / 2f
        val top = bounds.exactCenterY() - sizePx / 2f
        for (paint in listOf(solid, rounded, line, digits)) paint.color = color
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(unit, unit)
        line.strokeWidth = 2.2f
        when (glyph) {
            Glyph.PLAY -> triangle(canvas, 8.5f, 5.5f, 19f, 12f, 8.5f, 18.5f)
            Glyph.PAUSE -> {
                canvas.drawRoundRect(6.5f, 5.5f, 10.5f, 18.5f, 1.4f, 1.4f, solid)
                canvas.drawRoundRect(13.5f, 5.5f, 17.5f, 18.5f, 1.4f, 1.4f, solid)
            }
            Glyph.REPLAY -> {
                mirrored(canvas) { circling(canvas) }
                triangle(canvas, 10f, 9.2f, 15f, 12f, 10f, 14.8f)
            }
            Glyph.REWIND -> mirrored(canvas) { circling(canvas) }
            Glyph.FORWARD -> circling(canvas)
            Glyph.BACK -> {
                canvas.drawLine(19f, 12f, 5.5f, 12f, line)
                polyline(canvas, 11f, 6.5f, 5.5f, 12f, 11f, 17.5f)
            }
            Glyph.HIDE -> {
                polyline(canvas, 6f, 8f, 12f, 14f, 18f, 8f)
                canvas.drawLine(6f, 18.5f, 18f, 18.5f, line)
            }
            Glyph.CINEMA -> {
                canvas.drawRoundRect(2f, 3f, 22f, 14f, 1.5f, 1.5f, line)
                for (x in listOf(5f, 12f, 19f)) {
                    canvas.drawRoundRect(x - 2.5f, 16.5f, x + 2.5f, 21f, 1.5f, 1.5f, solid)
                }
            }
            Glyph.SETTINGS -> {
                line.strokeWidth = 2.6f
                canvas.drawCircle(12f, 12f, 5.2f, line)
                repeat(8) { tooth ->
                    canvas.save()
                    canvas.rotate(tooth * 45f, 12f, 12f)
                    canvas.drawRoundRect(10.3f, 2.4f, 13.7f, 7.4f, 0.9f, 0.9f, solid)
                    canvas.restore()
                }
            }
            Glyph.AUDIO -> {
                path.reset()
                path.moveTo(3.5f, 9.5f)
                path.lineTo(7.5f, 9.5f)
                path.lineTo(12f, 5.5f)
                path.lineTo(12f, 18.5f)
                path.lineTo(7.5f, 14.5f)
                path.lineTo(3.5f, 14.5f)
                path.close()
                canvas.drawPath(path, rounded)
                line.strokeWidth = 2f
                canvas.drawArc(11f, 8f, 19f, 16f, -45f, 90f, false, line)
                canvas.drawArc(7.5f, 4.5f, 22.5f, 19.5f, -45f, 90f, false, line)
            }
            Glyph.SUBTITLES -> {
                line.strokeWidth = 2f
                canvas.drawRoundRect(3f, 5f, 21f, 19f, 3f, 3f, line)
                canvas.drawLine(6.8f, 10.5f, 10.5f, 10.5f, line)
                canvas.drawLine(13.2f, 10.5f, 17.2f, 10.5f, line)
                canvas.drawLine(6.8f, 14.5f, 13.8f, 14.5f, line)
                canvas.drawLine(16.4f, 14.5f, 17.2f, 14.5f, line)
            }
            Glyph.CLOSE -> {
                line.strokeWidth = 2.6f
                canvas.drawLine(6.5f, 6.5f, 17.5f, 17.5f, line)
                canvas.drawLine(17.5f, 6.5f, 6.5f, 17.5f, line)
            }
        }
        canvas.restore()
        if (glyph == Glyph.REWIND || glyph == Glyph.FORWARD) {
            // Drawn at device scale so the numerals keep crisp hinting.
            digits.textSize = 7.2f * unit
            val baseline = top + 12.4f * unit - (digits.ascent() + digits.descent()) / 2
            canvas.drawText(seconds.toString(), left + 12f * unit, baseline, digits)
        }
    }

    private fun triangle(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        path.reset()
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
        path.close()
        canvas.drawPath(path, rounded)
    }

    private fun polyline(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        path.reset()
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
        canvas.drawPath(path, line)
    }

    /** A clockwise ring, open between twelve and two o'clock, with its arrow at the top. */
    private fun circling(canvas: Canvas) {
        canvas.drawArc(arc, -30f, 300f, false, line)
        triangle(canvas, 15.2f, 4f, 11.4f, 0.9f, 11.4f, 7.1f)
    }

    private inline fun mirrored(canvas: Canvas, block: () -> Unit) {
        canvas.save()
        canvas.scale(-1f, 1f, 12f, 12f)
        block()
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        for (paint in listOf(solid, rounded, line, digits)) paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(filter: ColorFilter?) {
        for (paint in listOf(solid, rounded, line, digits)) paint.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * A round icon control. It has no visible text; the glyph's label is its content description,
 * for accessibility and for tests.
 */
internal fun glyphButton(context: Context, glyph: Glyph, iconPx: Int, iconColor: Int, hotColor: Int, insetPx: Int) =
    Button(context).apply {
        text = ""
        background = InsetDrawable(GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }, insetPx)
        stateListAnimator = null
        setPadding(0, 0, 0, 0)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        foreground = GlyphDrawable(glyph, iconPx, iconColor, hotColor)
        show(glyph)
    }

/** Swaps the symbol on a [glyphButton] and keeps its announced label in step. */
internal fun Button.show(glyph: Glyph) {
    (foreground as? GlyphDrawable)?.glyph = glyph
    contentDescription = glyph.label
}

/** Sets the interval on a skip arrow and announces it, such as "−30 s". */
internal fun Button.showSkip(seconds: Int) {
    val drawable = foreground as? GlyphDrawable ?: return
    drawable.seconds = seconds
    contentDescription = (if (drawable.glyph == Glyph.REWIND) "−" else "+") + "$seconds s"
}

internal val Button.glyph: Glyph? get() = (foreground as? GlyphDrawable)?.glyph
