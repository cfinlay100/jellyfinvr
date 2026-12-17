package dev.jellyfinvr

import java.io.OutputStream
import java.nio.ByteBuffer
import okio.BufferedSource

/**
 * Jellyfin's fMP4 muxer can put a negative decode time in an unsigned version-1 tfdt
 * for encoder preroll. Media3 rejects the whole fragment before rendering a frame.
 * Clamp small negative starts in the first fragment header only. Keep payloads streaming.
 */
internal fun BufferedSource.copyForMedia3(output: OutputStream) {
    val limit = 64 * 1024L
    request(limit)
    val bytes = readByteArray(minOf(limit, buffer.size))
    val header = ByteBuffer.wrap(bytes)
    fun boxes(start: Int, end: Int, visit: (Int, Int, Int) -> Unit) {
        var offset = start
        while (end - offset >= 8) {
            val size = header.getInt(offset)
            if (size !in 8..(end - offset)) return
            visit(header.getInt(offset + 4), offset + 8, offset + size)
            offset += size
        }
    }
    var first = true
    boxes(0, bytes.size) { type, start, end ->
        if (type == 0x6d6f6f66 && first) { // moof
            first = false
            boxes(start, end) { child, from, to ->
                if (child == 0x74726166) { // traf
                    boxes(from, to) { field, pos, stop ->
                        if (field == 0x74666474 && stop - pos == 12 && header.get(pos).toInt() == 1 &&
                            header.getLong(pos + 4) in -8192L..-1L) { // tfdt
                            header.putLong(pos + 4, 0L)
                        }
                    }
                }
            }
        }
    }
    output.write(bytes)
    inputStream().copyTo(output, 64 * 1024)
}
