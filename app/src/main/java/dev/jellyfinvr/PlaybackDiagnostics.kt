package dev.jellyfinvr

import android.media.MediaFormat
import androidx.media3.common.C
import java.util.Locale

/**
 * Fixed names for what a player reports about colour, codecs and audio output, shared by the
 * status text and the measurements. Nothing here carries titles, paths or free text from a source.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object VideoColor {
    enum class Transfer(val label: String) { SDR("SDR"), PQ("PQ"), HLG("HLG"), LINEAR("linear"), OTHER("other") }
    enum class Primaries(val label: String) { BT709("BT.709"), BT601("BT.601"), BT2020("BT.2020"), OTHER("other") }

    /** Media3 `C.COLOR_TRANSFER_*`; unset is null. */
    fun media3Transfer(value: Int?): Transfer? = when (value) {
        null, -1 -> null
        C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_SRGB, C.COLOR_TRANSFER_GAMMA_2_2 -> Transfer.SDR
        C.COLOR_TRANSFER_ST2084 -> Transfer.PQ
        C.COLOR_TRANSFER_HLG -> Transfer.HLG
        C.COLOR_TRANSFER_LINEAR -> Transfer.LINEAR
        else -> Transfer.OTHER
    }

    /** Media3 `C.COLOR_SPACE_*`; unset is null. */
    fun media3Primaries(value: Int?): Primaries? = when (value) {
        null, -1 -> null
        C.COLOR_SPACE_BT709 -> Primaries.BT709
        C.COLOR_SPACE_BT601 -> Primaries.BT601
        C.COLOR_SPACE_BT2020 -> Primaries.BT2020
        else -> Primaries.OTHER
    }

    /** A decoder's output `MediaFormat.KEY_COLOR_TRANSFER`; absent is null. */
    fun codecTransfer(value: Int?): Transfer? = when (value) {
        null, 0 -> null
        MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> Transfer.SDR
        MediaFormat.COLOR_TRANSFER_ST2084 -> Transfer.PQ
        MediaFormat.COLOR_TRANSFER_HLG -> Transfer.HLG
        MediaFormat.COLOR_TRANSFER_LINEAR -> Transfer.LINEAR
        else -> Transfer.OTHER
    }

    /** A decoder's output `MediaFormat.KEY_COLOR_STANDARD`; absent is null. */
    fun codecPrimaries(value: Int?): Primaries? = when (value) {
        null, 0 -> null
        MediaFormat.COLOR_STANDARD_BT709 -> Primaries.BT709
        MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> Primaries.BT601
        MediaFormat.COLOR_STANDARD_BT2020 -> Primaries.BT2020
        else -> Primaries.OTHER
    }

    /** libmpv's `gamma` names, e.g. `video-params/gamma`. */
    fun mpvTransfer(name: String?): Transfer? = when (name?.lowercase(Locale.ROOT)) {
        null, "", "auto" -> null
        "bt.1886", "srgb", "gamma1.8", "gamma2.0", "gamma2.2", "gamma2.4", "gamma2.6", "gamma2.8", "prophoto", "st428" -> Transfer.SDR
        "pq" -> Transfer.PQ
        "hlg" -> Transfer.HLG
        "linear" -> Transfer.LINEAR
        else -> Transfer.OTHER
    }

    /** libmpv's `primaries` names, e.g. `video-params/primaries`. */
    fun mpvPrimaries(name: String?): Primaries? = when (name?.lowercase(Locale.ROOT)) {
        null, "", "auto" -> null
        "bt.709" -> Primaries.BT709
        "bt.601-525", "bt.601-625", "bt.470m" -> Primaries.BT601
        "bt.2020" -> Primaries.BT2020
        else -> Primaries.OTHER
    }
}

/** Dolby Vision profiles and whether a regular decoder may show them. */
internal object DolbyVision {
    private val CODECS = Regex("^(dvhe|dvh1|dvav|dva1|dav1)\\.(\\d{1,2})(\\.|$)", RegexOption.IGNORE_CASE)

    /** The profile in an RFC 6381 codecs string ("dvhe.08.06" is 8), or null. */
    fun profile(codecs: String?): Int? = codecs?.split(',')?.firstNotNullOfOrNull {
        CODECS.find(it.trim())?.groupValues?.get(2)?.toIntOrNull()
    }

    /**
     * Whether the base layer alone gives correct colours on a decoder without Dolby Vision.
     * Profiles 1, 3 and 5 have no compatible base layer: decoded as plain HEVC or AVC they show
     * green and purple pictures. Profile 10 is safe only when the stream also signals a regular
     * [transfer] (10.1, 10.2, 10.4); 10.0 has none.
     */
    fun hasCompatibleBaseLayer(profile: Int, transfer: VideoColor.Transfer?): Boolean = when (profile) {
        1, 3, 5 -> false
        10 -> transfer == VideoColor.Transfer.SDR || transfer == VideoColor.Transfer.PQ || transfer == VideoColor.Transfer.HLG
        else -> true
    }
}

/** What happened to an HDR picture on its way to the headset's SDR panel. */
internal enum class HdrMapping {
    /** SDR source (including server conversions): nothing to map, so nothing is mapped twice. */
    NOT_NEEDED,
    /** The output was confirmed SDR with BT.709 primaries. */
    MAPPED,
    /** The output was confirmed SDR but keeps BT.2020 primaries, so colours look muted. */
    MAPPED_WIDE_GAMUT,
    /** HDR reached the SDR surface unmapped: washed-out picture. */
    UNMAPPED,
    /** Mapping was requested but the output wasn't reported. */
    UNVERIFIED;

    val label get() = name.lowercase(Locale.ROOT)

    companion object {
        fun of(source: VideoColor.Transfer?, outputTransfer: VideoColor.Transfer?, outputPrimaries: VideoColor.Primaries?): HdrMapping? =
            when {
                source == null -> null
                source != VideoColor.Transfer.PQ && source != VideoColor.Transfer.HLG -> NOT_NEEDED
                outputTransfer == VideoColor.Transfer.PQ || outputTransfer == VideoColor.Transfer.HLG -> UNMAPPED
                outputTransfer != VideoColor.Transfer.SDR -> UNVERIFIED
                outputPrimaries == VideoColor.Primaries.BT2020 -> MAPPED_WIDE_GAMUT
                else -> MAPPED
            }

        /** One status line, e.g. "colour PQ BT.2020 → SDR BT.709 by decoder". */
        fun describe(
            source: VideoColor.Transfer?, primaries: VideoColor.Primaries?, dolbyVision: Int?,
            outputTransfer: VideoColor.Transfer?, outputPrimaries: VideoColor.Primaries?, mapper: String,
        ): String {
            val vision = dolbyVision?.let {
                if (DolbyVision.hasCompatibleBaseLayer(it, source)) "Dolby Vision $it base layer · "
                else "Dolby Vision $it, no compatible base layer · "
            }.orEmpty()
            val input = listOfNotNull(source?.label, primaries?.label).joinToString(" ").ifEmpty { "unsignalled" }
            val output = listOfNotNull(outputTransfer?.label, outputPrimaries?.label).joinToString(" ")
            return "colour $vision" + when (of(source, outputTransfer, outputPrimaries)) {
                null -> input
                NOT_NEEDED -> "$input · no mapping needed"
                MAPPED -> "$input → $output by $mapper"
                MAPPED_WIDE_GAMUT -> "$input → $output by $mapper; colours may look muted"
                UNMAPPED -> "$input reaches the screen unmapped; use Compatibility"
                UNVERIFIED -> "$input → SDR requested from $mapper, output unreported"
            }
        }
    }
}

/** Codec and audio output names as fixed tokens. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object MediaNames {
    /** A MIME type or FFmpeg codec name as a short family; unrecognised codecs are "other". */
    fun codec(name: String?): String? {
        val value = name?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return when (value) {
            "video/avc", "h264" -> "h264"
            "video/hevc", "hevc", "h265" -> "hevc"
            "video/av01", "av1" -> "av1"
            "video/x-vnd.on2.vp9", "vp9" -> "vp9"
            "video/x-vnd.on2.vp8", "vp8" -> "vp8"
            "video/dolby-vision" -> "dolby_vision"
            "video/mpeg2", "mpeg2video" -> "mpeg2"
            "video/mp4v-es", "mpeg4" -> "mpeg4"
            "audio/mp4a-latm", "aac" -> "aac"
            "audio/ac3", "ac3" -> "ac3"
            "audio/eac3", "audio/eac3-joc", "eac3" -> "eac3"
            "audio/vnd.dts", "dts", "dca" -> "dts"
            "audio/vnd.dts.hd", "audio/vnd.dts.uhd" -> "dts_hd"
            "audio/true-hd", "truehd", "mlp" -> "truehd"
            "audio/flac", "flac" -> "flac"
            "audio/opus", "opus" -> "opus"
            "audio/mpeg", "mp3" -> "mp3"
            "audio/vorbis", "vorbis" -> "vorbis"
            "audio/raw" -> "pcm"
            else -> if (value.startsWith("pcm_")) "pcm" else "other"
        }
    }

    /** Media3's AudioTrack encoding: PCM by sample format, or compressed audio passed on as is. */
    fun media3Encoding(encoding: Int, offload: Boolean = false): String = when (encoding) {
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> "pcm_16"
        C.ENCODING_PCM_8BIT -> "pcm_8"
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> "pcm_24"
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> "pcm_32"
        C.ENCODING_PCM_FLOAT -> "pcm_float"
        C.ENCODING_AC3, C.ENCODING_E_AC3, C.ENCODING_E_AC3_JOC, C.ENCODING_AC4, C.ENCODING_DTS,
        C.ENCODING_DTS_HD, C.ENCODING_DTS_UHD_P2, C.ENCODING_DOLBY_TRUEHD, C.ENCODING_MP3, C.ENCODING_AAC_LC,
        C.ENCODING_AAC_HE_V1, C.ENCODING_AAC_HE_V2, C.ENCODING_AAC_XHE, C.ENCODING_AAC_ELD, C.ENCODING_OPUS ->
            if (offload) "offload" else "passthrough"
        else -> "other"
    }

    /** libmpv's `audio-out-params/format`; S/PDIF formats are passthrough. */
    fun mpvEncoding(format: String?): String? = when (format?.lowercase(Locale.ROOT)) {
        null, "" -> null
        "s16", "s16p" -> "pcm_16"
        "u8", "u8p" -> "pcm_8"
        "s24" -> "pcm_24"
        "s32", "s32p" -> "pcm_32"
        "float", "floatp" -> "pcm_float"
        else -> if (format.lowercase(Locale.ROOT).startsWith("spdif")) "passthrough" else "other"
    }

    /** "PCM 16-bit", "passthrough" and so on, for the status text. */
    fun encodingLabel(encoding: String?): String = when (encoding) {
        null -> "?"
        "pcm_float" -> "PCM float"
        "passthrough", "offload", "other" -> encoding
        else -> "PCM ${encoding.removePrefix("pcm_")}-bit"
    }
}

/** "23.976 fps", or "— fps" when unknown. */
internal fun fpsLabel(fps: Float?): String =
    fps?.let { String.format(Locale.ROOT, if (it % 1f == 0f) "%.0f fps" else "%.3f fps", it) } ?: "— fps"
