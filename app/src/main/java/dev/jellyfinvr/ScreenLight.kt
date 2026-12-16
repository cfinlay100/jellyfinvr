package dev.jellyfinvr

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface

/** Linear light reflected from three edges of the visible picture. */
internal data class ScreenLight(val left: Rgb, val top: Rgb, val right: Rgb) {
    fun tint(part: CinemaPart): CinemaPart {
        val light = when (part.name) {
            "ceiling" -> top
            else -> if (part.name.startsWith("wall ") || part.name.startsWith("panel ") ||
                part.name.startsWith("glow ")) {
                if (part.centre.x < 0) left else right
            } else return part
        }
        val c = part.color
        return part.copy(color = Rgb(c.r + light.r, c.g + light.g, c.b + light.b).clamped())
    }

    /** Bound each step, even for a white flash, and taper towards a steady colour. */
    fun advance(target: ScreenLight, level: Int): ScreenLight {
        val scale = level.coerceIn(0, 100) * .0014f
        fun step(a: Float, b: Float) = a + ((b * scale - a) * .25f).coerceIn(-.018f, .018f)
        fun mix(a: Rgb, b: Rgb) = Rgb(step(a.r,b.r), step(a.g,b.g), step(a.b,b.b))
        return ScreenLight(mix(left,target.left), mix(top,target.top), mix(right,target.right))
    }

    companion object {
        const val W = 32
        const val H = 18
        private val black = Rgb(0f,0f,0f)
        val DARK = ScreenLight(black, black, black)
        private val linear = FloatArray(256) { (it / 255f) * (it / 255f) }

        fun sample(pixels: IntArray, crop: Crop): ScreenLight {
            val x = (crop.horizontal * W).toInt().coerceIn(0, W/2 - 1)
            val y = (crop.vertical * H).toInt().coerceIn(0, H/2 - 1)
            fun average(xs: IntRange, ys: IntRange): Rgb {
                var red = 0f
                var green = 0f
                var blue = 0f
                var n = 0
                for (row in ys) for (col in xs) {
                    val pixel = pixels[row * W + col]
                    red += linear[pixel shr 16 and 255]
                    green += linear[pixel shr 8 and 255]
                    blue += linear[pixel and 255]
                    n++
                }
                return Rgb(red/n, green/n, blue/n)
            }
            val rows = y until H-y
            return ScreenLight(average(x..x+1, rows), average(x until W-x, y..y+1),
                average(W-x-2 until W-x, rows))
        }
    }
}

/** One tiny copy in flight. Never read the room, the system display or the camera. */
internal class ScreenLightSampler(
    private val playing: () -> Boolean,
    private val surface: () -> Surface?,
    private val crop: () -> Crop,
    private val paint: (ScreenLight?) -> Unit,
    private val unavailable: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker by lazy { HandlerThread("cinema-light").apply { start() } }
    private val buffer by lazy { Bitmap.createBitmap(ScreenLight.W, ScreenLight.H, Bitmap.Config.ARGB_8888) }
    private val pixels = IntArray(ScreenLight.W * ScreenLight.H)
    private var level = 0
    private var generation = 0
    private var busy = false
    private var failures = 0
    private var light = ScreenLight.DARK
    private var closed = false
    private var started = false
    private val tick = Runnable { copy() }

    fun set(value: Int) {
        if (closed || value == level) return
        generation++
        level = value
        main.removeCallbacks(tick)
        failures = 0
        if (value == 0) {
            light = ScreenLight.DARK
            paint(null)
        } else main.post(tick)
    }

    private fun copy() {
        if (closed || level == 0) return
        val src = surface()
        if (!playing() && light != ScreenLight.DARK) {
            light = ScreenLight.DARK
            paint(null)
        }
        if (!playing() || src == null || !src.isValid || busy) {
            main.postDelayed(tick, 250)
            return
        }
        val id = generation
        val region = crop()
        busy = true
        started = true
        val handler = Handler(worker.looper)
        fun finish(sample: ScreenLight?, waiting: Boolean = false) {
            main.post {
                busy = false
                if (generation != id || closed) return@post
                if (surface() === src && playing()) {
                    if (sample != null) {
                        failures = 0
                        light = light.advance(sample, level)
                        paint(light)
                    } else if (!waiting && ++failures >= 5) {
                        paint(null)
                        unavailable()
                        return@post
                    }
                }
                main.postDelayed(tick, 200)
            }
        }
        handler.post {
            try {
                PixelCopy.request(src, buffer, { result ->
                    if (result == PixelCopy.SUCCESS) {
                        buffer.getPixels(pixels, 0, ScreenLight.W, 0, 0, ScreenLight.W, ScreenLight.H)
                        finish(ScreenLight.sample(pixels, region))
                    } else finish(null, result == PixelCopy.ERROR_SOURCE_NO_DATA)
                }, handler)
            } catch (_: RuntimeException) {
                finish(null)
            }
        }
    }

    fun close() {
        closed = true
        main.removeCallbacks(tick)
        if (started) worker.quitSafely()
    }
}
