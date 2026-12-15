package dev.jellyfinvr

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.text.Cue
import java.io.File

class PlaybackController(private val activity: Activity) {
    var onSubtitle: (List<Cue>) -> Unit = {}
    private var engine: Engine? = null
    private var stream: OriginalStream? = null
    private var screen: Surface? = null
    private var closed = false
    private var releasing = false
    private var pendingStart: Boolean? = null
    private var generation = 0
    private var clip = "reference"
    private var remote = false
    private val status = TextView(activity).apply {
        textSize = 17f
        setTextColor(Color.WHITE)
        text = "Preparing video surface…"
    }

    private fun LinearLayout.button(label: String, action: Button.() -> Unit) {
        addView(Button(activity).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun LinearLayout.row(block: LinearLayout.() -> Unit) {
        addView(LinearLayout(activity).apply(block))
    }

    private val panel by lazy {
        ScrollView(activity).apply {
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                row {
                    button("Reference") {
                        stop()
                        clip = if (clip == "reference") "remux" else "reference"
                        text = clip.replaceFirstChar { it.uppercase() }
                    }
                    button("Local file") {
                        stop()
                        remote = !remote
                        text = if (remote) "Jellyfin" else "Local file"
                    }
                    button("Start Media3") { start(false) }
                    button("Start mpv") { start(true) }
                }
                row {
                    button("Play / pause") { engine?.toggle() }
                    button("−10 s") { engine?.seekBy(-10) }
                    button("+10 s") { engine?.seekBy(10) }
                    button("Audio") { engine?.cycleAudio() }
                    button("Subtitles") { engine?.cycleSubtitle() }
                    button("Stop") { stop() }
                }
                addView(status)
            })
        }
    }

    fun controls(): View = panel

    fun surface(surface: Surface?) = activity.runOnUiThread {
        if (!closed && screen !== surface) {
            screen = surface
            stop()
        }
    }

    private fun start(useMpv: Boolean) {
        stop()
        if (closed) return
        if (releasing) {
            pendingStart = useMpv
            return
        }
        val target = screen?.takeIf { it.isValid } ?: return
        val current = generation
        val name = if (useMpv) "mpv" else "Media3"
        status.text = "Starting $name…"
        val source = try {
            if (remote) {
                val config = File(activity.filesDir, "session").readLines()
                val id = config[if (clip == "reference") 1 else 2]
                val relay = OriginalStream(config[0], id, config[3])
                stream = relay
                Uri.parse(relay.url)
            } else {
                val file = File(activity.filesDir, "$clip.mkv")
                require(file.isFile && file.length() > 0)
                Uri.fromFile(file)
            }
        } catch (_: Exception) {
            status.text = if (remote) "Check the Jellyfin session setup." else "Load $clip.mkv with the setup script."
            return
        }
        val update: (String) -> Unit = { if (current == generation) status.text = "$name · $it" }
        val captions: (List<Cue>) -> Unit = { if (current == generation) onSubtitle(it) }
        engine = if (useMpv) MpvEngine(activity, update, ::released)
            else Media3Engine(activity, update, captions)
        engine?.play(source, target)
    }

    private fun released() {
        releasing = false
        pendingStart?.let { start(it) }
    }

    private fun stop() {
        pendingStart = null
        // The old native player must disconnect from the surface before the next one starts.
        if (engine is MpvEngine) releasing = true
        generation++
        engine?.close()
        engine = null
        stream?.close()
        stream = null
        onSubtitle(emptyList())
        status.text = if (screen?.isValid == true) "Select a clip, source and player." else "Waiting for screen…"
    }

    fun pause() = activity.runOnUiThread { engine?.pause() }
    fun close() = activity.runOnUiThread {
        closed = true
        stop()
    }
}
