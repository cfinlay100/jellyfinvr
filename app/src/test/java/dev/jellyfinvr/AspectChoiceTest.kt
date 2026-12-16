package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AspectChoiceTest {
    @Test fun originalFollowsTheSourceAndOthersForceTheirRatio() {
        assertEquals(2.4f, AspectChoice.ORIGINAL.applied(2.4f), 0f)
        assertEquals(16f / 9f, AspectChoice.WIDE.applied(4f / 3f), 0f)
        assertEquals(2.39f, AspectChoice.SCOPE.applied(16f / 9f), 0f)
        assertEquals(4f / 3f, AspectChoice.CLASSIC.applied(16f / 9f), 0f)
    }

    @Test fun savedKeysRestoreAndUnknownOnesFallBack() {
        AspectChoice.values().forEach { assertEquals(it, AspectChoice.restore(it.key)) }
        assertEquals(AspectChoice.ORIGINAL, AspectChoice.restore(null))
        assertEquals(AspectChoice.ORIGINAL, AspectChoice.restore("2.76"))
    }

    @Test fun forcedRatiosKeepTheScreenWithinItsBounds() {
        for (choice in AspectChoice.values()) {
            val layout = ScreenLayout(aspect = choice.applied(1.5f)).clamped()
            assertTrue(layout.widthScale <= 1f && layout.heightScale <= 1f)
        }
    }
}
