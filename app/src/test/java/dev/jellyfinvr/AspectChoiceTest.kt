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

    @Test fun fillCropsOnlyTheExcessAndPreservesProportions() {
        for (ratio in listOf(.75f, 4f / 3f, 16f / 9f, 2.39f)) {
            val crop = AspectChoice.FILL.crop(ratio, 100)
            assertTrue(crop.horizontal == 0f || crop.vertical == 0f)
            assertEquals(ScreenLayout.BASE_ASPECT,
                ratio * (1f - 2 * crop.horizontal) / (1f - 2 * crop.vertical), .0001f)
        }
    }

    @Test fun zoomCropsSymmetricallyAndOriginalRestoresTheFullPicture() {
        val crop = AspectChoice.ORIGINAL.crop(2.39f, 125)
        assertEquals(.1f, crop.horizontal, .0001f)
        assertEquals(crop.horizontal, crop.vertical)
        assertEquals(Crop(0f, 0f), AspectChoice.ORIGINAL.crop(2.39f, 100))
        assertEquals(Crop(0f, 0f), AspectChoice.WIDE.crop(1.333f, 100))
    }

    @Test fun invalidStoredValuesStayWithinTheLayer() {
        assertEquals(3f, AspectChoice.CUSTOM.applied(1f, 7f))
        assertEquals(ScreenLayout.BASE_ASPECT, AspectChoice.CUSTOM.applied(1f, Float.NaN))
        assertEquals(Crop(0f, 0f), AspectChoice.FILL.crop(Float.NaN, -100))
        assertEquals(AspectChoice.FILL.crop(2.39f, 150), AspectChoice.FILL.crop(2.39f, 800))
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
