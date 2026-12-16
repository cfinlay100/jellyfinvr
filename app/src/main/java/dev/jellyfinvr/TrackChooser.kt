package dev.jellyfinvr

import android.content.Context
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
    private val onStyle: (CaptionStyle) -> Unit = {},
) : LinearLayout(context) {
    data class State(
        val kind: TrackKind,
        /** An engine is loaded (tracks may not be known yet). */
        val playing: Boolean,
        /** The engine has reported its tracks for the current source. */
        val known: Boolean,
        val tracks: List<MediaTrack>,
        /** Null when the engine cannot shift this kind of track. */
        val delayMs: Long?,
    )

    private val defaults = PlaybackDefaults(context)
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
            else -> {
                rows(next)
                preferences(next)
                if (next.kind == TrackKind.SUBTITLE) captions(next)
            }
        }
    }

    private fun noun(kind: TrackKind) = if (kind == TrackKind.AUDIO) "an audio track" else "subtitles"

    private fun header(state: State) {
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = if (state.kind == TrackKind.AUDIO) "Audio" else "Subtitles"
                textSize = 20f
                typeface = DeckStyle.MEDIUM
                letterSpacing = 0.02f
                setTextColor(DeckStyle.CYAN)
                setPadding(dp(8), 0, 0, 0)
                maxLines = 1
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.2f))
            if (state.playing) {
                val delay = state.delayMs
                if (delay == null) {
                    addView(TextView(context).apply {
                        text = if (state.kind == TrackKind.AUDIO) "Audio delay needs mpv" else "Subtitle delay needs mpv"
                        textSize = 17f
                        setTextColor(DeckStyle.MUTED)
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

    private fun preferences(state: State) {
        val kind = state.kind
        val current = defaults.preference(kind)
        val language = TrackUi.languageKey(state.tracks.firstOrNull { it.selected }?.language)
            ?.takeIf { it.length in 2..3 }
        fun save(value: String?) {
            defaults.remember(kind, value)
            show(state)
        }
        message("For future titles · ${PlaybackDefaults.label(current)}")
        addView(LinearLayout(context).apply {
            tap("Player default", 1f, current == null) { save(null) }
            if (language != null) {
                tap("Prefer ${PlaybackDefaults.label(language)}", 1.25f, current == language) { save(language) }
            }
            if (kind == TrackKind.SUBTITLE) {
                tap("Forced only", 1f, current == PlaybackDefaults.FORCED) { save(PlaybackDefaults.FORCED) }
                tap("Always off", 1f, current == PlaybackDefaults.OFF) { save(PlaybackDefaults.OFF) }
            }
        })
    }

    private fun captions(state: State) {
        val style = defaults.captions
        fun change(next: CaptionStyle) {
            val safe = next.safe()
            defaults.captions = safe
            onStyle(safe)
            show(state)
        }
        addView(LinearLayout(context).apply {
            tap("Smaller", 1f) { change(style.copy(size = style.size - 10)) }
            tap("Text ${style.size}%", 1f, style.size != 100) { change(style.copy(size = 100)) }
            tap("Larger", 1f) { change(style.copy(size = style.size + 10)) }
            tap("Lower", 1f) { change(style.copy(lift = style.lift - 5)) }
            tap("Lift ${style.lift}%", 1f, style.lift != 0) { change(style.copy(lift = 0)) }
            tap("Higher", 1f) { change(style.copy(lift = style.lift + 5)) }
        })
    }

    private fun message(text: String) {
        addView(TextView(context).apply {
            this.text = text
            textSize = 18f
            setTextColor(DeckStyle.MUTED)
            setPadding(dp(8), dp(8), dp(8), dp(8))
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
            styled(entry.selected)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            text = label
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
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
            styled(selected)
            text = label
            maxLines = 1
            setOnClickListener { action() }
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, weight).apply { setMargins(dp(2), 0, dp(2), 0) })
    }

    /** Same rounded, hover-lit buttons as the rest of the deck. */
    private fun Button.styled(selected: Boolean) {
        theatreButton()
        backgroundTintList = theatreTint(if (selected) DeckStyle.CYAN_DEEP else DeckStyle.SURFACE)
        textSize = TEXT_SP
        typeface = DeckStyle.MEDIUM
        isAllCaps = false
        minHeight = dp(ROW_DP)
        minimumHeight = minHeight
        minWidth = 0
        minimumWidth = 0
        setTextColor(DeckStyle.TEXT)
    }

    companion object {
        const val COLUMNS = 3
        private const val TEXT_SP = 19f
        private const val ROW_DP = 72
    }
}
