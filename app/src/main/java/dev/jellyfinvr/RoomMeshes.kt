package dev.jellyfinvr

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.util.Log
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.AlphaMode
import com.meta.spatial.runtime.SceneMaterial
import com.meta.spatial.runtime.SceneMesh
import com.meta.spatial.runtime.TriangleMesh
import com.meta.spatial.toolkit.Material
import com.meta.spatial.toolkit.MeshCreationSystem

/** Each surface owns its dimmer, while Material shares texture uploads by resource ID. */
internal class RoomMeshes(private val context: Context) {
    private val live = mutableMapOf<Uri, Surface>()
    private var next = 0L
    private val base = "mesh://finema/relief"

    fun register(system: MeshCreationSystem) {
        system.meshManager.registerMeshCreator(base) { entity, uri ->
            val surface = live[uri]
            try {
                if (surface != null) create(entity, surface) else empty(entity)
            } catch (e: RuntimeException) {
                Log.w("RoomMeshes", "Could not load a room surface", e)
                if (surface == null || surface.part.name.startsWith("orbit ")) empty(entity) else {
                    val h = surface.part.half
                    SceneMesh.box(Vector3(-h.x, -h.y, -h.z), Vector3(h.x, h.y, h.z),
                        CinemaStage.material(surface.part.color).generateSceneMaterial(entity, context))
                }
            }
        }
    }

    // A pending mesh request may outlive the room by one scene tick.
    private fun empty(entity: Entity) = SceneMesh.box(Vector3(-.001f, -.001f, -.001f),
        Vector3(.001f, .001f, .001f), Material(unlit = true).generateSceneMaterial(entity, context))

    class Surface(val uri: Uri, val part: CinemaPart) {
        var material: SceneMaterial? = null
        private var level = part.gain
        fun dim(value: Float = level) {
            level = value.coerceIn(0f, 1f)
            material?.setAlbedoColor(Color.valueOf(level, level, level, 1f))
        }
    }

    fun reserve(part: CinemaPart): Surface {
        val uri = Uri.parse("$base?id=${next++}")
        return Surface(uri, part).also { live[uri] = it }
    }

    fun release(surface: Surface?) {
        if (surface != null) {
            live.remove(surface.uri)
            surface.material = null
        }
    }

    private fun create(entity: Entity, surface: Surface): SceneMesh {
        val skin = requireNotNull(surface.part.skin)
        val blend = when (skin) {
            Skin.STARS -> AlphaMode.ADDITIVE
            Skin.EARTH, Skin.RINGS -> AlphaMode.TRANSLUCENT
            else -> AlphaMode.OPAQUE
        }
        val material = Material(unlit = true, baseColor = com.meta.spatial.core.Color4(1f, 1f, 1f, 1f),
            alphaMode = blend.ordinal, baseTextureAndroidResourceId = skin.resource)
            .generateSceneMaterial(entity, context)
        surface.material = material
        surface.dim()
        if (skin == Skin.SEAT) {
            val h = surface.part.half
            val r = surface.part.radius.coerceAtMost(.95f * minOf(h.x, h.y, h.z))
            return SceneMesh.roundedBox(Vector3(-h.x, -h.y, -h.z), Vector3(h.x, h.y, h.z),
                Vector3(r, r, r), material)
        }
        if (skin == Skin.STARS) {
            val stars = StarField()
            return triangles(material, stars.points, null, null, stars.colors, stars.indices)
        }
        val data = RoomSurface(surface.part, skin)
        return triangles(material, data.points, data.normals, data.uv, data.colors, data.indices)
    }

    private fun triangles(material: SceneMaterial, points: FloatArray, normals: FloatArray?, uv: FloatArray?,
                          colors: IntArray?, indices: IntArray): SceneMesh {
        val mesh = TriangleMesh(points.size / 3, indices.size, intArrayOf(0, indices.size), arrayOf(material))
        return try {
            mesh.updateGeometry(0, points, normals, uv, colors)
            mesh.updatePrimitives(0, indices)
            SceneMesh.fromTriangleMesh(mesh, false)
        } finally {
            mesh.destroy()
        }
    }
}
