package dev.jellyfinvr

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat

/**
 * The video formats this headset decodes in hardware, under the codec names Jellyfin uses.
 * Anything outside this list is left to the server to convert, so the headset never falls back
 * to decoding video on its CPU.
 */
class HardwareDecoders(val codecs: List<Codec>) {
    data class Codec(val name: String, val maxWidth: Int, val maxHeight: Int, val tenBit: Boolean)

    /** One hardware decoder as Android describes it. */
    internal data class Decoder(val mime: String, val maxWidth: Int, val maxHeight: Int, val profiles: List<Int>)

    companion object {
        private val NAMES = linkedMapOf(
            MediaFormat.MIMETYPE_VIDEO_AVC to "h264",
            MediaFormat.MIMETYPE_VIDEO_HEVC to "hevc",
            MediaFormat.MIMETYPE_VIDEO_AV1 to "av1",
            MediaFormat.MIMETYPE_VIDEO_VP9 to "vp9",
            MediaFormat.MIMETYPE_VIDEO_VP8 to "vp8",
            MediaFormat.MIMETYPE_VIDEO_MPEG2 to "mpeg2video",
            MediaFormat.MIMETYPE_VIDEO_MPEG4 to "mpeg4",
        )

        /** Profiles that mean the decoder takes 10-bit video. H.264 High 10 is left out on purpose. */
        private val TEN_BIT = mapOf(
            MediaFormat.MIMETYPE_VIDEO_HEVC to setOf(CodecProfileLevel.HEVCProfileMain10),
            MediaFormat.MIMETYPE_VIDEO_AV1 to setOf(CodecProfileLevel.AV1ProfileMain10),
            MediaFormat.MIMETYPE_VIDEO_VP9 to setOf(CodecProfileLevel.VP9Profile2),
        )

        /** Merges decoders of the same codec, keeping the largest size and any 10-bit support. */
        internal fun of(decoders: List<Decoder>): HardwareDecoders = HardwareDecoders(
            NAMES.mapNotNull { (mime, name) ->
                val matching = decoders.filter { it.mime.equals(mime, ignoreCase = true) && it.maxWidth > 0 && it.maxHeight > 0 }
                if (matching.isEmpty()) null else Codec(
                    name,
                    matching.maxOf { it.maxWidth },
                    matching.maxOf { it.maxHeight },
                    matching.any { decoder -> decoder.profiles.any { it in TEN_BIT[mime].orEmpty() } },
                )
            })

        /** Read once per process; the decoders don't change while the app runs. */
        val device: HardwareDecoders by lazy {
            of(MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.isHardwareAccelerated && !it.isAlias }
                .flatMap { info ->
                    info.supportedTypes.filter { it.lowercase() in NAMES }.mapNotNull { type ->
                        runCatching {
                            val caps = info.getCapabilitiesForType(type)
                            val video = caps.videoCapabilities ?: return@runCatching null
                            Decoder(type.lowercase(), video.supportedWidths.upper, video.supportedHeights.upper,
                                caps.profileLevels.map { it.profile })
                        }.getOrNull()
                    }
                })
        }
    }
}
