package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaStageTest {
    /** A scene of numbered entities, each showing one part. */
    private class FakeScene {
        val live = mutableMapOf<Int, CinemaPart>()
        var spawns = 0
        var destroys = 0
        val updates = mutableListOf<Pair<CinemaPart, CinemaPart>>()
        var failSpawnAt = -1
        var failUpdate = false
        var failDestroy = false
        private var next = 0

        fun spawn(part: CinemaPart): Int {
            if (spawns++ == failSpawnAt) throw IllegalStateException("mesh creator missing")
            return next++.also { live[it] = part }
        }

        fun destroy(id: Int) {
            destroys++
            if (failDestroy) throw IllegalStateException("entity already gone")
            check(live.remove(id) != null) { "destroyed $id twice" }
        }

        fun update(id: Int, from: CinemaPart, to: CinemaPart) {
            if (failUpdate) throw IllegalStateException("material rejected")
            assertEquals("entity $id was placed as something else", live[id], from)
            assertNotEquals(from, to)
            updates += from to to
            live[id] = to
        }

        fun idOf(name: String) = live.entries.single { it.value.name == name }.key
        fun shows(parts: List<CinemaPart>) = live.values.sortedBy { it.name } == parts.sortedBy { it.name }
    }

    private val scene = FakeScene()
    private val warnings = mutableListOf<String>()
    private val stage = CinemaStage(scene::spawn, scene::destroy, scene::update) { message, _ -> warnings += message }

    private val default = ScreenLayout()
    private val big = ScreenLayout(size = ScreenLayout.MAX_SIZE, distance = ScreenLayout.MIN_DISTANCE)
    private val bed = PresetSlot.BED.default.applyTo(ScreenLayout())

    @Test fun showsTheWholeRoomAndHidesEveryPart() {
        assertTrue(stage.show(default))
        assertTrue(stage.shown)
        assertTrue(scene.shows(CinemaRoom.parts(default)))
        stage.hide()
        assertFalse(stage.shown)
        assertTrue(scene.live.isEmpty())
    }

    @Test fun orbitReplacesEveryWallAndHoldsStillThroughResizingAndRecline() {
        assertTrue(stage.show(default))
        assertTrue(stage.show(default, 65, orbit = true))
        assertTrue(scene.shows(OrbitRoom.parts(65)))
        val sky = scene.live.toMap()
        scene.updates.clear()
        for (layout in listOf(bed, big, default)) {
            assertTrue(stage.show(layout, 65, orbit = true))
            assertEquals(sky, scene.live)
        }
        assertTrue(scene.updates.isEmpty())
        assertTrue(stage.show(default, 5, orbit = true))
        assertEquals(sky.keys, scene.live.keys)
        assertTrue(scene.live.all { (id, part) -> part.gain < sky.getValue(id).gain })
        assertTrue(stage.show(default))
        assertTrue(scene.shows(CinemaRoom.parts(default)))
    }

    @Test fun unchangedRoomIsNotTouched() {
        stage.show(default)
        val spawned = scene.spawns
        stage.show(ScreenLayout(size = 0.9f))
        stage.show(default)
        assertEquals(spawned, scene.spawns)
        assertEquals(0, scene.destroys)
        assertTrue(scene.updates.isEmpty())
    }

    @Test fun resizingRefitsTheRoomInPlaceWithoutRespawningIt() {
        stage.show(default)
        for (layout in listOf(big, bed, default, big)) {
            val from = scene.live.values.toList()
            val ids = from.associate { it.name to scene.idOf(it.name) }
            val spawned = scene.spawns
            val destroyed = scene.destroys
            assertTrue(stage.show(layout))
            val wanted = CinemaRoom.parts(layout)
            assertTrue("scene matches $layout", scene.shows(wanted))

            // Only parts the new room adds or drops are made or removed; the rest are the same entities.
            val names = from.map { it.name }.toSet()
            val wantedNames = wanted.map { it.name }.toSet()
            assertEquals(wantedNames.count { it !in names }, scene.spawns - spawned)
            assertEquals(names.count { it !in wantedNames }, scene.destroys - destroyed)
            for (name in wantedNames.intersect(names)) assertEquals(name, ids[name], scene.idOf(name))
        }
        assertTrue("a bigger screen must refit the room", scene.updates.isNotEmpty())
    }

    @Test fun onlyPartsThatDifferAreUpdated() {
        val wider = ScreenLayout(size = ScreenLayout.MAX_SIZE)
        stage.show(default)
        val before = CinemaRoom.parts(default).associateBy { it.name }
        stage.show(wider)
        val after = CinemaRoom.parts(wider)
        val changed = after.filter { p -> before[p.name].let { it != null && it != p } }
        assertTrue("a wider screen must refit the room", changed.isNotEmpty())
        assertEquals(changed.map { it.name }.sorted(), scene.updates.map { it.second.name }.sorted())
        // At the same distance the loge seats stay where they were: at most the moved lamps recolour them.
        val seats = after.filter { it.name.startsWith("seat ") }
        assertTrue(seats.isNotEmpty() && seats.all { before.getValue(it.name).sameShape(it) })
        assertTrue(scene.updates.filter { it.second.name.startsWith("seat ") }.all { (from, to) -> from.sameShape(to) })
    }

    @Test fun houseLightsRepaintInPlaceWithoutRespawning() {
        assertTrue(stage.show(default, brightness = 65))
        val ids = scene.live.keys.toSet()
        assertTrue(stage.show(default, brightness = 20))
        assertEquals(ids, scene.live.keys)
        assertEquals(ids.size, scene.spawns)
        assertTrue(scene.updates.all { (from, to) -> from.sameShape(to) && from.color != to.color })
        // Only parts whose colour moved are touched; the safety lights keep theirs.
        val dim = CinemaRoom.parts(default, 20)
        val bright = CinemaRoom.parts(default, 65)
        assertEquals(dim.indices.count { dim[it].color != bright[it].color }, scene.updates.size)
        assertTrue(scene.shows(dim))
        // Same level again is a no-op.
        val updates = scene.updates.size
        assertTrue(stage.show(ScreenLayout(size = 0.9f), brightness = 20))
        assertEquals(updates, scene.updates.size)
    }

    @Test fun layoutAndLightsChangingTogetherUpdateEachPartOnce() {
        stage.show(default)
        stage.show(bed, brightness = 10)
        assertTrue(scene.shows(CinemaRoom.parts(bed, 10)))
        assertEquals(scene.updates.size, scene.updates.map { it.second.name }.toSet().size)
    }

    @Test fun failedSpawnLeavesNothingInViewAndStaysDownUntilRetried() {
        stage.show(big)
        // Moving the screen back brings the parapet back, so the refit has a part to make.
        val shown = scene.live.values.map { it.name }.toSet()
        assertTrue(CinemaRoom.parts(default).any { it.name !in shown })
        scene.failSpawnAt = scene.spawns
        assertFalse(stage.show(default))
        assertTrue(stage.failed)
        assertFalse(stage.shown)
        assertTrue(scene.live.isEmpty())
        assertEquals(1, warnings.size)

        val spawns = scene.spawns
        assertFalse(stage.show(default))
        assertEquals(spawns, scene.spawns)

        stage.retry()
        assertTrue(stage.show(default))
        assertFalse(stage.failed)
        assertTrue(scene.shows(CinemaRoom.parts(default)))
    }

    @Test fun failureWhileBuildingTheFirstRoomRemovesWhatWasMade() {
        scene.failSpawnAt = 10
        assertFalse(stage.show(default))
        assertTrue(scene.live.isEmpty())
        assertTrue(stage.failed)
    }

    @Test fun aFailedRefitFallsBackToTheVoid() {
        stage.show(default)
        scene.failUpdate = true
        assertFalse(stage.show(default, brightness = 0))
        assertTrue(stage.failed)
        assertTrue(scene.live.isEmpty())
        assertEquals(1, warnings.size)
    }

    @Test fun aPartThatWillNotGoAwayDoesNotStopTheRest() {
        stage.show(default)
        val parts = scene.live.size
        scene.failDestroy = true
        stage.hide()
        assertFalse(stage.shown)
        assertEquals(parts, scene.destroys)
        assertEquals(parts, warnings.size)
    }

    @Test fun hidingTwiceIsHarmless() {
        stage.hide()
        stage.show(default)
        stage.hide()
        stage.hide()
        assertTrue(scene.live.isEmpty())
    }
}
