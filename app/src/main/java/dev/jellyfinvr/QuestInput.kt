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
    TOGGLE_PLAY, REVEAL, CENTRE, SELECT, UP, DOWN, LEFT, RIGHT, BACK
}

/** Integrate an accelerating zoom rate per frame. Stop immediately on release or reversal. */
internal class SmoothZoom {
    private var previous = 0L
    private var since = 0L
    private var sign = 0

    fun step(direction: PanelAction?, now: Long): Float {
        val next = when (direction) {
            PanelAction.UP -> 1
            PanelAction.DOWN -> -1
            else -> 0
        }
        val elapsed = (now - previous).coerceIn(0L, 32L)
        previous = now
        if (next != sign) {
            sign = next
            since = now
        }
        val ramp = ((now - since) / 200f).coerceIn(0f, 1f)
        return sign * elapsed * (.10f + .35f * ramp) / 1000f
    }
}

/** Wait for trigger release so the opening press cannot accidentally click the restored bar. */
internal class PanelShortcuts {
    private var waitingForRelease = false
    private var blocked = false
    private var held: PanelAction? = null
    private var repeatAt = 0L
    private val zoom = SmoothZoom()
    var zoomDelta = 0f
        private set

    fun handle(
        mode: PanelMode, hidden: Boolean, togglePressed: Boolean, backPressed: Boolean,
        pointerPressed: Boolean, pointerHeld: Boolean, stickClicked: Boolean,
        direction: PanelAction?, now: Long,
    ): PanelAction? {
        val library = mode == PanelMode.LIBRARY
        zoomDelta = 0f
        if (library || !hidden) waitingForRelease = false
        // A hard push during zoom or navigation can also depress the stick.
        val centre = stickClicked && direction == null
        if (backPressed || togglePressed || centre) {
            reset()
            return when {
                backPressed -> PanelAction.BACK
                togglePressed -> if (library) PanelAction.SELECT else PanelAction.TOGGLE_PLAY
                else -> PanelAction.CENTRE
            }
        }
        if (!library && hidden) {
            if (pointerPressed) waitingForRelease = true
            if (waitingForRelease && !pointerHeld) {
                waitingForRelease = false
                return PanelAction.REVEAL
            }
        }
        if (direction == null) blocked = false
        if (blocked) return null
        if (mode == PanelMode.FLOATING) zoomDelta = zoom.step(direction, now)
        if (!library) return null
        val fresh = held != direction
        held = direction
        if (direction == null || (!fresh && now < repeatAt)) return null
        repeatAt = now + if (fresh) 340L else 110L
        return direction
    }

    fun reset() {
        zoom.step(null, 0L)
        zoomDelta = 0f
        waitingForRelease = false
        held = null
        blocked = true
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
    private val updateHead: () -> Unit,
    private val zoomBy: (Float) -> Unit,
    private val action: (PanelAction) -> Unit,
    private val grab: (Boolean, Boolean) -> Unit,
    private val grabFrame: (Pose) -> Quaternion?,
    private val move: (Aim) -> Unit,
    /** Called when the pointer switches between tracked hands (true) and physical controllers (false). */
    private val handsChanged: (Boolean) -> Unit = {},
) : SystemBase() {
    private var hands: Boolean? = null
    private val shortcuts = PanelShortcuts()
    private val controllers = Query.where { has(Controller.id) }
    private val toggle = ButtonBits.ButtonA or ButtonBits.ButtonX
    private val back = ButtonBits.ButtonB or ButtonBits.ButtonY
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
        if (current != PanelMode.LIBRARY) updateHead()
        var pressed = 0
        var buttons = 0
        var pointerHeld = false
        var pointerPressed = false
        var dragging = false
        var sawHand = false
        var sawController = false
        for (entity in controllers.eval()) {
            if (!entity.isLocal()) continue
            val controller = entity.getComponent<Controller>()
            if (!controller.isActive) continue
            val state = controller.buttonState
            val edge = state and controller.changedButtons
            val physical = controller.type == ControllerType.CONTROLLER
            if (physical) sawController = true else if (controller.type == ControllerType.HAND) sawHand = true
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
            val click = if (physical) trigger else trigger or toggle or back
            pointerHeld = pointerHeld || (state and click != 0)
            pointerPressed = pointerPressed || (edge and click != 0)
        }
        if (!dragging) release()
        if (sawHand != sawController && hands != sawHand) {
            hands = sawHand
            handsChanged(sawHand)
        }
        val direction = when {
            buttons and up != 0 -> PanelAction.UP
            buttons and down != 0 -> PanelAction.DOWN
            buttons and left != 0 -> PanelAction.LEFT
            buttons and right != 0 -> PanelAction.RIGHT
            else -> null
        }
        shortcuts.handle(current, hidden(), pressed and toggle != 0, pressed and back != 0,
            pointerPressed, pointerHeld, pressed and stickClick != 0, direction, SystemClock.uptimeMillis())
            ?.let(action)
        if (shortcuts.zoomDelta != 0f) zoomBy(shortcuts.zoomDelta)
    }
}
