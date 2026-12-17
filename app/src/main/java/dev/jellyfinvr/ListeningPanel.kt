package dev.jellyfinvr

import android.content.Context
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Listening options: virtual surround for headphones or the headset's speakers, which part of
 * the sound stays on the screen, dialogue boost and night listening. Settings are saved for all
 * titles and every change is reported through [changed] at once.
 *
 * Only the Media3 player processes audio. Set [supported] false while mpv is playing and the
 * panel says so instead of offering controls that would do nothing.
 */
class ListeningPanel(
    context: Context,
    private val changed: (ListeningSettings) -> Unit,
) : LinearLayout(context) {
    var settings: ListeningSettings = ListeningSettings.load(context)
        private set

    /** Whether the current engine applies listening settings. */
    var supported = true
        set(value) {
            if (field == value) return
            field = value
            render()
        }

    /** Decoded channels of the current source, when known, to say what will happen to it. */
    var channels: Int? = null
        set(value) {
            if (field == value) return
            field = value
            render()
        }

    init {
        orientation = VERTICAL
        setPadding(0, dp(6), 0, dp(6))
        render()
    }

    private fun update(next: ListeningSettings) {
        val safe = next.safe()
        if (safe == settings) return
        settings = safe
        ListeningSettings.save(context, safe)
        render()
        changed(safe)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun render() {
        removeAllViews()
        val s = settings
        addView(TextView(context).apply {
            text = "Listening"
            textSize = 20f
            typeface = DeckStyle.MEDIUM
            setTextColor(DeckStyle.CYAN)
            setPadding(dp(8), 0, 0, 0)
            maxLines = 1
        })
        if (!supported) {
            message("Listening options work with the Media3 player. mpv plays audio unprocessed.")
            return
        }
        message(ListeningSettings.describe(s, channels))
        row("Sound") {
            ListeningMode.entries.forEach { mode ->
                tap(mode.label, s.mode == mode) { update(s.copy(mode = mode)) }
            }
        }
        val virtual = s.mode != ListeningMode.ORIGINAL
        row("Stays on screen") {
            HeadTracking.entries.forEach { tracking ->
                tap(tracking.label, virtual && s.tracking == tracking, enabled = virtual) {
                    update(s.copy(tracking = tracking))
                }
            }
        }
        row("Dialogue") {
            ListeningSettings.BOOST_STEPS.forEach { db ->
                tap(if (db == 0) "Normal" else "+$db dB", s.dialogueBoostDb == db) { update(s.copy(dialogueBoostDb = db)) }
            }
        }
        row("Night") {
            tap("Off", !s.night) { update(s.copy(night = false)) }
            tap("Quieter peaks", s.night) { update(s.copy(night = true)) }
        }
        message("Surround needs a 5.1 or 7.1 original the headset decodes itself. " +
            "Converted streams arrive as stereo.")
    }

    private fun message(text: String) {
        addView(TextView(context).apply {
            this.text = text
            textSize = 17f
            setTextColor(DeckStyle.MUTED)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        })
    }

    private fun row(label: String, buttons: LinearLayout.() -> Unit) {
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = label
                textSize = 18f
                setTextColor(DeckStyle.TEXT)
                setPadding(dp(8), 0, dp(8), 0)
                maxLines = 2
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.1f))
            addView(LinearLayout(context).apply(buttons), LayoutParams(0, LayoutParams.WRAP_CONTENT, 4f))
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
    }

    private fun LinearLayout.tap(label: String, selected: Boolean, enabled: Boolean = true, action: () -> Unit) {
        addView(Button(context).apply {
            theatreButton()
            backgroundTintList = theatreTint(if (selected) DeckStyle.CYAN_DEEP else DeckStyle.SURFACE)
            text = if (selected) "✓ $label" else label
            textSize = 18f
            typeface = DeckStyle.MEDIUM
            isAllCaps = false
            maxLines = 1
            minHeight = dp(64)
            minimumHeight = minHeight
            minWidth = 0
            minimumWidth = 0
            setTextColor(DeckStyle.TEXT)
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            contentDescription = if (selected) "$label, selected" else label
            setOnClickListener { if (enabled && !selected) action() }
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
    }
}
