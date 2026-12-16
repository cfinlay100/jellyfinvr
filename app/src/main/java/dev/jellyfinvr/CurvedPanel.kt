package dev.jellyfinvr

import android.util.Log
import com.meta.spatial.runtime.PanelSceneObject
import com.meta.spatial.runtime.PanelShapeType

/**
 * Switches one live panel between its registered flat quad of [flatWidth] x [flatHeight] metres and a
 * [CurvedShape]. PanelSceneObject.reshape replaces only the mesh and compositor layer: the panel's
 * surface, and so the decoder or view drawing into it, carries on untouched.
 */
internal class CurvedPanel(private val flatWidth: Float, private val flatHeight: Float) {
    private var panel: PanelSceneObject? = null
    private var flatRadius = 0f

    /** The curve the panel shows now, or null while it is flat or not created yet. */
    var applied: CurvedShape? = null
        private set

    /** Set once a reshape has thrown; the panel then stays flat for the rest of the session. */
    var failed = false
        private set

    /** Called from the panel's setup, when it has just been created flat. */
    fun attach(created: PanelSceneObject) {
        panel = created
        applied = null
        flatRadius = created.panelShapeConfig?.radiusForCylinderOrSphere ?: 0f
    }

    fun detach() {
        panel = null
        applied = null
    }

    /** Returns true if a reshape was attempted, including a rebuild back to flat on failure. */
    fun show(wanted: CurvedShape?): Boolean {
        val target = wanted.takeUnless { failed }
        if (target == applied) return false
        val live = panel ?: return false
        try {
            reshape(live, target)
            applied = target
        } catch (e: RuntimeException) {
            fallBack(live, e)
        } catch (e: LinkageError) {
            fallBack(live, e)
        }
        return true
    }

    private fun reshape(live: PanelSceneObject, target: CurvedShape?) {
        // The live config already carries the panel's layer, z-index, shader and alpha settings.
        val config = live.panelShapeConfig ?: error("panel has no shape config")
        if (target == null) {
            config.panelShapeType = PanelShapeType.QUAD
            config.width = flatWidth
            config.height = flatHeight
            config.radiusForCylinderOrSphere = flatRadius
        } else {
            config.panelShapeType = PanelShapeType.CYLINDER
            config.width = target.width
            config.height = target.height
            config.radiusForCylinderOrSphere = target.radius
        }
        live.reshape(config)
    }

    private fun fallBack(live: PanelSceneObject, error: Throwable) {
        Log.w(TAG, "Screen curve unavailable, staying flat", error)
        failed = true
        applied = null
        try {
            reshape(live, null)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not restore the flat panel", e)
        } catch (e: LinkageError) {
            Log.w(TAG, "Could not restore the flat panel", e)
        }
    }

    private companion object {
        const val TAG = "CurvedPanel"
    }
}
