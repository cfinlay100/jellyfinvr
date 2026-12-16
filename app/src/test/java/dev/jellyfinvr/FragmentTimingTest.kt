package dev.jellyfinvr

import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class FragmentTimingTest {
    private fun box(type: String, data: ByteArray) =
        Buffer().writeInt(data.size + 8).writeUtf8(type).write(data).readByteArray()
    private fun time(value: Long, version: Int = 1) =
        box("tfdt", Buffer().writeInt(version shl 24).writeLong(value).readByteArray())
    private fun fragment(value: Long) = box("moof", box("traf", time(value)) + box("traf", time(48000)))
    private fun relay(bytes: ByteArray) = ByteArrayOutputStream().also {
        Buffer().write(bytes).copyForMedia3(it)
    }.toByteArray()

    @Test fun fixesJellyfinPrerollWithoutChangingMediaBytesOrFollowingFragments() {
        val prefix = box("styp", ByteArray(12))
        val rest = box("mdat", time(-2048)) + fragment(-1) + ByteArray(180000) { it.toByte() }
        assertArrayEquals(prefix + fragment(0) + rest, relay(prefix + fragment(-2048) + rest))
    }

    @Test fun leavesOtherDataAlone() {
        for (data in listOf(fragment(0), fragment(431), fragment(Long.MIN_VALUE),
            box("moof", box("traf", time(-2048, 0))), fragment(-1).dropLast(1).toByteArray(),
            box("mdat", fragment(-1)), ByteArray(0), Buffer().writeInt(Int.MAX_VALUE).writeUtf8("moof").readByteArray())) {
            assertArrayEquals(data, relay(data))
        }
    }
}
