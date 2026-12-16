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
import com.meta.spatial.toolkit.Transform

/**
 * Keeps [CinemaRoom] in the scene. The parts exist only while the cinema is shown, so passthrough
 * and the void never have room geometry in front of them. Call from the main thread.
 *
 * [build] must either return every part or remove what it made and throw. When only the house lights
 * change, [paint] recolours the existing parts in place; without it the room is rebuilt.
 */
internal class CinemaStage<T>(
    private val build: (List<CinemaPart>) -> List<T>,
    private val destroy: (T) -> Unit,
    private val paint: ((T, Rgb) -> Unit)? = null,
    private val warn: (String, Throwable) -> Unit = { _, _ -> },
) {
    private var parts = emptyList<T>()
    private var built: List<CinemaPart>? = null

    /** Set after a failed build; [show] then refuses until [retry]. */
    var failed = false
        private set

    val shown get() = built != null

    /**
     * Show the room fitted to [layout] with the house lights at [brightness] (0 dark to 100 full),
     * rebuilding only when the room's shape changes. False if it cannot be built.
     */
    fun show(layout: ScreenLayout, brightness: Int = CinemaRoom.DEFAULT_BRIGHTNESS): Boolean {
        if (failed) return false
        return try {
            val wanted = CinemaRoom.parts(layout, brightness)
            val current = built
            val recolour = paint
            when {
                wanted == current -> Unit
                current != null && recolour != null && current.size == wanted.size &&
                    current.indices.all { current[it].sameShape(wanted[it]) } -> {
                    // Only the light level moved: recolour in place instead of rebuilding the room.
                    for (i in wanted.indices) if (wanted[i].color != current[i].color) recolour(parts[i], wanted[i].color)
                    built = wanted
                }
                else -> {
                    clear()
                    parts = build(wanted)
                    built = wanted
                }
            }
            true
        } catch (e: RuntimeException) {
            fail(e)
        } catch (e: LinkageError) {
            // A missing native or SDK class must not take playback down with it.
            fail(e)
        }
    }

    fun hide() = clear()

    /** Allow another attempt after a failure, for when the viewer picks the cinema again. */
    fun retry() {
        failed = false
    }

    private fun fail(e: Throwable): Boolean {
        warn("Cinema could not be built; showing the void instead", e)
        clear()
        failed = true
        return false
    }

    private fun clear() {
        for (part in parts) {
            try {
                destroy(part)
            } catch (e: RuntimeException) {
                warn("Could not remove a cinema part", e)
            }
        }
        parts = emptyList()
        built = null
    }

    companion object {
        private const val TAG = "CinemaStage"

        /** The headset stage: unlit procedural boxes. */
        fun spatial(): CinemaStage<Entity> =
            CinemaStage(::spawnAll, Entity::destroy, { entity, color -> entity.setComponent(material(color)) }) { message, e ->
                Log.w(TAG, message, e)
            }

        // Unlit: light is baked into each colour, so the look does not depend on scene lighting.
        private fun material(color: Rgb) = Material(baseColor = Color4(color.r, color.g, color.b, 1f), unlit = true)

        private fun spawnAll(parts: List<CinemaPart>): List<Entity> {
            val made = ArrayList<Entity>(parts.size)
            try {
                for (part in parts) made += spawn(part)
            } catch (e: Throwable) {
                // Never leave a half-built room in view.
                made.forEach { runCatching { it.destroy() } }
                throw e
            }
            return made
        }

        private fun spawn(part: CinemaPart): Entity {
            val c = part.centre
            val h = part.half
            val color = part.color
            return Entity.create(
                listOf(
                    // The room must never take the pointer meant for the panels.
                    Mesh(Box.URI, hittable = MeshCollision.NoCollision),
                    Box(Vector3(-h.x, -h.y, -h.z), Vector3(h.x, h.y, h.z)),
                    material(color),
                    Transform(Pose(Vector3(c.x, c.y, c.z), Quaternion(0f, 0f, part.roll))),
                ),
            )
        }
    }
}
