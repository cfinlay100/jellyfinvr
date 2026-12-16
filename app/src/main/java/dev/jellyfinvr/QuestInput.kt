package dev.jellyfinvr

import android.os.SystemClock
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Query
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Pose
import com.meta.spatial.core.SystemBase
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.toolkit.Controller
import com.meta.spatial.toolkit.ControllerType
import com.meta.spatial.toolkit.getAbsoluteTransform

internal enum class PanelAction {
    TOGGLE_PLAY, REVEAL, CENTRE, SELECT, UP, DOWN, LEFT, RIGHT, ZOOM_IN, ZOOM_OUT, RESET_SIZE
}

/** Press immediately, then repeat at a steady rate independent of headset refresh. */
internal class StickRepeat {
    private var held: PanelAction? = null
    private var repeatAt = 0L
    private var blocked = false

    fun blockUntilNeutral() {
        held = null
        blocked = true
    }

    fun step(mode: PanelMode, direction: PanelAction?, now: Long): PanelAction? {
        if (direction == null) blocked = false
        if (blocked) return null
        val action = when (mode) {
            PanelMode.LIBRARY -> direction
            PanelMode.CINEMA -> null
            PanelMode.FLOATING -> when (direction) {
                PanelAction.UP -> PanelAction.ZOOM_IN
                PanelAction.DOWN -> PanelAction.ZOOM_OUT
                else -> null
            }
        }
        val fresh = held != action
        held = action
        if (action == null || (!fresh && now < repeatAt)) return null
        repeatAt = now + if (fresh) 340L else 110L
        return action
    }
}

/** Wait for trigger release so the opening press cannot accidentally click the restored bar. */
internal class PanelShortcuts {
    private var waitingForRelease = false
    private val stick = StickRepeat()
    private var resetAt: Long? = null

    fun handle(
        mode: PanelMode, hidden: Boolean, togglePressed: Boolean, revealPressed: Boolean,
        pointerPressed: Boolean, pointerHeld: Boolean, stickClicked: Boolean,
        direction: PanelAction?, now: Long, stickHeld: Boolean = stickClicked,
    ): PanelAction? {
        val library = mode == PanelMode.LIBRARY
        if (library || !hidden) waitingForRelease = false
        // A squeeze on the stick while steering must never activate a card or reset zoom.
        if (mode != PanelMode.FLOATING || direction != null || !stickHeld || togglePressed) {
            resetAt = null
        } else if (stickClicked && resetAt == null) {
            resetAt = now + 600L
        } else if (now >= (resetAt ?: Long.MAX_VALUE)) {
            resetAt = null
            return PanelAction.RESET_SIZE
        }
        if (togglePressed) {
            waitingForRelease = false
            stick.blockUntilNeutral()
            return if (library) PanelAction.SELECT else PanelAction.TOGGLE_PLAY
        }
        if (revealPressed && (library || !hidden)) return PanelAction.CENTRE
        if (!library && hidden) {
            if (revealPressed || pointerPressed) waitingForRelease = true
            if (waitingForRelease && !pointerHeld) {
                waitingForRelease = false
                return PanelAction.REVEAL
            }
        }
        return stick.step(mode, direction, now)
    }

    fun reset() {
        resetAt = null
        waitingForRelease = false
        stick.blockUntilNeutral()
    }
}

/** A grip keeps ownership until release. The first sample anchors the drag without snapping. */
internal class GripDrag<T> {
    private var owner: T? = null
    private var last: Aim? = null
    val active get() = owner != null

    fun follows(id: T, pressed: Boolean, held: Boolean): Boolean {
        if (owner == null && pressed) owner = id
        return held && id == owner
    }

    fun sample(point: Aim?): Aim? {
        val previous = last
        last = point
        return if (point != null && previous != null && previous != point) point - previous else null
    }

    fun release() {
        owner = null
        last = null
    }
}

internal class QuestInput(
    private val focused: () -> Boolean,
    private val mode: () -> PanelMode,
    private val hidden: () -> Boolean,
    private val action: (PanelAction) -> Unit,
    private val grab: (Boolean, Boolean) -> Unit,
    private val grabFrame: (Pose) -> Quaternion?,
    private val move: (Aim) -> Unit,
) : SystemBase() {
    private val shortcuts = PanelShortcuts()
    private val controllers = Query.where { has(Controller.id) }
    private val toggle = ButtonBits.ButtonA or ButtonBits.ButtonX
    private val reveal = ButtonBits.ButtonB or ButtonBits.ButtonY
    private val stickClick = ButtonBits.ButtonThumbLClick or ButtonBits.ButtonThumbRClick
    private val trigger = ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR
    private val squeeze = ButtonBits.ButtonSqueezeL or ButtonBits.ButtonSqueezeR
    private val up = ButtonBits.ButtonThumbLU or ButtonBits.ButtonThumbRU
    private val down = ButtonBits.ButtonThumbLD or ButtonBits.ButtonThumbRD
    private val left = ButtonBits.ButtonThumbLL or ButtonBits.ButtonThumbRL
    private val right = ButtonBits.ButtonThumbLR or ButtonBits.ButtonThumbRR
    private val drag = GripDrag<Entity>()
    private var worldToGrab: Quaternion? = null
    private var previousMode: PanelMode? = null

    private fun release() {
        if (drag.active) {
            drag.release()
            grab(false, false)
        }
    }

    override fun execute() {
        val current = mode()
        if (!focused() || previousMode != current) {
            release()
            shortcuts.reset()
            previousMode = current
            if (!focused()) return
        }
        var pressed = 0
        var buttons = 0
        var pointerHeld = false
        var pointerPressed = false
        var dragging = false
        for (entity in controllers.eval()) {
            if (!entity.isLocal()) continue
            val controller = entity.getComponent<Controller>()
            if (!controller.isActive) continue
            val state = controller.buttonState
            val edge = state and controller.changedButtons
            val physical = controller.type == ControllerType.CONTROLLER
            if (physical) {
                pressed = pressed or edge
                buttons = buttons or state
                val wasActive = drag.active
                if ((current != PanelMode.CINEMA || !hidden()) &&
                    drag.follows(entity, edge and squeeze != 0, state and squeeze != 0)) {
                    dragging = true
                    val pose = getAbsoluteTransform(entity)
                    if (!wasActive) {
                        // Lock the target at grip-down, even when the pointer then crosses an edge.
                        worldToGrab = grabFrame(pose)?.inverse()
                        grab(true, worldToGrab != null)
                    }
                    val endpoint = pose.t + pose.forward() * 1.5f
                    val point = worldToGrab?.times(endpoint) ?: endpoint
                    drag.sample(Aim.fromPoint(point.x, point.y, point.z))?.let(move)
                }
            }
            val click = if (physical) trigger else trigger or toggle or reveal
            pointerHeld = pointerHeld || (state and click != 0)
            pointerPressed = pointerPressed || (edge and click != 0)
        }
        if (!dragging) release()
        val direction = when {
            buttons and up != 0 -> PanelAction.UP
            buttons and down != 0 -> PanelAction.DOWN
            buttons and left != 0 -> PanelAction.LEFT
            buttons and right != 0 -> PanelAction.RIGHT
            else -> null
        }
        shortcuts.handle(current, hidden(), pressed and toggle != 0, pressed and reveal != 0,
            pointerPressed, pointerHeld, pressed and stickClick != 0, direction, SystemClock.uptimeMillis(),
            buttons and stickClick != 0)
            ?.let(action)
    }
}
