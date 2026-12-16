package dev.jellyfinvr

import android.util.Log
import com.meta.spatial.core.Color4
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector3
import com.meta.spatial.toolkit.Box
import com.meta.spatial.toolkit.Material
import com.meta.spatial.toolkit.Mesh
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import kotlin.math.max

/**
 * Keeps [CinemaRoom] in the scene. The parts exist only while the cinema is shown, so passthrough
 * and the void never have room geometry in front of them. Call from the main thread.
 *
 * Parts keep their identity by name. When the screen moves or the house lights change, a part that
 * is still in the room is [update]d in place and one whose box and colour are unchanged is not
 * touched at all, so the room never blinks out while it is refitted. Only parts that appear or
 * disappear are [spawn]ed or [destroy]ed.
 */
internal class CinemaStage<T>(
    private val spawn: (CinemaPart) -> T,
    private val destroy: (T) -> Unit,
    /** Turns a part placed as the first [CinemaPart] into the second; only called when they differ. */
    private val update: (T, CinemaPart, CinemaPart) -> Unit,
    private val warn: (String, Throwable) -> Unit = { _, _ -> },
) {
    private var parts = LinkedHashMap<String, Placed<T>>()
    private var tint: ScreenLight? = null
    private var built: List<CinemaPart>? = null

    private class Placed<T>(val handle: T, var part: CinemaPart)

    /** Set after a failed build; [show] then refuses until [retry]. */
    var failed = false
        private set

    val shown get() = built != null

    /**
     * Show the room fitted to [layout] with the house lights at [brightness] (0 dark to 100 full),
     * changing only the parts that differ from what is already shown. False if it cannot be built.
     */
    fun show(layout: ScreenLayout, brightness: Int = CinemaRoom.DEFAULT_BRIGHTNESS): Boolean {
        if (failed) return false
        return try {
            val wanted = CinemaRoom.parts(layout, brightness)
            if (wanted != built) refit(wanted)
            true
        } catch (e: RuntimeException) {
            fail(e)
        } catch (e: LinkageError) {
            // A missing native or SDK class must not take playback down with it.
            fail(e)
        }
    }

    /** Repaint only the surfaces reached by the screen, always from their house-light colours. */
    fun illuminate(light: ScreenLight?): Boolean {
        tint = light
        val base = built ?: return true
        return try {
            for (part in base) {
                val next = light?.tint(part) ?: part
                val live = parts.getValue(part.name)
                if (next == live.part) continue
                update(live.handle, live.part, next)
                live.part = next
            }
            true
        } catch (e: RuntimeException) {
            fail(e)
        } catch (e: LinkageError) {
            fail(e)
        }
    }

    fun hide() = clear()

    /** Allow another attempt after a failure, for when the viewer picks the cinema again. */
    fun retry() {
        failed = false
    }

    private fun refit(wanted: List<CinemaPart>) {
        val old = parts
        val next = LinkedHashMap<String, Placed<T>>(wanted.size * 2)
        try {
            for (base in wanted) {
                val part = tint?.tint(base) ?: base
                check(part.name !in next) { "Duplicate cinema part: ${part.name}" }
                val placed = old.remove(part.name)
                if (placed == null) {
                    next[part.name] = Placed(spawn(part), part)
                } else {
                    next[part.name] = placed
                    if (placed.part != part) {
                        update(placed.handle, placed.part, part)
                        placed.part = part
                    }
                }
            }
        } catch (e: Throwable) {
            // Keep hold of every part, carried over, new or left behind, so the failure removes them all.
            next.putAll(old)
            parts = next
            throw e
        }
        parts = next
        // New parts are already in place, so nothing the room keeps ever leaves a gap.
        for (placed in old.values) remove(placed.handle)
        built = wanted
    }

    private fun fail(e: Throwable): Boolean {
        warn("Cinema could not be built; showing the void instead", e)
        clear()
        failed = true
        return false
    }

    private fun clear() {
        for (placed in parts.values) remove(placed.handle)
        parts = LinkedHashMap()
        tint = null
        built = null
    }

    private fun remove(handle: T) {
        try {
            destroy(handle)
        } catch (e: RuntimeException) {
            warn("Could not remove a cinema part", e)
        }
    }

    companion object {
        private const val TAG = "CinemaStage"

        /** Boxes are never made thinner than this, so any later size is a finite scale of the first. */
        private const val MIN_HALF = 5e-4f

        /** The headset stage: unlit procedural boxes. */
        fun spatial(): CinemaStage<Shape> =
            CinemaStage(::spawnBox, { it.entity.destroy() }, ::updateBox) { message, e -> Log.w(TAG, message, e) }

        /**
         * A box entity and the half extents its mesh was made with. The mesh is never regenerated:
         * a new size is a [Scale] of it, so refitting reuses the same entity and geometry.
         */
        class Shape(val entity: Entity, val meshHalf: P3)

        // Unlit: light is baked into each colour, so the look does not depend on scene lighting.
        private fun material(color: Rgb) = Material(baseColor = Color4(color.r, color.g, color.b, 1f), unlit = true)

        private fun meshHalf(part: CinemaPart) = part.half.let { P3(max(it.x, MIN_HALF), max(it.y, MIN_HALF), max(it.z, MIN_HALF)) }

        private fun transform(part: CinemaPart) =
            part.centre.let { c -> Transform(Pose(Vector3(c.x, c.y, c.z), Quaternion(0f, 0f, part.roll))) }

        private fun scale(shape: Shape, part: CinemaPart): Scale {
            val h = meshHalf(part)
            val m = shape.meshHalf
            return Scale(Vector3(h.x / m.x, h.y / m.y, h.z / m.z))
        }

        private fun spawnBox(part: CinemaPart): Shape {
            val h = meshHalf(part)
            val entity = Entity.create(
                listOf(
                    // The room must never take the pointer meant for the panels.
                    Mesh(Box.URI, hittable = MeshCollision.NoCollision),
                    Box(Vector3(-h.x, -h.y, -h.z), Vector3(h.x, h.y, h.z)),
                    material(part.color),
                    transform(part),
                    Scale(Vector3(1f, 1f, 1f)),
                ),
            )
            return Shape(entity, h)
        }

        private fun updateBox(shape: Shape, from: CinemaPart, to: CinemaPart) {
            val components = buildList {
                if (to.color != from.color) add(material(to.color))
                if (!to.sameShape(from)) {
                    add(transform(to))
                    add(scale(shape, to))
                }
            }
            if (components.isNotEmpty()) shape.entity.setComponents(components)
        }
    }
}
