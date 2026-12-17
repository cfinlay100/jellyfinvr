package dev.jellyfinvr

import android.content.Context
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/**
 * Tone mapping and picture adjustments for the title being watched. Every change is reported
 * through [changed] straight away, so the picture updates while the panel is open, and is saved
 * against the title [bind] last named. The lab has no title, so its changes last only until the
 * next [bind].
 */
internal class PicturePanel(
    context: Context,
    private val changed: (PictureSettings) -> Unit,
    private val store: PictureStore = PictureStore(context),
) : LinearLayout(context) {
    var settings = PictureSettings()
        private set
    private var title: String? = null

    /**
     * Whether the current engine applies picture settings. Media3 decodes with MediaCodec
     * straight into the compositor's surface, so the panel explains that instead.
     */
    var mpv = true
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

    /** Shows the settings saved for [key], an opaque per-title identifier, and reports them. */
    fun bind(key: String?) {
        title = key
        settings = key?.let(store::load) ?: PictureSettings()
        render()
        changed(settings)
    }

    private fun update(next: PictureSettings) {
        val safe = next.safe()
        if (safe == settings) return
        settings = safe
        title?.let { store.save(it, safe) }
        render()
        changed(safe)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun render() {
        removeAllViews()
        val s = settings
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                text = "Picture"
                textSize = 20f
                typeface = DeckStyle.MEDIUM
                setTextColor(DeckStyle.CYAN)
                setPadding(dp(8), 0, 0, 0)
                maxLines = 1
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(context).apply {
                text = when {
                    title == null -> "Lab · not saved"
                    s.isDefault -> "Defaults for this title"
                    else -> "Saved for this title"
                }
                textSize = 17f
                setTextColor(DeckStyle.MUTED)
                maxLines = 1
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 2f))
            tap("Reset", 0.8f, enabled = mpv && !s.isDefault) { update(PictureSettings()) }
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (!mpv) {
            message("Picture controls need mpv. Media3 hands decoded frames straight to the headset's " +
                "compositor, so it can't change tone mapping or colour. Saved settings apply when mpv plays.")
        }
        message("Tone mapping · HDR only")
        addView(LinearLayout(context).apply {
            ToneCurve.values().forEach { curve ->
                tap(curve.label, 1f, selected = s.curve == curve) { update(s.copy(curve = curve)) }
            }
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        pair(
            Control("Exposure", exposureLabel(s.exposure), s.exposure != 0f,
                { update(s.copy(exposure = s.exposure - PictureSettings.EXPOSURE_STEP)) },
                { update(s.copy(exposure = s.exposure + PictureSettings.EXPOSURE_STEP)) },
                { update(s.copy(exposure = 0f)) }),
            Control("Peak", "Peak ${s.peakNits} nits", s.peakNits != PictureSettings.DEFAULT_PEAK,
                { update(s.copy(peakNits = s.peakNits - PictureSettings.PEAK_STEP)) },
                { update(s.copy(peakNits = s.peakNits + PictureSettings.PEAK_STEP)) },
                { update(s.copy(peakNits = PictureSettings.DEFAULT_PEAK)) }),
        )
        pair(
            amount("Highlights", s.highlights, PictureSettings.TONE_STEP) { update(s.copy(highlights = it)) },
            amount("Shadows", s.shadows, PictureSettings.TONE_STEP) { update(s.copy(shadows = it)) },
        )
        pair(
            amount("Contrast", s.contrast, PictureSettings.COLOUR_STEP) { update(s.copy(contrast = it)) },
            amount("Gamma", s.gamma, PictureSettings.COLOUR_STEP) { update(s.copy(gamma = it)) },
        )
        pair(amount("Saturation", s.saturation, PictureSettings.COLOUR_STEP) { update(s.copy(saturation = it)) }, null)
    }

    /** One stepper: [less] and [more] buttons around a value that resets when tapped. */
    private class Control(
        val name: String,
        val label: String,
        val changed: Boolean,
        val less: () -> Unit,
        val more: () -> Unit,
        val reset: () -> Unit,
    )

    private fun amount(name: String, value: Int, step: Int, set: (Int) -> Unit) =
        Control(name, "$name ${signed(value)}", value != 0, { set(value - step) }, { set(value + step) }, { set(0) })

    private fun pair(left: Control, right: Control?) {
        addView(LinearLayout(context).apply {
            for (control in listOf(left, right)) {
                if (control == null) {
                    addView(android.view.View(context), LayoutParams(0, 0, 3.6f))
                    continue
                }
                tap("−", 0.6f, description = "Less ${control.name.lowercase(Locale.ROOT)}") { control.less() }
                // Tapping the value puts that one control back to its default.
                tap(control.label, 2.4f, selected = control.changed) { control.reset() }
                tap("+", 0.6f, description = "More ${control.name.lowercase(Locale.ROOT)}") { control.more() }
            }
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun message(text: String) {
        addView(TextView(context).apply {
            this.text = text
            textSize = 18f
            setTextColor(DeckStyle.MUTED)
            setPadding(dp(8), dp(8), dp(8), dp(4))
        })
    }

    private fun LinearLayout.tap(
        label: String,
        weight: Float,
        selected: Boolean = false,
        enabled: Boolean = mpv,
        description: String? = null,
        action: () -> Unit,
    ) {
        addView(Button(context).apply {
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
            text = label
            maxLines = 1
            contentDescription = description ?: label
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            setOnClickListener { if (enabled) action() }
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, weight).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
    }

    companion object {
        private const val TEXT_SP = 19f
        private const val ROW_DP = 64

        fun signed(value: Int) = if (value > 0) "+$value" else if (value < 0) "−${-value}" else "0"

        fun exposureLabel(stops: Float): String {
            if (stops == 0f) return "Exposure 0 EV"
            val text = String.format(Locale.US, "%.2f", abs(stops)).trimEnd('0').trimEnd('.')
            return "Exposure ${if (stops > 0) "+" else "−"}$text EV"
        }
    }
}
