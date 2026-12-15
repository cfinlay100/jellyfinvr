package dev.jellyfinvr

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The audio or subtitle list shown under the transport controls. It only renders [State] and
 * reports taps; the controller owns the engine and decides what a tap does.
 *
 * Rows are built with headset-sized touch targets here because the activity enlarges the
 * controls once when it attaches them, before these rows exist.
 */
internal class TrackChooser(
    context: Context,
    private val onPick: (TrackKind, String?) -> Unit,
    private val onDelay: (Long) -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(context) {
    data class State(
        val kind: TrackKind,
        /** An engine is loaded (tracks may not be known yet). */
        val playing: Boolean,
        /** The engine has reported its tracks for the current source. */
        val known: Boolean,
        val tracks: List<MediaTrack>,
        /** Null when the current engine can't shift subtitles. */
        val delayMs: Long?,
    )

    var state: State? = null
        private set

    init {
        orientation = VERTICAL
        visibility = GONE
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    fun hide() {
        state = null
        removeAllViews()
        visibility = GONE
    }

    fun show(next: State) {
        state = next
        removeAllViews()
        visibility = VISIBLE
        header(next)
        when {
            !next.playing -> message("Start playback to choose ${noun(next.kind)}.")
            !next.known -> message("Reading tracks…")
            else -> rows(next)
        }
    }

    private fun noun(kind: TrackKind) = if (kind == TrackKind.AUDIO) "an audio track" else "subtitles"

    private fun header(state: State) {
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = if (state.kind == TrackKind.AUDIO) "Audio" else "Subtitles"
                textSize = 20f
                setTextColor(TEAL)
                maxLines = 1
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.2f))
            if (state.kind == TrackKind.SUBTITLE && state.playing) {
                val delay = state.delayMs
                if (delay == null) {
                    addView(TextView(context).apply {
                        text = "Subtitle delay needs mpv"
                        textSize = 17f
                        setTextColor(MUTED)
                        maxLines = 1
                    }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 3f))
                } else {
                    tap("−0.5 s", 0.8f) { onDelay(-TrackUi.DELAY_JUMP_MS) }
                    tap("−0.1 s", 0.8f) { onDelay(-TrackUi.DELAY_STEP_MS) }
                    // Tapping the current delay puts it back to zero.
                    tap("Delay ${TrackUi.delayLabel(delay)}", 1.3f, selected = delay != 0L) { onDelay(0) }
                    tap("+0.1 s", 0.8f) { onDelay(TrackUi.DELAY_STEP_MS) }
                    tap("+0.5 s", 0.8f) { onDelay(TrackUi.DELAY_JUMP_MS) }
                }
            }
            tap("Done", 0.8f) { onClose() }
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun message(text: String) {
        addView(TextView(context).apply {
            this.text = text
            textSize = 18f
            setTextColor(MUTED)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        })
    }

    private fun rows(state: State) {
        val entries = mutableListOf<Entry>()
        if (state.kind == TrackKind.SUBTITLE) {
            entries += Entry(null, "Off", "No subtitles", state.tracks.none { it.selected }, true)
        }
        state.tracks.forEachIndexed { index, track ->
            entries += Entry(track.id, TrackUi.primaryLabel(track, index + 1), TrackUi.detailLabel(track),
                track.selected, track.supported)
        }
        if (state.tracks.isEmpty()) {
            message(if (state.kind == TrackKind.AUDIO) "This video has no audio tracks."
                else "This video has no subtitle tracks.")
            if (state.kind == TrackKind.AUDIO) return
        }
        entries.chunked(COLUMNS).forEach { chunk ->
            addView(LinearLayout(context).apply {
                chunk.forEach { entry -> option(entry, state.kind) }
                // Keep a short last row's buttons the same width as the rest.
                repeat(COLUMNS - chunk.size) { addView(android.view.View(context), LayoutParams(0, 0, 1f)) }
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    private data class Entry(val id: String?, val title: String, val detail: String, val selected: Boolean, val enabled: Boolean)

    private fun LinearLayout.option(entry: Entry, kind: TrackKind) {
        val label = SpannableStringBuilder(if (entry.selected) "✓ ${entry.title}" else entry.title)
        if (entry.detail.isNotEmpty()) {
            val start = label.length
            label.append('\n').append(entry.detail)
            label.setSpan(RelativeSizeSpan(0.78f), start, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        addView(Button(context).apply {
            text = label
            textSize = TEXT_SP
            isAllCaps = false
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            minHeight = dp(ROW_DP)
            minimumHeight = minHeight
            minWidth = 0
            minimumWidth = 0
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(if (entry.selected) ACTIVE else IDLE)
            isEnabled = entry.enabled
            alpha = if (entry.enabled) 1f else 0.45f
            contentDescription = listOf(entry.title, entry.detail, if (entry.selected) "selected" else null)
                .filter { !it.isNullOrEmpty() }.joinToString(", ")
            // Re-picking the current track would only interrupt it.
            setOnClickListener { if (!entry.selected && entry.enabled) onPick(kind, entry.id) }
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
    }

    private fun LinearLayout.tap(label: String, weight: Float, selected: Boolean = false, action: () -> Unit) {
        addView(Button(context).apply {
            text = label
            textSize = TEXT_SP
            isAllCaps = false
            maxLines = 1
            minHeight = dp(ROW_DP)
            minimumHeight = minHeight
            minWidth = 0
            minimumWidth = 0
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(if (selected) ACTIVE else IDLE)
            setOnClickListener { action() }
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, weight).apply { setMargins(dp(2), 0, dp(2), 0) })
    }

    companion object {
        const val COLUMNS = 3
        private const val TEXT_SP = 19f
        private const val ROW_DP = 72
        private val IDLE = Color.rgb(38, 63, 86)
        private val ACTIVE = Color.rgb(0, 122, 110)
        private val TEAL = Color.rgb(114, 234, 221)
        private val MUTED = Color.rgb(196, 204, 212)
    }
}
