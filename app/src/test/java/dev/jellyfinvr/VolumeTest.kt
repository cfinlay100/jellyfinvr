package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeTest {
    @Test fun gainMatchesMpvsCubicScaleWithoutBoost() {
        assertEquals(1f, Volume.gain(100), 0f)
        assertEquals(0.125f, Volume.gain(50), 1e-6f)
        assertEquals(0f, Volume.gain(0), 0f)
        assertEquals(1f, Volume.gain(150), 0f)
        assertEquals(0f, Volume.gain(-5), 0f)
    }

    @Test fun labelsSayPercentOrMuted() {
        assertEquals("65%", Volume.label(65))
        assertEquals("Muted", Volume.label(0))
        assertEquals("100%", Volume.label(130))
    }
}
