package dev.jellyfinvr

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import androidx.media3.common.text.Cue
import androidx.media3.ui.SubtitleView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.ReferenceSpace
import com.meta.spatial.runtime.SessionState
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.DpPerMeterDisplayOptions
import com.meta.spatial.toolkit.DpDisplayOptions
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.MediaPanelSettings
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.PixelDisplayOptions
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.UIPanelSettings
import com.meta.spatial.toolkit.VideoSurfacePanelRegistration
import com.meta.spatial.toolkit.ViewPanelRegistration
import com.meta.spatial.vr.LocomotionSystem
import com.meta.spatial.vr.VRFeature

/**
 * Immersive entry point: a video screen, a separate subtitle panel whose depth can be changed,
 * and a controls panel. Playback itself lives in [PlaybackController].
 *
 * Layout uses the LOCAL reference space: origin at the head when the app starts (and after a
 * recenter), +Z forward, y = 0 at eye height.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class QuestActivity : AppSystemActivity() {

  // Lazy: panel registration happens inside super.onCreate, before onCreate's body runs.
  private val playback: PlaybackController by lazy {
    PlaybackController(this).also { controller ->
      controller.onSubtitle = { text ->
        runOnUiThread {
          pendingSubtitle = text
          showSubtitle(text)
        }
      }
    }
  }

  private var subtitleEntity: Entity? = null
  private var subtitleView: SubtitleView? = null
  private var pendingSubtitle = emptyList<Cue>()

  private var passthrough = true
  private var subtitleDistance = SCREEN_DISTANCE - 0.4f
  private var envButton: Button? = null
  private var depthLabel: TextView? = null
  private var wasFocused = false

  override fun registerFeatures(): List<SpatialFeature> = listOf(VRFeature(this))

  override fun onCreate(savedInstanceState: android.os.Bundle?) {
    super.onCreate(savedInstanceState)
    playback // create the controller with the activity
  }

  override fun onSceneReady() {
    super.onSceneReady()
    scene.setReferenceSpace(ReferenceSpace.LOCAL)
    // A video player should not move the user with the thumbsticks.
    systemManager.findSystem<LocomotionSystem>().enableLocomotion(false)
    applyEnvironment()

    Entity.create(
        listOf(
            Panel(VIDEO_PANEL),
            Transform(Pose(Vector3(0f, 0f, SCREEN_DISTANCE), Quaternion(0f, 0f, 0f))),
        ),
    )
    subtitleEntity =
        Entity.create(
            listOf(
                // Subtitles must never catch the pointer meant for the controls.
                Panel(SUBTITLE_PANEL, MeshCollision.NoCollision),
            ),
        )
    placeSubtitles()
    Entity.create(
        listOf(
            Panel(CONTROLS_PANEL),
            Transform(Pose(Vector3(0f, -0.45f, 1.1f), Quaternion(0f, 0f, 0f))),
            Grabbable(),
        ),
    )
  }

  override fun registerPanels(): List<PanelRegistration> =
      listOf(
          VideoSurfacePanelRegistration(
              VIDEO_PANEL,
              surfaceConsumer = { _, surface -> playback.surface(surface) },
              settingsCreator = {
                MediaPanelSettings(
                    shape = QuadShapeOptions(width = SCREEN_WIDTH, height = SCREEN_HEIGHT),
                    // Ignored for surface panels: the decoder's frames set the resolution.
                    display = PixelDisplayOptions(width = 1920, height = 1080),
                )
              },
          ),
          ViewPanelRegistration(
              SUBTITLE_PANEL,
              dynamicViewCreator = { _, ctx -> subtitleTextView(ctx) },
              settingsCreator = {
                UIPanelSettings(
                    shape = QuadShapeOptions(width = SUBTITLE_WIDTH, height = SUBTITLE_HEIGHT),
                    display = DpDisplayOptions(width = 1280f, height = 720f),
                )
              },
          ),
          ViewPanelRegistration(
              CONTROLS_PANEL,
              dynamicViewCreator = { _, ctx -> controlsView(ctx) },
              settingsCreator = {
                UIPanelSettings(
                    shape = QuadShapeOptions(width = 1.0f, height = 0.5f),
                    display = DpPerMeterDisplayOptions(),
                )
              },
          ),
      )

  // Pause when the system menu takes focus (FOCUSED -> VISIBLE); do not auto-resume.
  override fun onSessionStateChanged(state: SessionState) {
    super.onSessionStateChanged(state)
    if (state == SessionState.FOCUSED) {
      wasFocused = true
    } else if (wasFocused && state == SessionState.VISIBLE) {
      wasFocused = false
      playback.pause()
    }
  }

  override fun onSpatialShutdown() {
    playback.surface(null)
    playback.close()
    super.onSpatialShutdown()
  }

  private fun subtitleTextView(ctx: Context): View =
      SubtitleView(ctx).apply {
        subtitleView = this
        setBackgroundColor(Color.TRANSPARENT)
        showSubtitle(pendingSubtitle)
      }

  private fun showSubtitle(cues: List<Cue>) {
    subtitleView?.setCues(cues)
  }

  private fun controlsView(ctx: Context): View {
    val root =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          setBackgroundColor(Color.argb(220, 20, 20, 24))
          setPadding(24, 24, 24, 24)
        }
    val controls = playback.controls()
    (controls.parent as? ViewGroup)?.removeView(controls)
    root.addView(
        controls,
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ),
    )

    val row =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
        }
    envButton = Button(ctx).apply { setOnClickListener { toggleEnvironment() } }
    row.addView(envButton)
    row.addView(Button(ctx).apply { text = "Subs nearer"; setOnClickListener { moveSubtitles(-DEPTH_STEP) } })
    row.addView(Button(ctx).apply { text = "Subs farther"; setOnClickListener { moveSubtitles(DEPTH_STEP) } })
    depthLabel = TextView(ctx).apply { setTextColor(Color.LTGRAY); setPadding(16, 0, 0, 0) }
    row.addView(depthLabel)
    root.addView(row)
    updateLabels()
    return root
  }

  private fun toggleEnvironment() {
    passthrough = !passthrough
    applyEnvironment()
  }

  private fun applyEnvironment() {
    scene.enablePassthrough(passthrough)
    updateLabels()
  }

  private fun moveSubtitles(delta: Float) {
    subtitleDistance = (subtitleDistance + delta).coerceIn(MIN_SUBTITLE_DISTANCE, SCREEN_DISTANCE - 0.02f)
    placeSubtitles()
    updateLabels()
  }

  /**
   * Keeps the subtitles at the same angle and apparent size (bottom of the screen) while their
   * depth changes, so only the stereo depth moves.
   */
  private fun placeSubtitles() {
    val k = subtitleDistance / SCREEN_DISTANCE
    val y = 0f
    subtitleEntity?.setComponents(
        listOf(
            Transform(Pose(Vector3(0f, y, subtitleDistance), Quaternion(0f, 0f, 0f))),
            Scale(Vector3(k, k, 1f)),
        ),
    )
  }

  private fun updateLabels() {
    runOnUiThread {
      envButton?.text = if (passthrough) "Void" else "Passthrough"
      depthLabel?.text = "Subs %.2f m".format(subtitleDistance)
    }
  }

  companion object {
    // Panel registration ids are plain ints in the official samples; they need not be R.id values.
    private const val VIDEO_PANEL = 1001
    private const val SUBTITLE_PANEL = 1002
    private const val CONTROLS_PANEL = 1003

    private const val SCREEN_DISTANCE = 3.0f
    private const val SCREEN_WIDTH = 3.2f
    private const val SCREEN_HEIGHT = 1.8f
    private const val SUBTITLE_WIDTH = SCREEN_WIDTH
    private const val SUBTITLE_HEIGHT = SCREEN_HEIGHT
    private const val MIN_SUBTITLE_DISTANCE = 1.0f
    private const val DEPTH_STEP = 0.25f
  }
}
