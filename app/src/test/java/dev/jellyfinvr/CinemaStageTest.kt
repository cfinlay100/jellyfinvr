package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaStageTest {
    private class FakeScene {
        val live = mutableSetOf<Int>()
        var builds = 0
        var failNext: RuntimeException? = null
        var next = 0

        fun build(parts: List<CinemaPart>): List<Int> {
            builds++
            failNext?.let { failNext = null; throw it }
            return parts.map { next++.also(live::add) }
        }

        fun destroy(id: Int) {
            live.remove(id)
        }
    }

    private val scene = FakeScene()
    private val warnings = mutableListOf<String>()
    private val stage = CinemaStage(scene::build, scene::destroy) { message, _ -> warnings += message }

    @Test fun showsTheWholeRoomAndHidesEveryPart() {
        assertTrue(stage.show(ScreenLayout()))
        assertTrue(stage.shown)
        assertEquals(CinemaRoom.parts(ScreenLayout()).size, scene.live.size)
        stage.hide()
        assertFalse(stage.shown)
        assertTrue(scene.live.isEmpty())
    }

    @Test fun unchangedRoomIsNotRebuilt() {
        stage.show(ScreenLayout())
        stage.show(ScreenLayout(size = 0.9f))
        stage.show(ScreenLayout())
        assertEquals(1, scene.builds)
    }

    @Test fun changedRoomReplacesTheOldPartsWithoutLeaks() {
        stage.show(ScreenLayout())
        stage.show(PresetSlot.BED.default.applyTo(ScreenLayout()))
        assertEquals(2, scene.builds)
        assertEquals(CinemaRoom.parts(PresetSlot.BED.default.applyTo(ScreenLayout())).size, scene.live.size)
    }

    @Test fun failureLeavesNothingInViewAndStaysDownUntilRetried() {
        stage.show(ScreenLayout())
        scene.failNext = IllegalStateException("mesh creator missing")
        assertFalse(stage.show(PresetSlot.BED.default.applyTo(ScreenLayout())))
        assertTrue(stage.failed)
        assertFalse(stage.shown)
        assertTrue(scene.live.isEmpty())
        assertEquals(1, warnings.size)

        assertFalse(stage.show(ScreenLayout()))
        assertEquals(2, scene.builds)

        stage.retry()
        assertTrue(stage.show(ScreenLayout()))
        assertFalse(stage.failed)
    }

    @Test fun hidingTwiceIsHarmless() {
        stage.hide()
        stage.show(ScreenLayout())
        stage.hide()
        stage.hide()
        assertTrue(scene.live.isEmpty())
    }
}
