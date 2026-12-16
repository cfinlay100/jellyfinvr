package dev.jellyfinvr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** One preview still: a cell cut from a trickplay tile, or a chapter's own still. */
internal sealed class PreviewFrame {
    data class Tile(val tile: Int, val cell: Rect) : PreviewFrame()
    data class ChapterStill(val image: ChapterImage) : PreviewFrame()
}

internal object PreviewFrames {
    /**
     * The still for [positionMs]: trickplay when the title has it, since it follows every
     * second; otherwise the still of the chapter playing then. Null when there is none.
     */
    fun at(positionMs: Long, chapters: List<Chapter>, trickplay: Trickplay?): PreviewFrame? {
        if (trickplay != null) return tile(trickplay, positionMs)
        return chapters.getOrNull(ChapterUi.current(chapters, positionMs))?.image?.let { PreviewFrame.ChapterStill(it) }
    }

    fun tile(trickplay: Trickplay, positionMs: Long): PreviewFrame.Tile {
        val still = (positionMs.coerceAtLeast(0) / trickplay.intervalMs).coerceAtMost(trickplay.count - 1L).toInt()
        val cell = still % trickplay.perTile
        val left = cell % trickplay.tileWidth * trickplay.width
        val top = cell / trickplay.tileWidth * trickplay.height
        return PreviewFrame.Tile(still / trickplay.perTile, Rect(left, top, left + trickplay.width, top + trickplay.height))
    }
}

/** Fetches preview images for one title. Blocking; [PreviewLoader] calls it from its worker. */
internal interface PreviewSource {
    /** The chapter still, or null when the server has none. */
    fun chapter(image: ChapterImage): ByteArray?
    /** Trickplay tile [index], or null when the server has none. */
    fun tile(index: Int): ByteArray?
}

/** Stills from the signed-in server; the client sends the token in a header, never the URL. */
internal class ServerPreviews(
    private val account: Account,
    private val itemId: String,
    private val trickplay: Trickplay?,
) : PreviewSource {
    private val client by lazy { JellyfinClient(account.server, account.deviceId) }
    override fun chapter(image: ChapterImage) = client.chapterImage(account, itemId, image)
    override fun tile(index: Int) = trickplay?.let { client.trickplayTile(account, itemId, it, index) }
}

/**
 * Loads preview stills for one title on a single worker thread, one request at a time.
 *
 * The timeline asks on [Channel.SCRUB]: only its newest request is kept, and an answer it no
 * longer wants is dropped. The chapter list asks on [Channel.LIST]. Decoded stills and fetched
 * tiles are kept in small caches; a missing image is remembered and simply shows nothing. After
 * a few failed requests in a row, or [MAX_REQUESTS] in all, the loader stops asking the server.
 * Call [load], [cancel] and [close] on the main thread; answers arrive there too.
 */
internal class PreviewLoader(
    private val source: PreviewSource,
    worker: Executor? = null,
    private val deliver: (Runnable) -> Unit = Handler(Looper.getMainLooper())::post,
    private val decode: (ByteArray, Rect?) -> Bitmap? = PreviewDecoder::decode,
) {
    enum class Channel { SCRUB, LIST }

    private class Pending(val frame: PreviewFrame, val channel: Channel, val token: Int, val show: (Bitmap?) -> Unit)

    private val owned: ExecutorService? = if (worker == null) Executors.newSingleThreadExecutor { task ->
        Thread(task, "preview-stills").apply { isDaemon = true }
    } else null
    private val worker: Executor = worker ?: owned!!
    private val lock = Any()
    /** Guarded by [lock]. */
    private val queue = ArrayDeque<Pending>()
    private var draining = false
    /** Main thread only. A channel's answers count only while its token is unchanged. */
    private val tokens = IntArray(Channel.entries.size)
    private val stills = object : LruCache<PreviewFrame, Bitmap>(STILL_BYTES) {
        override fun sizeOf(key: PreviewFrame, value: Bitmap) = value.allocationByteCount
    }
    private val tiles = object : LruCache<Int, ByteArray>(TILE_BYTES) {
        override fun sizeOf(key: Int, value: ByteArray) = value.size
    }
    /** Images the server doesn't have: a tile number or a [ChapterImage]. */
    private val missing: MutableSet<Any> = java.util.Collections.synchronizedSet(HashSet())
    @Volatile private var closed = false
    @Volatile private var disabled = false
    /** Worker only. */
    private var requests = 0
    private var failures = 0

    /** Requests made so far; tests check the loader stays within its budget. */
    internal val requestCount get() = requests

    /**
     * Shows the still for [frame] through [show]: at once when it is cached, otherwise once it
     * is loaded, or with null when there is none. A newer [Channel.SCRUB] request, [cancel] or
     * [close] means [show] is never called for this one.
     */
    fun load(frame: PreviewFrame, channel: Channel, show: (Bitmap?) -> Unit) {
        if (channel == Channel.SCRUB) cancel(Channel.SCRUB)
        if (closed || disabled || key(frame) in missing) return show(null)
        stills.get(frame)?.let { return show(it) }
        val pending = Pending(frame, channel, tokens[channel.ordinal], show)
        synchronized(lock) {
            // The timeline jumps ahead of the list, which waits its turn.
            if (channel == Channel.SCRUB) queue.addFirst(pending) else {
                if (queue.size >= MAX_QUEUE) return show(null)
                queue.addLast(pending)
            }
            if (draining) return
            draining = true
        }
        worker.execute(::drain)
    }

    /** Drops waiting requests on [channel] and any answer still on its way. */
    fun cancel(channel: Channel) {
        tokens[channel.ordinal]++
        synchronized(lock) { queue.removeAll { it.channel == channel } }
    }

    fun close() {
        closed = true
        Channel.entries.forEach(::cancel)
        owned?.shutdownNow()
        stills.evictAll()
        tiles.evictAll()
    }

    private fun drain() {
        while (true) {
            val next = synchronized(lock) {
                queue.removeFirstOrNull().also { if (it == null) draining = false }
            } ?: return
            val still = if (closed) null else still(next.frame)
            deliver(Runnable {
                if (!closed && tokens[next.channel.ordinal] == next.token) next.show(still)
            })
        }
    }

    private fun still(frame: PreviewFrame): Bitmap? {
        stills.get(frame)?.let { return it }
        val key = key(frame)
        if (disabled || key in missing) return null
        val bytes = when (frame) {
            is PreviewFrame.ChapterStill -> fetch(key) { source.chapter(frame.image) }
            is PreviewFrame.Tile -> tiles.get(frame.tile)
                ?: fetch(key) { source.tile(frame.tile) }?.also { tiles.put(frame.tile, it) }
        } ?: return null
        val region = (frame as? PreviewFrame.Tile)?.cell
        val bitmap = try {
            decode(bytes, region)
        } catch (_: RuntimeException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        if (bitmap == null) {
            // A tile can still hold other good cells; an undecodable chapter still won't change.
            if (frame is PreviewFrame.ChapterStill) remember(key)
            return null
        }
        stills.put(frame, bitmap)
        return bitmap
    }

    private fun fetch(key: Any, request: () -> ByteArray?): ByteArray? {
        if (requests >= MAX_REQUESTS) {
            disabled = true
            return null
        }
        requests++
        return try {
            request().also {
                failures = 0
                if (it == null) remember(key)
            }
        } catch (_: IOException) {
            if (++failures >= MAX_FAILURES) disabled = true
            null
        } catch (_: RuntimeException) {
            remember(key)
            null
        }
    }

    private fun remember(key: Any) {
        if (missing.size < MAX_MISSING) missing += key
    }

    private fun key(frame: PreviewFrame): Any = when (frame) {
        is PreviewFrame.Tile -> frame.tile
        is PreviewFrame.ChapterStill -> frame.image
    }

    internal companion object {
        const val STILL_BYTES = 8 * 1024 * 1024
        const val TILE_BYTES = 6 * 1024 * 1024
        const val MAX_QUEUE = 64
        const val MAX_REQUESTS = 400
        const val MAX_FAILURES = 3
        const val MAX_MISSING = 1024
    }
}

/** Decodes preview images no wider than about [TARGET_WIDTH], refusing oversized ones. */
internal object PreviewDecoder {
    private const val TARGET_WIDTH = JellyfinClient.PREVIEW_WIDTH
    private const val MAX_EDGE = 8192
    private const val FALLBACK_PIXELS = 2_000_000L

    fun decode(bytes: ByteArray, region: Rect?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0 || width > MAX_EDGE || height > MAX_EDGE) return null
        if (region == null) {
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample(width) })
        }
        val cell = Rect(region)
        if (!cell.intersect(0, 0, width, height) || cell.isEmpty) return null
        return cut(bytes, cell) ?: shrinkAndCut(bytes, cell, width, height)
    }

    /** Decodes only [cell] of the tile. */
    private fun cut(bytes: ByteArray, cell: Rect): Bitmap? {
        val decoder: BitmapRegionDecoder? = try {
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
        } catch (_: java.io.IOException) {
            null
        }
        decoder ?: return null
        return try {
            decoder.decodeRegion(cell, BitmapFactory.Options().apply { inSampleSize = sample(cell.width()) })
        } finally {
            decoder.recycle()
        }
    }

    /** Without a region decoder: the whole tile, shrunk to at most [FALLBACK_PIXELS], then cropped. */
    private fun shrinkAndCut(bytes: ByteArray, cell: Rect, width: Int, height: Int): Bitmap? {
        var sample = 1
        while (width.toLong() / sample * (height / sample) > FALLBACK_PIXELS) sample *= 2
        val whole = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = whole.width.toFloat() / width
        val left = (cell.left * scale).toInt().coerceIn(0, whole.width - 1)
        val top = (cell.top * scale).toInt().coerceIn(0, whole.height - 1)
        val w = (cell.width() * scale).toInt().coerceIn(1, whole.width - left)
        val h = (cell.height() * scale).toInt().coerceIn(1, whole.height - top)
        return Bitmap.createBitmap(whole, left, top, w, h).also { if (it !== whole) whole.recycle() }
    }

    private fun sample(width: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= TARGET_WIDTH) sample *= 2
        return sample
    }
}

/** A still fitted into its bounds on a dark, rounded backing; an empty backing without one. */
internal class StillDrawable(private val radius: Float, var still: Bitmap? = null) : Drawable() {
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DeckStyle.INK }
    private val image = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val target = RectF()
    private val box = RectF()

    override fun draw(canvas: Canvas) {
        box.set(bounds)
        clip.reset()
        clip.addRoundRect(box, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawRect(box, backing)
        still?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }?.let { bitmap ->
            val scale = minOf(box.width() / bitmap.width, box.height() / bitmap.height)
            val w = bitmap.width * scale
            val h = bitmap.height * scale
            target.set(box.centerX() - w / 2, box.centerY() - h / 2, box.centerX() + w / 2, box.centerY() + h / 2)
            canvas.drawBitmap(bitmap, null, target, image)
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        image.alpha = alpha
        backing.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) {
        image.colorFilter = filter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** What the timeline shows while it is dragged. */
internal interface ScrubPreview {
    /** Shows the still for [positionMs] through [show], or null when there is none. */
    fun still(positionMs: Long, show: (Bitmap?) -> Unit)
    /** The chapter playing at [positionMs], if it has a name. */
    fun caption(positionMs: Long): String?
    fun cancel()
}
