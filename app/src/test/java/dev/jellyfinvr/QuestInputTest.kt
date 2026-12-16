package dev.jellyfinvr

import org.junit.Assert.*
import org.junit.Test

class QuestInputTest {
    private val input = PanelShortcuts()

    private fun frame(
        player: Boolean = true, hidden: Boolean = true, toggle: Boolean = false,
        reveal: Boolean = false, pressed: Boolean = false, held: Boolean = pressed,
        recenter: Boolean = false,
    ) = input.handle(player, hidden, toggle, reveal, pressed, held, recenter)

    @Test fun quickPlayNeverRevealsOrClicksAndWinsOverSimultaneousTrigger() {
        for (hidden in listOf(true, false)) {
            assertEquals(PanelAction.TOGGLE_PLAY, frame(hidden = hidden, toggle = true, pressed = true))
            assertNull(frame(hidden = hidden))
        }
        assertNull(frame(player = false, toggle = true))
    }

    @Test fun hiddenBarWaitsForReleaseThenConsumesTheOpeningClick() {
        assertNull(frame(pressed = true))
        assertNull(frame(held = true))
        assertEquals(PanelAction.REVEAL, frame())
        assertNull(frame())
        assertNull(frame(hidden = false, pressed = true))
        assertNull(frame())
    }

    @Test fun aHeldButtonBeforeAutoHideDoesNotReopenTheBar() {
        assertNull(frame(held = true))
        assertNull(frame())
        assertEquals(PanelAction.REVEAL, frame(reveal = true))
        assertNull(frame(hidden = false, reveal = true))
    }

    @Test fun aPendingPressCannotSurviveLosingFocusOrReturningToTheLibrary() {
        frame(pressed = true)
        input.reset()
        assertNull(frame())
        frame(pressed = true)
        assertNull(frame(player = false))
        assertNull(frame())
    }

    @Test fun recenterIsAvailableEvenWhenPanelIsOutOfReach() {
        assertEquals(PanelAction.RECENTER, frame(recenter = true))
        assertEquals(PanelAction.RECENTER, frame(player = false, recenter = true))
    }

    @Test fun independentPositionsSurviveSwitchingAndResetSeparately() {
        val poses = PanelPositions<String>()
        assertNull(poses.get(false))
        assertNull(poses.get(true))
        poses.save(false, "library")
        poses.save(true, "controls")
        assertEquals("library", poses.get(false))
        assertEquals("controls", poses.get(true))
        poses.save(true, null)
        assertNull(poses.get(true))
        assertEquals("library", poses.get(false))
    }
}
