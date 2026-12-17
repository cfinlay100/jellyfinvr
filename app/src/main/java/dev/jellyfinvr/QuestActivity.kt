package dev.jellyfinvr

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import androidx.media3.common.text.Cue
import androidx.media3.ui.SubtitleView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.meta.spatial.core.ComponentBase
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.core.Vector2
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.DepthTest
import com.meta.spatial.runtime.PanelSceneObject
import com.meta.spatial.runtime.ReferenceSpace
import com.meta.spatial.runtime.SessionState
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.DpDisplayOptions
import com.meta.spatial.isdk.IsdkSystem
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.toolkit.PanelInputOptions
import com.meta.spatial.toolkit.Visible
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
      controller.onFrameRate = ::matchRefresh
      controller.displayHz = { if (sceneReady && wasFocused) scene.getConfirmedFrameRate() else null }
      controller.onReported = { if (!watching) home?.refresh() }
      controller.onAspect = { ratio ->
        sourceAspect = ratio
        applyVideoCrop()
        val shown = aspectChoice.applied(ratio, customAspect)
        if (watching && shown != displayLayout.aspect) {
          displayLayout = displayLayout.copy(aspect = shown).clamped()
          // Recalculate the maximum picture bounds when the source aspect changes.
          layoutScene()
        }
      }
      controller.onCaptionStyle = ::applyCaptionStyle
      controller.onSubtitle = { text ->
        runOnUiThread {
          pendingSubtitle = text
          showSubtitle(text)
        }
      }
    }
  }

  private var home: HomePanel? = null
  private var controlEntity: Entity? = null
  private var screenEntity: Entity? = null
  private var watching = false
  private var subtitleEntity: Entity? = null
  private var subtitleView: SubtitleView? = null
  private var pendingSubtitle = emptyList<Cue>()

  // The surroundings the viewer chose for watching; the browser always shows passthrough.
  private var surroundings = Surroundings.PASSTHROUGH
  private var environment = SurroundingsPlan(passthrough = true, cinema = false)
  private val roomMeshes = RoomMeshes(this)
  private val cinema = CinemaStage.spatial(roomMeshes)
  private var sceneReady = false
  private var displayLayout = ScreenLayout()
  /** The source's own shape, and the viewer's saved choice of how to show it. */
  private var sourceAspect = ScreenLayout.BASE_ASPECT
  private var aspectChoice = AspectChoice.ORIGINAL
  private var customAspect = ScreenLayout.BASE_ASPECT
  private var cropZoom = 100
  private var videoPanel: PanelSceneObject? = null
  private var customLabel: Button? = null
  private var cropButton: Button? = null
  private var aspectButtons = emptyMap<AspectChoice, Button>()
  private var deck: PlayerDeck? = null
  private var lights: HouseLights? = null
  private var roomNote: TextView? = null
  private var brightness = 65
  /** Degrees the picture wraps through; see [ScreenCurve]. Flat unless the viewer curves it. */
  private var curve = ScreenCurve.FLAT
  private val screenShape = CurvedPanel(SCREEN_WIDTH, SCREEN_HEIGHT)
  private val subtitleShape = CurvedPanel(SUBTITLE_WIDTH, SUBTITLE_HEIGHT)
  private var controlsCollapsed = false
  private val motion = PanelMotion()
  private val panelMode: PanelMode
    get() = when {
      !watching -> PanelMode.LIBRARY
      environment.cinema -> PanelMode.CINEMA
      else -> PanelMode.FLOATING
    }
  private var moveControlsOnly = false
  private var moveButton: Button? = null
  private var zoomResetButton: Button? = null
  private var draggingControls = false
  private var grabbing = false
  private var panelScale = 1f
  private var saveArmed = false
  private var screenTab = ScreenTab.SIZE
  private var adjustments: ScreenAdjustments? = null
  private var sizeLabel: TextView? = null
  private var passthroughButton: Button? = null
  private var voidButton: Button? = null
  private var cinemaButton: Button? = null
  private var orbitButton: Button? = null
  private var orbit = false
  private var saveButton: Button? = null
  private var resetSlotsButton: Button? = null
  private var slotButtons = emptyMap<PresetSlot, Button>()
  private var syncControls: () -> Unit = {}
  private var wasFocused = false
  private val ui = Handler(Looper.getMainLooper())
  private val disarmSave = Runnable { armSave(false) }

  private val prefs get() = getSharedPreferences("theatre", MODE_PRIVATE)
  private val presets by lazy {
    PresetBank(object : PresetStorage {
      override fun get(key: String) = prefs.getString(key, null)
      override fun put(key: String, value: String) = prefs.edit().putString(key, value).apply()
      override fun remove(key: String) = prefs.edit().remove(key).apply()
    })
  }

  override fun registerFeatures(): List<SpatialFeature> = listOf(VRFeature(this))

  override fun onCreate(savedInstanceState: android.os.Bundle?) {
    super.onCreate(savedInstanceState)
    kotlin.concurrent.thread(name = "subtitle-cleanup", isDaemon = true) {
      runCatching { ExternalSubtitles.sweep(cacheDir) }
    }
    displayLayout = ScreenLayout(
        size = prefs.getFloat("size", ScreenLayout.DEFAULT_SIZE),
        distance = prefs.getFloat("distance", SCREEN_DISTANCE),
        elevation = prefs.getFloat("elevation", 0f),
        subtitleOffset = prefs.getFloat("subtitleOffset", ScreenLayout.DEFAULT_SUBTITLE_OFFSET),
    ).clamped()
    brightness = prefs.getInt("houseLights", 65).coerceIn(0, 100)
    orbit = prefs.getBoolean("orbit", false)
    customAspect = AspectChoice.CUSTOM.applied(sourceAspect,
        prefs.getFloat(AspectChoice.CUSTOM_PREF, ScreenLayout.BASE_ASPECT))
    cropZoom = prefs.getInt(AspectChoice.CROP_PREF, 100).coerceIn(100, 150)
    curve = ScreenCurve.restore(prefs.getInt(ScreenCurve.PREF, ScreenCurve.FLAT))
    aspectChoice = AspectChoice.restore(prefs.getString(AspectChoice.PREF, null))
    surroundings = Surroundings.restore(
        prefs.getString(Surroundings.PREF, null), prefs.getBoolean(Surroundings.LEGACY_PREF, true))
  }

  override fun onSceneReady() {
    super.onSceneReady()
    roomMeshes.register(systemManager.findSystem<com.meta.spatial.toolkit.MeshCreationSystem>())
    sceneReady = true
    scene.setReferenceSpace(ReferenceSpace.LOCAL)
    // The sticks drive focus or zoom. Avoid also scrolling whichever panel the ray crosses.
    scene.setPanelControllerScrollFactor(0f)
    systemManager.findSystem<LocomotionSystem>().enableLocomotion(false)
    applyEnvironment()

    screenEntity = Entity.create(
        listOf(
            Panel(VIDEO_PANEL, MeshCollision.NoCollision),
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
    controlEntity = Entity.create(
        listOf(
            Panel(CONTROLS_PANEL),
            Transform(Pose(Vector3(0f, 0f, 1.5f), Quaternion(0f, 0f, 0f))),
            Visible(true),
        ),
    )
    systemManager.registerSystem(QuestInput(
        focused = { wasFocused && sceneReady },
        mode = { panelMode },
        hidden = { controlsCollapsed },
        updateHead = { if (playback.trackingHead) {
          val forward = pictureRotation().inverse() * scene.getViewerPose().forward()
          playback.headYaw(Math.toDegrees(kotlin.math.atan2(forward.x, forward.z).toDouble()).toFloat())
        } },
        zoomBy = { delta -> runOnUiThread {
          if (sceneReady && wasFocused && panelMode == PanelMode.FLOATING && motion.zoomBy(displayLayout, delta)) {
            placeScreen()
            if (adjustments?.isShown == true) updateSizeLabel()
          }
        } },
        action = { command -> runOnUiThread { handleShortcut(command) } },
        grabFrame = ::gripFrame,
        grab = { held, controls -> runOnUiThread { setGrabbing(held, controls) } },
        move = { delta -> runOnUiThread { movePanel(delta) } },
        handsChanged = { hands -> runOnUiThread {
          controlEntity?.setComponent(Panel(if (hands) CONTROLS_HAND_PANEL else CONTROLS_PANEL))
        } },
    ))
    layoutScene()
  }

  private fun handleShortcut(command: PanelAction) {
    if (!wasFocused || !sceneReady) return
    if (command == PanelAction.BACK) {
      if (grabbing) return
      if (watching) deck?.goBack() else home?.goBack()
      return
    }
    if (!watching) {
      if (grabbing) return
      val key = when (command) {
        PanelAction.UP -> KeyEvent.KEYCODE_DPAD_UP
        PanelAction.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
        PanelAction.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
        PanelAction.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
        PanelAction.SELECT -> KeyEvent.KEYCODE_DPAD_CENTER
        PanelAction.CENTRE -> {
          motion.centre(panelMode)
          placeControls()
          return
        }
        else -> return
      }
      home?.navigate(key)
      return
    }
    when (command) {
      PanelAction.CENTRE -> {
        if (grabbing) return
        armControls(false)
        motion.centre(panelMode)
        motion.resetControls(panelMode)
        layoutScene()
      }
      PanelAction.TOGGLE_PLAY -> playback.quickToggle()
      PanelAction.REVEAL -> setCollapsed(false)
      else -> Unit
    }
  }

  private fun gripFrame(ray: Pose): Quaternion? {
    if (!watching) return null
    val picture = pictureRotation()
    if (panelMode == PanelMode.CINEMA || moveControlsOnly) return picture
    if (controlsCollapsed) return null
    val bar = deck ?: return null
    val height = (bar.parent as? View)?.height ?: return null
    if (height <= 0) return null
    val inverse = (picture * motion.controls(displayLayout, panelMode).rotation()).inverse()
    val origin = inverse * ray.t
    val direction = inverse * ray.forward()
    return if (hitsDeck(origin.x, origin.y, origin.z, direction.x, direction.y, direction.z,
            bar.height.toFloat() / height)) picture else null
  }

  private fun setGrabbing(held: Boolean, controls: Boolean = false) {
    draggingControls = held && controls
    grabbing = held
    deck?.setGrabbing(held)
    if (!held) armControls(false)
  }

  private fun armControls(armed: Boolean) {
    if (moveControlsOnly == armed) return
    moveControlsOnly = armed
    moveButton?.text = if (armed) "Cancel move" else "Move controls"
    updateLabels()
  }

  private fun movePanel(delta: Aim) {
    if (!grabbing || !sceneReady || !wasFocused) return
    motion.move(displayLayout, panelMode, draggingControls, delta)
    placeControls()
    if (watching && !draggingControls && panelMode == PanelMode.FLOATING) placeScreen()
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
              panelSetup = { panel, _ -> attachCurved(screenShape, panel) },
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
              panelSetupWithRootView = { _, panel, _ ->
                // A curved screen's layer is centred on its axis, near the viewer, so the compositor's
                // distance order can no longer be trusted: captions are lifted above the picture.
                panel.panelShapeConfig?.layerConfig?.zIndex = SUBTITLE_LAYER
                panel.layer?.setZIndex(SUBTITLE_LAYER)
                attachCurved(subtitleShape, panel)
              },
          ),
          controlsRegistration(CONTROLS_PANEL,
              // The SDK default also clicks with A/X, which are dedicated transport keys.
              ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR),
          // A hand pinch arrives as A/X rather than a trigger; this copy is shown while hands are tracked.
          controlsRegistration(CONTROLS_HAND_PANEL, ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR or
              ButtonBits.ButtonA or ButtonBits.ButtonX),
      )

  // Pause when the system menu takes focus (FOCUSED -> VISIBLE); do not auto-resume.
  override fun onSessionStateChanged(state: SessionState) {
    super.onSessionStateChanged(state)
    val lostFocus = wasFocused && state != SessionState.FOCUSED
    wasFocused = state == SessionState.FOCUSED
    matchRefresh(movieRate)
    if (wasFocused) {
      // Coming back from the system menu: make sure the chosen surroundings are still applied.
      if (sceneReady) applyEnvironment()
    } else if (lostFocus) {
      setGrabbing(false)
      playback.pause()
      home?.pauseMusic()
    }
  }

  private var originalRate: Float? = null
  private var movieRate = 0f

  private fun matchRefresh(fps: Float) {
    movieRate = fps
    if (!sceneReady) return
    runCatching {
      if (fps <= 0f || !wasFocused) {
        originalRate?.let { scene.setPreferredDisplayRate(it) }
        originalRate = null
      } else {
        val current = scene.getConfirmedFrameRate().takeIf { it.isFinite() && it > 0f } ?: return
        val preferred = FrameRates.bestRefreshRate(fps, listOf(72f,80f,90f,120f), current) ?: return
        if (preferred != current && scene.setPreferredDisplayRate(preferred) && originalRate == null) {
          originalRate = current
        }
      }
    }
  }

  override fun onSpatialShutdown() {
    matchRefresh(0f)
    sceneReady = false
    deck?.exit()
    ui.removeCallbacks(disarmSave)
    videoPanel = null
    screenShape.detach()
    subtitleShape.detach()
    cinema.hide()
    home?.close()
    playback.surface(null)
    playback.close()
    super.onSpatialShutdown()
  }

  private fun subtitleTextView(ctx: Context): View =
      SubtitleView(ctx).apply {
        subtitleView = this
        applyCaptionStyle(PlaybackDefaults(ctx).captions)
        setBackgroundColor(Color.TRANSPARENT)
        showSubtitle(pendingSubtitle)
      }

  private fun applyCaptionStyle(style: CaptionStyle) {
    subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * style.scale)
    subtitleView?.setBottomPaddingFraction(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION + style.lift / 100f)
  }

  // Clip only the decoder texture. Panel geometry and the separate caption layer stay in place.
  private fun applyVideoCrop() {
    val crop = aspectChoice.crop(sourceAspect, cropZoom)
    videoPanel?.layer?.setClip(Vector2(crop.horizontal, crop.vertical),
        Vector2(1f - crop.horizontal, 1f - crop.vertical))
  }

  private fun showSubtitle(cues: List<Cue>) {
    subtitleView?.setCues(cues)
  }

  private fun controlsView(ctx: Context): View {
    val frame = FrameLayout(ctx)
    val room = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    deck?.exit()
    val controls = playback.controls()
    for (view in listOf(controls, playback.picture, playback.listening)) {
      (view.parent as? ViewGroup)?.removeView(view)
    }

    fun LinearLayout.section(name: String) {
      addView(TextView(ctx).apply {
        text = name
        textSize = 18f
        typeface = DeckStyle.MEDIUM
        setTextColor(DeckStyle.CYAN)
        setPadding(dp(ctx, 8f), dp(ctx, 12f), 0, dp(ctx, 4f))
      })
    }
    fun LinearLayout.line(block: LinearLayout.() -> Unit) {
      addView(
          LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            block()
          },
          LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
      )
    }
    fun LinearLayout.tap(title: String, onClick: () -> Unit): Button =
        Button(ctx).apply {
              theatreButton()
              text = title
              isAllCaps = false
              setTextColor(Color.WHITE)
              setTextSize(TypedValue.COMPLEX_UNIT_SP, TAP_TEXT_SP)
              minHeight = dp(ctx, TAP_HEIGHT_DP)
              minimumHeight = minHeight
              backgroundTintList = theatreTint(BUTTON_TINT)
              setOnClickListener { onClick() }
            }
            .also { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
    fun adjust(change: (ScreenLayout) -> ScreenLayout) {
      displayLayout = change(displayLayout).clamped()
      layoutScene()
      persist()
      updateLabels()
    }

    sizeLabel = TextView(ctx).apply {
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
      setPadding(8, 0, 8, 8)
    }
    val screen = ScreenPages(ctx) { tab ->
      screenTab = tab
      armSave(false)
      armControls(false)
      updateSizeLabel()
    }
    val sizing = screen[ScreenTab.SIZE]
    val fit = screen[ScreenTab.FIT]
    val placement = screen[ScreenTab.CONTROLS]
    val slots = screen[ScreenTab.PRESETS]
    screen.addView(sizeLabel)
    adjustments = ScreenAdjustments(ctx,
        resize = { size -> motion.clearZoom(); adjust { it.copy(size = size) } },
        distance = { metres -> adjust { it.copy(distance = metres) } },
        tilt = { degrees -> adjust { it.copy(elevation = degrees) } })
    sizing.addView(adjustments)
    sizing.line {
      zoomResetButton = tap("100%") {
        motion.resetZoom()
        placeScreen()
        updateSizeLabel()
      }
      tap("Reset screen") {
        setCurve(ScreenCurve.FLAT)
        motion.clearZoom()
        motion.centre(panelMode)
        motion.resetControls(panelMode)
        armControls(false)
        adjust { ScreenLayout(aspect = it.aspect) }
      }
    }
    fun picture(choice: AspectChoice, custom: Float = customAspect, zoom: Int = cropZoom) {
      aspectChoice = choice
      customAspect = AspectChoice.CUSTOM.applied(sourceAspect, custom)
      cropZoom = zoom
      prefs.edit().putString(AspectChoice.PREF, choice.key)
          .putFloat(AspectChoice.CUSTOM_PREF, customAspect).putInt(AspectChoice.CROP_PREF, cropZoom).apply()
      adjust { it.copy(aspect = choice.applied(sourceAspect, customAspect)) }
      applyVideoCrop()
    }
    fit.section("Aspect ratio")
    fit.line {
      aspectButtons = AspectChoice.entries.filter { it != AspectChoice.CUSTOM }.associateWith { choice ->
        tap(choice.label) { picture(choice, zoom = if (choice == AspectChoice.ORIGINAL) 100 else cropZoom) }
      }
    }
    val customFit = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fit.line {
      tap("Custom ratio and crop") {
        customFit.visibility = if (customFit.visibility == View.VISIBLE) View.GONE else View.VISIBLE
      }
    }
    fit.addView(customFit)
    customFit.visibility = if (aspectChoice == AspectChoice.CUSTOM || cropZoom != 100) View.VISIBLE else View.GONE
    customFit.line {
      tap("Narrower") { picture(AspectChoice.CUSTOM, displayLayout.aspect - .05f) }
      customLabel = tap("Custom") { picture(AspectChoice.CUSTOM) }
      tap("Wider") { picture(AspectChoice.CUSTOM, displayLayout.aspect + .05f) }
      cropButton = tap("Crop") { picture(aspectChoice, zoom = if (cropZoom >= 150) 100 else cropZoom + 10) }
    }
    slots.section("Viewing presets")
    slots.line {
      slotButtons = PresetSlot.values().associateWith { slot -> tap(slot.label) { usePreset(slot) } }
    }
    slots.line {
      saveButton = tap("Save…") { armSave(!saveArmed) }
      resetSlotsButton = tap("Reset slots") {
        presets.resetAll()
        armSave(false)
        updateLabels("Couch, desk and bed restored to defaults")
      }
    }
    placement.section("Playback bar")
    placement.line {
      moveButton = tap("Move controls") { armControls(!moveControlsOnly) }
      tap("Reset controls") {
        armControls(false)
        motion.resetControls(panelMode)
        placeControls()
      }
    }
    placement.section("Subtitle depth")
    placement.line {
      tap("Nearer") { moveSubtitles(-DEPTH_STEP) }
      tap("Farther") { moveSubtitles(DEPTH_STEP) }
    }
    fit.section("Curvature")
    fit.line {
      tap("Flatter") { setCurve(ScreenCurve.step(curve, -1)) }
      tap("More curve") { setCurve(ScreenCurve.step(curve, +1)) }
    }
    home?.close()
    val browser = HomePanel(ctx,
        play = { account, title, resume ->
          showPlayer()
          playback.openTitle(account, title, resume)
        },
        lab = { showPlayer(lab = true); playback.lab(false) },
        demo = { showPlayer(); playback.lab(true) },
    )
    home = browser
    room.line {
      passthroughButton = tap(Surroundings.PASSTHROUGH.label) { choose(Surroundings.PASSTHROUGH) }
      voidButton = tap(Surroundings.VOID.label) { choose(Surroundings.VOID) }
      cinemaButton = tap(Surroundings.CINEMA.label) { chooseCinema(false) }
      orbitButton = tap("Orbit") { chooseCinema(true) }
    }
    lights = HouseLights(ctx, brightness) { level ->
      if (brightness != level) {
        brightness = level
        prefs.edit().putInt("houseLights", level).apply()
        if (environment.cinema) applyEnvironment()
      }
    }
    room.addView(lights)
    roomNote = TextView(ctx).apply {
      textSize = 21f
      setTextColor(Color.WHITE)
    }
    room.addView(roomNote)
    val root = PlayerDeck(ctx, playback, screen, room, ::setCollapsed, { armSave(false); armControls(false) }) {
      // Back can also be pressed with the controls and panel input disabled.
      setCollapsed(false)
      deck?.exit()
      playback.back()
      watching = false
      controlsCollapsed = false
      armSave(false)
      applyEnvironment()
      layoutScene()
      syncControls()
      browser.refresh()
    }
    deck = root
    if (watching) root.open(false)
    frame.addView(root, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    frame.addView(browser.view)
    syncControls = {
      root.visibility = if (watching && !controlsCollapsed) View.VISIBLE else View.GONE
      browser.view.visibility = if (watching) View.GONE else View.VISIBLE
    }
    updateLabels()
    armSave(false)
    syncControls()
    return frame
  }

  private fun showPlayer(lab: Boolean = false) {
    deck?.open(lab)
    watching = true
    applyEnvironment()
    syncControls()
    layoutScene()
  }

  private fun setCollapsed(collapsed: Boolean) {
    if (!watching || controlsCollapsed == collapsed || (collapsed && grabbing)) return
    controlsCollapsed = collapsed
    if (collapsed) armControls(false)
    if (!collapsed) deck?.restored()
    armSave(false)
    syncControls()
    controlEntity?.setComponent(Visible(!collapsed))
    systemManager.tryFindSystem<IsdkSystem>()?.active = !collapsed
  }

  private fun dp(ctx: Context, value: Float) =
      TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, ctx.resources.displayMetrics).toInt()

  private fun usePreset(slot: PresetSlot) {
    if (saveArmed) {
      presets.save(slot, motion.layout(displayLayout, panelMode))
      armSave(false)
      updateLabels("Saved ${slot.label}")
    } else {
      motion.clearZoom()
      motion.centre(panelMode)
      displayLayout = presets.load(slot).applyTo(displayLayout)
      layoutScene()
      persist()
      updateLabels("Loaded ${slot.label}")
    }
  }

  /** Saving is a two-step action (Save…, then a slot) so a stray tap never overwrites a preset. */
  private fun armSave(armed: Boolean) {
    saveArmed = armed
    ui.removeCallbacks(disarmSave)
    if (armed) ui.postDelayed(disarmSave, SAVE_TIMEOUT_MS)
    for ((slot, button) in slotButtons) button.text = if (armed) "Save ${slot.label}" else slot.label
    saveButton?.text = if (armed) "Cancel" else "Save…"
    resetSlotsButton?.visibility = if (armed) View.VISIBLE else View.GONE
  }

  private fun layoutScene() {
    placeControls()
    placeScreen()
  }

  private fun Aim.rotation() = Quaternion(0f, yaw, 0f) * Quaternion(pitch, 0f, 0f)

  private fun oriented(rotation: Quaternion, distance: Float) =
      Pose(rotation * Vector3(0f, 0f, distance), rotation)

  private fun pictureRotation() = if (watching) motion.picture(displayLayout, panelMode).rotation()
      else Quaternion(180f, 0f, 0f)

  private fun placeControls() {
    val entity = controlEntity ?: return
    val scale = if (watching) ScreenLayout.CONTROLS_SCALE else 1f
    val pose = if (watching) {
      // Compose in picture space so a custom offset follows both yaw and recline.
      val local = motion.controls(displayLayout, panelMode).rotation()
      oriented(pictureRotation() * local, ScreenLayout.CONTROLS_DISTANCE)
    } else oriented(motion.library.rotation(), 1.5f)
    if (panelScale != scale) {
      panelScale = scale
      entity.setComponent(Scale(Vector3(scale, scale, 1f)))
    }
    entity.setComponent(Transform(pose))
  }

  private fun placeScreen() {
    val settings = motion.layout(displayLayout, panelMode)
    screenEntity?.setComponents(
        placed(screenShape, settings, settings.distance, 1f, SCREEN_WIDTH, SCREEN_HEIGHT))
    placeSubtitles()
    // Captions that could not curve flatten the picture too, so the two never disagree.
    if (subtitleShape.failed && screenShape.applied != null) {
      screenEntity?.setComponents(
          placed(screenShape, settings, settings.distance, 1f, SCREEN_WIDTH, SCREEN_HEIGHT))
    }
    // The room grows to clear the picture; a failed refit drops to the void.
    if (cinema.shown && !cinema.show(settings, brightness, orbit)) applyEnvironment()
  }

  /** Instant switch: only the passthrough layer and the cinema's own entities change, playback is untouched. */
  private fun choose(choice: Surroundings) {
    surroundings = choice
    prefs.edit()
        .putString(Surroundings.PREF, choice.key)
        .putBoolean(Surroundings.LEGACY_PREF, choice == Surroundings.PASSTHROUGH)
        .apply()
    // Picking the cinema again is a fresh attempt after an earlier failure.
    if (choice == Surroundings.CINEMA) cinema.retry()
    applyEnvironment()
  }

  private fun chooseCinema(space: Boolean) {
    orbit = space
    prefs.edit().putBoolean("orbit", orbit).apply()
    choose(Surroundings.CINEMA)
  }

  private fun applyEnvironment() {
    // Browsing always shows the room so the library can be used safely; watching uses the choice.
    var plan = SurroundingsPlan.of(watching, surroundings, cinemaAvailable = !cinema.failed)
    if (plan.cinema && !cinema.show(displayLayout, brightness, orbit)) {
      plan = SurroundingsPlan.of(watching, surroundings, cinemaAvailable = false)
    }
    if (!plan.cinema) cinema.hide()
    scene.enablePassthrough(plan.passthrough)
    val changedAnchor = environment.cinema != plan.cinema
    environment = plan
    if (changedAnchor) {
      setGrabbing(false)
      layoutScene()
    }
    val fellBack = watching && surroundings == Surroundings.CINEMA && !plan.cinema
    updateLabels(if (fellBack) "Cinema unavailable, showing Void" else null)
  }

  private fun moveSubtitles(delta: Float) {
    val depth = (displayLayout.subtitleDistance + delta).coerceIn(1f, displayLayout.distance - .02f)
    displayLayout = displayLayout.copy(subtitleOffset = displayLayout.distance - depth).clamped()
    placeSubtitles()
    persist()
    updateLabels()
  }

  private fun placeSubtitles() {
    val layout = motion.layout(displayLayout, panelMode)
    subtitleEntity?.setComponents(placed(
        subtitleShape, layout, layout.subtitleDistance, layout.subtitleScale, SUBTITLE_WIDTH, SUBTITLE_HEIGHT))
  }

  /**
   * Pose and scale for the picture or its captions, [shrink] times the picture's size at [distance].
   * A flat panel scales each axis to fit the picture. A curved one keeps the picture's shape in its
   * cylinder and scales uniformly about the axis, which sits behind the centre by the radius.
   * Captions use the same curve shrunk toward the eye, so they stay over the same part of the picture.
   */
  private fun placed(
      panel: CurvedPanel,
      layout: ScreenLayout,
      distance: Float,
      shrink: Float,
      width: Float,
      height: Float,
  ): List<ComponentBase> {
    val wanted = CurvedShape.of(shownCurve, layout.aspect, width, height)
    // A failed curve can rebuild a flat layer and clear its clip even when the shape is unchanged.
    val rebuilt = panel.show(wanted)
    if (panel === screenShape && rebuilt) applyVideoCrop()
    val rotation = pictureRotation()
    val shape = panel.applied ?: return listOf(
        Transform(oriented(rotation, distance)),
        Scale(Vector3(layout.widthScale * shrink, layout.heightScale * shrink, 1f)),
    )
    val scale = layout.size * shrink
    return listOf(
        Transform(oriented(rotation, shape.axisDistance(distance, scale))),
        Scale(Vector3(scale, scale, scale)),
    )
  }

  /** Remember a newly created panel, then give it the current curve once the frame settles. */
  private fun attachCurved(shape: CurvedPanel, panel: PanelSceneObject) {
    shape.attach(panel)
    if (shape === screenShape) {
      videoPanel = panel
      applyVideoCrop()
    }
    ui.post { if (sceneReady) placeScreen() }
  }

  private fun setCurve(degrees: Int) {
    if (degrees == curve) return
    curve = degrees
    prefs.edit().putInt(ScreenCurve.PREF, degrees).apply()
    placeScreen()
    updateLabels(if (shownCurve != curve) "Curved screen unavailable, staying flat" else null)
  }

  /** The curve actually on screen: flat for the rest of the session once a reshape has failed. */
  private val shownCurve: Int
    get() = if (screenShape.failed || subtitleShape.failed) ScreenCurve.FLAT else curve

  private fun persist() {
    prefs.edit()
        .putFloat("size", displayLayout.size)
        .putFloat("distance", displayLayout.distance)
        .putFloat("elevation", displayLayout.elevation)
        .putFloat("subtitleOffset", displayLayout.subtitleOffset)
        .apply()
  }

  private fun updateLabels(note: String? = null) {
    runOnUiThread {
      val active = theatreTint(ACTIVE_TINT)
      val idle = theatreTint(BUTTON_TINT)
      val current = environment.shown
      lights?.orbit(orbit)
      lights?.visibility = if (environment.cinema) View.VISIBLE else View.GONE
      roomNote?.text = when {
        watching && surroundings == Surroundings.CINEMA && !environment.cinema -> "Cinema unavailable. Select Cinema to retry."
        environment.cinema && orbit -> "Adjust the sky without changing picture brightness."
        environment.cinema -> "Adjust the auditorium lighting without changing picture brightness."
        else -> "Choose Cinema to adjust the house lights."
      }
      customLabel?.text = String.format(java.util.Locale.ROOT, "Custom %.2f:1", customAspect)
      customLabel?.backgroundTintList = if (aspectChoice == AspectChoice.CUSTOM) active else idle
      cropButton?.text = "Crop $cropZoom%"
      aspectButtons.forEach { (choice, button) -> button.backgroundTintList = if (choice == aspectChoice) active else idle }
      passthroughButton?.backgroundTintList = if (current == Surroundings.PASSTHROUGH) active else idle
      voidButton?.backgroundTintList = if (current == Surroundings.VOID) active else idle
      cinemaButton?.backgroundTintList = if (current == Surroundings.CINEMA && !orbit) active else idle
      orbitButton?.backgroundTintList = if (current == Surroundings.CINEMA && orbit) active else idle
      moveButton?.visibility = if (environment.cinema) View.GONE else View.VISIBLE
      zoomResetButton?.visibility = if (environment.cinema) View.GONE else View.VISIBLE
      updateSizeLabel(note)
    }
  }

  private fun updateSizeLabel(note: String? = null) {
    val label = sizeLabel ?: return
    adjustments?.display(motion.layout(displayLayout, panelMode))
    val text = when {
      moveControlsOnly -> "Hold either grip to move the controls. Release to link them here."
      note != null -> note
      screenTab == ScreenTab.CONTROLS ->
          "Subtitles  %.2f m away".format(displayLayout.subtitleDistance)
      screenTab == ScreenTab.FIT ->
          "Screen  ${ScreenCurve.label(shownCurve)}"
      else -> ""
    }
    if (label.text != text) label.text = text
  }

  private fun controlsRegistration(id: Int, clickButtons: Int) =
    ViewPanelRegistration(
        id,
        dynamicViewCreator = { _, ctx -> controlsView(ctx) },
        settingsCreator = {
          UIPanelSettings(
              shape = QuadShapeOptions(width = ScreenLayout.CONTROLS_WIDTH, height = ScreenLayout.CONTROLS_HEIGHT),
              display = DpDisplayOptions(width = 1200f, height = 720f),
              input = PanelInputOptions(clickButtons = clickButtons),
          )
        },
        panelSetupWithRootView = { _, panel, _ ->
          // Video uses layer 0 and captions layer 1. The panel mask must also clear nearer cinema
          // geometry, while retaining the normal transparent pixels and pointer rendering.
          panel.panelShapeConfig?.layerConfig?.zIndex = CONTROLS_LAYER // Retain priority on surface resize.
          panel.layer?.setZIndex(CONTROLS_LAYER)
          panel.materials?.forEach { it.setDepthTest(DepthTest.ALWAYS) }
        },
    )

  companion object {
    // Panel registration ids are plain ints in the official samples; they need not be R.id values.
    private const val VIDEO_PANEL = 1001
    private const val SUBTITLE_PANEL = 1002
    private const val CONTROLS_PANEL = 1003
    private const val CONTROLS_HAND_PANEL = 1004

    private const val SCREEN_DISTANCE = 3.0f
    private const val SCREEN_WIDTH = 3.2f
    private const val SCREEN_HEIGHT = 1.8f
    private const val SUBTITLE_WIDTH = SCREEN_WIDTH
    private const val SUBTITLE_HEIGHT = SCREEN_HEIGHT
    private const val DEPTH_STEP = 0.25f
    private const val SUBTITLE_LAYER = 1
    private const val CONTROLS_LAYER = 2

    private const val TAP_HEIGHT_DP = 80f
    private const val TAP_TEXT_SP = 22f
    private const val SAVE_TIMEOUT_MS = 8000L
    private val BUTTON_TINT = DeckStyle.SURFACE
    private val ACTIVE_TINT = DeckStyle.CYAN_DEEP
  }
}
