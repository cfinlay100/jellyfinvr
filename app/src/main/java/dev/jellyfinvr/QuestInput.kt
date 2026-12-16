package dev.jellyfinvr

import com.meta.spatial.core.Query
import com.meta.spatial.core.SystemBase
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.toolkit.Controller
import com.meta.spatial.toolkit.ControllerType

internal enum class PanelAction { TOGGLE_PLAY, REVEAL, RECENTER }

/** Use press edges for shortcuts. Finish the opening click before making the panel interactive. */
internal class PanelShortcuts {
    private var waitingForRelease = false

    fun handle(
        inPlayer: Boolean,
        hidden: Boolean,
        togglePressed: Boolean,
        revealPressed: Boolean,
        pointerPressed: Boolean,
        pointerHeld: Boolean,
        recenterPressed: Boolean,
    ): PanelAction? {
        if (!inPlayer || !hidden) waitingForRelease = false
        if (inPlayer && togglePressed) {
            waitingForRelease = false
            return PanelAction.TOGGLE_PLAY
        }
        if (recenterPressed) {
            waitingForRelease = false
            return PanelAction.RECENTER
        }
        if (!inPlayer || !hidden) return null
        if (revealPressed || pointerPressed) waitingForRelease = true
        if (!waitingForRelease || pointerHeld) return null
        waitingForRelease = false
        return PanelAction.REVEAL
    }

    fun reset() { waitingForRelease = false }
}

/** Controller state is available even when the UI ray and all interactive panels are hidden. */
internal class QuestInput(
    private val focused: () -> Boolean,
    private val inPlayer: () -> Boolean,
    private val hidden: () -> Boolean,
    private val action: (PanelAction) -> Unit,
    private val updateGrab: () -> Unit,
) : SystemBase() {
    private val shortcuts = PanelShortcuts()
    private val controllers = Query.where { has(Controller.id) }
    private val toggle = ButtonBits.ButtonA or ButtonBits.ButtonX
    private val reveal = ButtonBits.ButtonB or ButtonBits.ButtonY
    private val recenter = ButtonBits.ButtonThumbLClick or ButtonBits.ButtonThumbRClick
    private val pointer = ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR or
        ButtonBits.ButtonSqueezeL or ButtonBits.ButtonSqueezeR

    override fun execute() {
        if (!focused()) {
            shortcuts.reset()
            return
        }
        updateGrab()
        var pressed = 0
        var pointerHeld = false
        var pointerPressed = false
        for (entity in controllers.eval()) {
            if (!entity.isLocal()) continue
            val controller = entity.getComponent<Controller>()
            if (!controller.isActive) continue
            val down = controller.buttonState
            val edge = down and controller.changedButtons
            // A pinch may share a face-button bit. It should never toggle the film.
            val physical = controller.type == ControllerType.CONTROLLER
            if (physical) pressed = pressed or edge
            val click = if (physical) pointer else pointer or toggle or reveal
            pointerHeld = pointerHeld || (down and click != 0)
            pointerPressed = pointerPressed || (edge and click != 0)
        }
        shortcuts.handle(inPlayer(), hidden(), pressed and toggle != 0, pressed and reveal != 0,
            pointerPressed, pointerHeld, pressed and recenter != 0)?.let(action)
    }
}

/** Keep each hand-placed pose for the session. A null pose follows the automatic layout. */
internal class PanelPositions<T> {
    private var library: T? = null
    private var player: T? = null

    fun save(watching: Boolean, pose: T?) {
        if (watching) player = pose else library = pose
    }

    fun get(watching: Boolean): T? = if (watching) player else library
}
