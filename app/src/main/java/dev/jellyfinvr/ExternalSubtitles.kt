package dev.jellyfinvr

import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Text subtitle formats both players read from a side-loaded file. */
enum class SubtitleFormat(val extension: String, val mimeType: String) {
    // The MIME types equal Media3's MimeTypes.APPLICATION_SUBRIP, TEXT_VTT and TEXT_SSA.
    SRT("srt", "application/x-subrip"),
    VTT("vtt", "text/vtt"),
    ASS("ass", "text/x-ssa"),
    SSA("ssa", "text/x-ssa"),
    ;

    companion object {
        /** The format for a Jellyfin stream codec, or null for image and other formats. */
        fun of(codec: String?): SubtitleFormat? = when (codec?.lowercase()) {
            "srt", "subrip" -> SRT
            "vtt", "webvtt" -> VTT
            "ass" -> ASS
            "ssa" -> SSA
            else -> null
        }
    }
}

/**
 * An external text subtitle the server stores beside a title's media source. Only cleaned
 * display values are kept; the server's file path and delivery URL are never read.
 */
data class ExternalSubtitle(
    val mediaSourceId: String,
    /** The stream's index in the media source, as the server numbers it. */
    val index: Int,
    val format: SubtitleFormat,
    /** A language code such as "eng" or "pt-BR", or null when the server has none. */
    val language: String?,
    val label: String,
    val isDefault: Boolean,
    val isForced: Boolean,
) {
    companion object {
        const val MAX_INDEX = 9_999
        private const val MAX_LABEL = 80
        private val LANGUAGE = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{1,8}){0,3}")

        /** Reads one entry of a media source's `MediaStreams`, or null unless it is an external text subtitle. */
        internal fun parse(mediaSourceId: String, json: JSONObject): ExternalSubtitle? {
            if (json.opt("Type") != "Subtitle" || json.opt("IsExternal") != true) return null
            if (json.opt("IsTextSubtitleStream") == false) return null
            val format = SubtitleFormat.of(json.opt("Codec") as? String) ?: return null
            val index = (json.opt("Index") as? Number)?.takeIf { it.toDouble() == it.toInt().toDouble() }?.toInt()
                ?.takeIf { it in 0..MAX_INDEX } ?: return null
            val language = (json.opt("Language") as? String)?.trim()?.takeIf { it.length <= 24 && it.matches(LANGUAGE) }
            val label = listOf("DisplayTitle", "Title").firstNotNullOfOrNull { clean(json.opt(it) as? String) }
                ?: language
                ?: "External subtitles"
            return ExternalSubtitle(mediaSourceId, index, format, language, label,
                isDefault = json.opt("IsDefault") == true, isForced = json.opt("IsForced") == true)
        }

        /** A one-line label, or null when it is blank or could be a path or URL. */
        private fun clean(text: String?): String? {
            val line = text?.map { if (Character.isISOControl(it) || Character.isWhitespace(it)) ' ' else it }
                ?.joinToString("")?.replace(Regex(" {2,}"), " ")?.trim()
            if (line.isNullOrEmpty() || line.contains('/') || line.contains('\\')) return null
            return line.take(MAX_LABEL).trim()
        }
    }
}

/** A downloaded external subtitle, ready to side-load. The file lives until its [ExternalSubtitles] is closed. */
class SubtitleFile(val subtitle: ExternalSubtitle, val file: File) {
    /** Stable track id for this title, e.g. for Media3's `SubtitleConfiguration.setId`. */
    val id: String get() = "external-${subtitle.index}"
    val mimeType: String get() = subtitle.format.mimeType
    val language: String? get() = subtitle.language
    val label: String get() = subtitle.label
    val isDefault: Boolean get() = subtitle.isDefault
    val isForced: Boolean get() = subtitle.isForced

    override fun toString() = "SubtitleFile($id, ${subtitle.format})"
}

/**
 * The external text subtitles of one playback, downloaded to private files under
 * `cacheDir/external-subtitles/<random>/` with names that carry nothing from the server.
 * Both players read them directly: Media3 as a `file://` `SubtitleConfiguration`, mpv by `sub-add`.
 *
 * Use one instance per playback and [close] it when playback stops or the source changes; that
 * deletes the files. Call [sweep] once at startup to remove what a crash left behind.
 */
class ExternalSubtitles internal constructor(cacheDir: File, private val limits: Limits) : Closeable {
    constructor(cacheDir: File) : this(cacheDir, Limits())

    internal data class Limits(
        val maxTracks: Int = 16,
        val maxBytes: Long = 4L * 1024 * 1024,
        val maxTotalBytes: Long = 24L * 1024 * 1024,
        val requestTimeoutMs: Long = 10_000,
        val deadlineMs: Long = 20_000,
    )

    private val name = UUID.randomUUID().toString()
    private val dir = File(File(cacheDir, ROOT), name)
    private val lock = Any()
    @Volatile private var closed = false
    private var started = false

    /**
     * Blocking: call it from a worker thread, at most once. Lists the external SRT, WebVTT, ASS
     * and SSA subtitles of item [itemId]'s media source [mediaSourceId] (null: the original, see
     * [JellyfinClient.externalSubtitles]) and downloads each as UTF-8. A subtitle that fails, is
     * too large, or doesn't look like its format is left out. Network and server failures never
     * throw: the result is just shorter, or empty. After [close], or if it is closed meanwhile,
     * nothing is kept and the result is empty.
     *
     * At most [Limits.maxTracks] subtitles, [Limits.maxBytes] each and [Limits.maxTotalBytes] in
     * all; each request may take [Limits.requestTimeoutMs] and the whole load [Limits.deadlineMs].
     */
    fun load(client: JellyfinClient, account: Account, itemId: String, mediaSourceId: String? = null): List<SubtitleFile> {
        synchronized(lock) {
            check(!started) { "Already loaded" }
            started = true
            if (closed) return emptyList()
            live += name
        }
        val start = System.nanoTime()
        fun remainingMs() = limits.deadlineMs - (System.nanoTime() - start) / 1_000_000
        val listed = try {
            client.externalSubtitles(account, itemId, mediaSourceId, timeoutMs = limits.requestTimeoutMs)
        } catch (_: IOException) {
            return emptyList()
        }
        val files = mutableListOf<SubtitleFile>()
        var total = 0L
        for (subtitle in listed.take(limits.maxTracks)) {
            val budget = minOf(limits.maxBytes, limits.maxTotalBytes - total)
            val timeout = minOf(limits.requestTimeoutMs, remainingMs())
            if (closed || budget <= 0 || timeout <= 0) break
            val bytes = try {
                client.subtitle(account, itemId, subtitle, budget, timeout)
            } catch (e: IOException) {
                if (e.message == JellyfinClient.SESSION_EXPIRED) break
                continue
            }
            val text = SubtitleText.normalize(bytes, subtitle.format) ?: continue
            val data = text.toByteArray(Charsets.UTF_8)
            if (data.size > limits.maxBytes) continue
            synchronized(lock) {
                if (closed) return emptyList()
                try {
                    if (files.isEmpty()) createPrivateDir()
                    val file = File(dir, "${files.size}.${subtitle.format.extension}")
                    file.writeBytes(data)
                    restrict(file)
                    files += SubtitleFile(subtitle, file)
                    total += maxOf(bytes.size, data.size).toLong()
                } catch (_: IOException) {
                    // A full or unwritable cache only costs this subtitle.
                }
            }
        }
        synchronized(lock) {
            if (closed) return emptyList()
        }
        return files
    }

    /** Deletes the files. Safe from any thread and more than once; a running [load] stops early. */
    override fun close() {
        synchronized(lock) {
            closed = true
            dir.deleteRecursively()
            live -= name
        }
    }

    private fun createPrivateDir() {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Can't create subtitle folder")
        restrict(dir)
    }

    /** Owner-only access; the app's cache is already private, this keeps it so if it ever isn't. */
    private fun restrict(file: File) {
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        if (file.isDirectory) {
            file.setExecutable(false, false)
            file.setExecutable(true, true)
        }
    }

    companion object {
        internal const val ROOT = "external-subtitles"
        private val live = ConcurrentHashMap.newKeySet<String>()

        /** Deletes subtitle files left by earlier runs; the open sessions of this process are kept. */
        fun sweep(cacheDir: File) {
            File(cacheDir, ROOT).listFiles()?.forEach { if (it.name !in live) it.deleteRecursively() }
        }
    }
}

/** Decoding and checks for downloaded subtitle text. */
internal object SubtitleText {
    private val UTF_16LE = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    private val UTF_16BE = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
    private val UTF_8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val LEGACY: Charset = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)

    /**
     * The subtitle as text without a byte order mark, or null when it is empty, binary, or doesn't
     * look like [format] (for example an HTML error page). Text that isn't UTF-8 or UTF-16 with a
     * byte order mark is read as Windows-1252, the usual encoding of older subtitle files.
     */
    fun normalize(bytes: ByteArray, format: SubtitleFormat): String? {
        val text = when {
            bytes.startsWith(UTF_8) -> strict(bytes, 3, Charsets.UTF_8)
            bytes.startsWith(UTF_16LE) -> strict(bytes, 2, Charsets.UTF_16LE)
            bytes.startsWith(UTF_16BE) -> strict(bytes, 2, Charsets.UTF_16BE)
            else -> strict(bytes, 0, Charsets.UTF_8) ?: String(bytes, LEGACY)
        }?.removePrefix("\uFEFF") ?: return null
        if (text.any { it < ' ' && it != '\t' && it != '\n' && it != '\r' && it != '\u000C' }) return null
        val head = text.trimStart()
        if (head.isEmpty() || head.startsWith("<")) return null
        val ok = when (format) {
            SubtitleFormat.SRT -> text.contains("-->")
            SubtitleFormat.VTT -> head.startsWith("WEBVTT") && text.contains("-->")
            SubtitleFormat.ASS, SubtitleFormat.SSA -> text.contains("[Events]", ignoreCase = true)
        }
        return if (ok) text else null
    }

    private fun ByteArray.startsWith(prefix: ByteArray) =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun strict(bytes: ByteArray, offset: Int, charset: Charset): String? = try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
