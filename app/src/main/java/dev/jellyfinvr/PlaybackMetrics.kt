package dev.jellyfinvr

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** One anonymous run. Call only from the owning playback queue; disk writes use a bounded queue. */
internal class PlaybackMetrics(
    private val engine: Kind,
    private val origin: Origin,
    private val clock: () -> Long,
    private val environment: () -> DeviceSample = { DeviceSample() },
    private val persist: (String) -> Unit = {},
) {
    enum class Kind { MEDIA3, MPV }
    enum class Origin { LAB, LIBRARY }
    enum class End { ENDED, CLOSED, REPLACED, ERROR }
    enum class Hardware { HARDWARE, MEDIACODEC, MEDIACODEC_COPY, SOFTWARE, OTHER }
    enum class Phase { STARTUP, PLAYING, PAUSED, SEEKING, REBUFFERING, UNKNOWN }
    data class DeviceSample(val thermal: Int? = null, val batteryPercent: Double? = null, val batteryC: Double? = null)

    private val start = clock()
    private var accountedAt = start
    private var checkpointAt = start
    private var phase = Phase.STARTUP
    private val elapsed = LongArray(Phase.entries.size)
    private var readyAt: Long? = null
    private var firstFrameAt: Long? = null
    private var end: End? = null
    private var pauses = 0
    private var seeks = 0
    private var rebuffers = 0
    private var samples = 0
    private var avSamples = 0
    private var peakAvMs: Double? = null
    private var hardware: Hardware? = null
    private var sourceChannels: Int? = null
    private var outputChannels: Int? = null
    private var outputSampleRate: Int? = null
    private var displayAspect: Float? = null
    private var videoCodec: String? = null
    private var videoWidth: Int? = null
    private var videoHeight: Int? = null
    private var frameRate: Float? = null
    private var frameRateMeasured: Boolean? = null
    private var sourceTransfer: VideoColor.Transfer? = null
    private var sourcePrimaries: VideoColor.Primaries? = null
    private var outputTransfer: VideoColor.Transfer? = null
    private var outputPrimaries: VideoColor.Primaries? = null
    private var dolbyVision: Int? = null
    private var hdrMapping: HdrMapping? = null
    private var audioCodec: String? = null
    private var audioEncoding: String? = null
    private var maxConsecutiveDropped: Long? = null
    private var pacing: FramePacing.Snapshot? = null
    private val dropped = Counter()
    private val skipped = Counter()
    private val voDelayed = Counter()
    private val mistimed = Counter()
    private val decoderDropped = Counter()
    private val rendered = Counter()
    private var deviceStart = DeviceSample()
    private var deviceLast = DeviceSample()
    private var peakThermal: Int? = null
    private var environmentSampled = false

    val rebufferEvents: Int get() = rebuffers

    init { checkpoint(force = true) }

    fun ready() {
        if (end == null && readyAt == null) readyAt = clock() - start
    }

    fun firstFrame() {
        if (end == null && firstFrameAt == null) firstFrameAt = clock() - start
    }

    /** Pauses and seeks take precedence over cache waits. Startup is never a rebuffer. */
    fun state(paused: Boolean?, buffering: Boolean?, seeking: Boolean?) {
        if (end != null) return
        val next = when {
            paused == true -> Phase.PAUSED
            seeking == true -> Phase.SEEKING
            readyAt == null -> Phase.STARTUP
            paused == null || buffering == null || seeking == null -> Phase.UNKNOWN
            buffering -> Phase.REBUFFERING
            else -> Phase.PLAYING
        }
        account()
        if (next != phase) {
            if (next == Phase.PAUSED) pauses++
            if (next == Phase.REBUFFERING) rebuffers++
            phase = next
        }
    }

    fun seek() { if (end == null) seeks++ }

    /** Counters accumulate deltas, including renderer resets, instead of leaking previous plays. */
    fun video(dropped: Long?, decoderDropped: Long?, rendered: Long?, baseline: Boolean = false, skipped: Long? = null) {
        if (end != null) return
        this.dropped.update(dropped, baseline)
        this.decoderDropped.update(decoderDropped, baseline)
        this.rendered.update(rendered, baseline)
        this.skipped.update(skipped, baseline)
    }

    /** libmpv's late-presentation counters, accumulated like [video]. */
    fun presentation(voDelayed: Long?, mistimed: Long?) {
        if (end != null) return
        this.voDelayed.update(voDelayed, false)
        this.mistimed.update(mistimed, false)
    }

    /** Media3's longest run of dropped frames, and how evenly frames were released (this run only). */
    fun pacing(maxConsecutiveDropped: Long?, snapshot: FramePacing.Snapshot?) {
        if (end != null) return
        maxConsecutiveDropped?.takeIf { it >= 0 }?.let { this.maxConsecutiveDropped = maxOf(this.maxConsecutiveDropped ?: 0, it) }
        snapshot?.takeIf { it.intervals > 0 }?.let { pacing = it }
    }

    /** [codec] is a [MediaNames.codec] family. */
    fun videoFormat(codec: String?, width: Int?, height: Int?) {
        if (end != null) return
        codec?.let { videoCodec = it }
        if (width != null && height != null && width in 1..16_384 && height in 1..16_384) {
            videoWidth = width
            videoHeight = height
        }
    }

    /** [fps] from the container or stream ([measured] false) or from frame timestamps. */
    fun frameRate(fps: Float?, measured: Boolean) {
        if (end != null) return
        FrameRates.normalize(fps)?.let {
            frameRate = it
            frameRateMeasured = measured
        }
    }

    /** Source signalling, and what the decoder or renderer reports sending to the screen. */
    fun colour(
        source: VideoColor.Transfer?, primaries: VideoColor.Primaries?, dolbyVision: Int?,
        output: VideoColor.Transfer?, outputPrimaries: VideoColor.Primaries?,
    ) {
        if (end != null) return
        source?.let { sourceTransfer = it }
        primaries?.let { sourcePrimaries = it }
        dolbyVision?.takeIf { it in 1..20 }?.let { this.dolbyVision = it }
        output?.let { outputTransfer = it }
        outputPrimaries?.let { this.outputPrimaries = it }
        HdrMapping.of(sourceTransfer, outputTransfer, this.outputPrimaries)?.let { hdrMapping = it }
    }

    /** [codec] is a [MediaNames.codec] family; [encoding] is what the audio output was given. */
    fun audioFormat(codec: String?, encoding: String?) {
        if (end != null) return
        codec?.let { audioCodec = it }
        encoding?.let { audioEncoding = it }
    }

    fun audio(sourceChannels: Int?, outputChannels: Int?, outputSampleRate: Int?) {
        if (end != null) return
        sourceChannels?.takeIf { it in 1..64 }?.let { this.sourceChannels = it }
        outputChannels?.takeIf { it in 1..64 }?.let { this.outputChannels = it }
        outputSampleRate?.takeIf { it in 1..768_000 }?.let { this.outputSampleRate = it }
    }

    fun hardware(value: Hardware?) { if (end == null && value != null) hardware = value }
    fun aspect(value: Float) { if (end == null && value.isFinite() && value > 0) displayAspect = value }

    /** Sampled player A/V clock difference, never video frame processing time or a sync pass. */
    fun sample(avOffsetMs: Double? = null) {
        if (end != null) return
        samples++
        avOffsetMs?.takeIf { it.isFinite() }?.let {
            avSamples++
            peakAvMs = maxOf(peakAvMs ?: 0.0, abs(it))
        }
        checkpoint()
    }

    fun finish(reason: End) {
        if (end != null) return
        account()
        end = reason
        checkpoint(force = true)
    }

    private fun account() {
        val now = clock().coerceAtLeast(accountedAt)
        elapsed[phase.ordinal] += now - accountedAt
        accountedAt = now
    }

    private fun checkpoint(force: Boolean = false) {
        if (!force && clock() - checkpointAt < 5_000) return
        checkpointAt = clock()
        deviceLast = runCatching(environment).getOrDefault(DeviceSample())
        if (!environmentSampled) {
            deviceStart = deviceLast
            environmentSampled = true
        }
        deviceLast.thermal?.takeIf { it in 0..6 }?.let { peakThermal = maxOf(peakThermal ?: it, it) }
        // Storage errors must never interrupt a playback queue or include an exception in a log.
        runCatching { persist(snapshot().toString()) }
    }

    internal fun snapshot(): JSONObject {
        if (end == null) account()
        fun device(value: DeviceSample) = JSONObject()
            .put("thermal_status", value.thermal?.takeIf { it in 0..6 } ?: JSONObject.NULL)
            .put("battery_percent", value.batteryPercent?.takeIf { it.isFinite() && it in 0.0..100.0 } ?: JSONObject.NULL)
            .put("battery_temperature_c", value.batteryC?.takeIf { it.isFinite() } ?: JSONObject.NULL)
        return JSONObject()
            .put("schema", 1)
            .put("engine", engine.name.lowercase())
            .put("origin", origin.name.lowercase())
            .put("end", end?.name?.lowercase() ?: JSONObject.NULL)
            .put("wall_ms", accountedAt - start)
            .put("ready_ms", readyAt ?: JSONObject.NULL)
            .put("ready_signal", if (engine == Kind.MPV) "file_loaded" else "state_ready")
            .put("first_frame_ms", firstFrameAt ?: JSONObject.NULL)
            .put("phase_ms", JSONObject().apply { Phase.entries.forEach { put(it.name.lowercase(), elapsed[it.ordinal]) } })
            .put("pause_events", pauses).put("seek_events", seeks).put("rebuffer_events", rebuffers)
            .put("state_timing", if (engine == Kind.MPV) "sampled_1s" else "player_events")
            .put("samples", samples).put("av_samples", avSamples)
            .put("peak_abs_av_offset_ms", peakAvMs ?: JSONObject.NULL)
            .put("dropped_video_buffers", dropped.total ?: JSONObject.NULL)
            .put("decoder_dropped_frames", decoderDropped.total ?: JSONObject.NULL)
            .put("rendered_video_buffers", rendered.total ?: JSONObject.NULL)
            .put("hwdec_last", hardware?.name?.lowercase() ?: JSONObject.NULL)
            .put("audio_source_channels_last", sourceChannels ?: JSONObject.NULL)
            .put("audio_output_channels_last", outputChannels ?: JSONObject.NULL)
            .put("audio_output_sample_rate_last", outputSampleRate ?: JSONObject.NULL)
            .put("display_aspect_last", displayAspect ?: JSONObject.NULL)
            .put("video_codec_last", videoCodec ?: JSONObject.NULL)
            .put("video_width_last", videoWidth ?: JSONObject.NULL)
            .put("video_height_last", videoHeight ?: JSONObject.NULL)
            .put("video_frame_rate_last", frameRate?.let { Math.round(it * 1000.0) / 1000.0 } ?: JSONObject.NULL)
            .put("video_frame_rate_signal", when (frameRateMeasured) {
                null -> JSONObject.NULL
                true -> "frame_timestamps"
                false -> "stream"
            })
            .put("video_source_transfer_last", sourceTransfer?.name?.lowercase() ?: JSONObject.NULL)
            .put("video_source_primaries_last", sourcePrimaries?.name?.lowercase() ?: JSONObject.NULL)
            .put("video_output_transfer_last", outputTransfer?.name?.lowercase() ?: JSONObject.NULL)
            .put("video_output_primaries_last", outputPrimaries?.name?.lowercase() ?: JSONObject.NULL)
            .put("dolby_vision_profile_last", dolbyVision ?: JSONObject.NULL)
            .put("hdr_mapping_last", hdrMapping?.label ?: JSONObject.NULL)
            .put("audio_source_codec_last", audioCodec ?: JSONObject.NULL)
            .put("audio_output_encoding_last", audioEncoding ?: JSONObject.NULL)
            .put("skipped_video_buffers", skipped.total ?: JSONObject.NULL)
            .put("max_consecutive_dropped_buffers", maxConsecutiveDropped ?: JSONObject.NULL)
            .put("vo_delayed_frames", voDelayed.total ?: JSONObject.NULL)
            .put("mistimed_frames", mistimed.total ?: JSONObject.NULL)
            .put("paced_frame_intervals", pacing?.intervals ?: JSONObject.NULL)
            .put("frame_interval_rms_deviation_ms", pacing?.rmsDeviationMs?.takeIf { it.isFinite() }
                ?.let { Math.round(it * 100.0) / 100.0 } ?: JSONObject.NULL)
            .put("long_frame_intervals", pacing?.longIntervals ?: JSONObject.NULL)
            .put("device_start", device(deviceStart)).put("device_last", device(deviceLast))
            .put("peak_thermal_status", peakThermal ?: JSONObject.NULL)
    }

    private class Counter {
        private var previous = 0L
        var total: Long? = null
            private set

        fun update(value: Long?, baseline: Boolean) {
            if (value == null || value < 0) return
            if (!baseline) total = (total ?: 0) + if (value >= previous) value - previous else value
            previous = value
        }
    }

    companion object {
        fun create(context: Context, engine: Kind, library: Boolean): PlaybackMetrics {
            val app = context.applicationContext
            val directory = File(app.filesDir, "benchmarks")
            val id = UUID.randomUUID().toString()
            return PlaybackMetrics(engine, if (library) Origin.LIBRARY else Origin.LAB, SystemClock::elapsedRealtime,
                environment = {
                    val battery = runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
                    val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                    val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                    val temperature = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                    DeviceSample(
                        runCatching { app.getSystemService(PowerManager::class.java)?.currentThermalStatus }.getOrNull(),
                        if (level >= 0 && scale > 0) 100.0 * level / scale else null,
                        temperature?.takeIf { it != Int.MIN_VALUE }?.div(10.0),
                    )
                }, persist = { json ->
                    writer.execute { runCatching { writeSummary(directory, id, json) } }
                })
        }

        // One writer, at most 24 pending small summaries; checkpoints may be dropped under I/O pressure.
        private val writer = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(24),
            { runnable -> Thread(runnable, "playback-measurements").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy()).apply { allowCoreThreadTimeOut(true) }

        /** One bounded JSON snapshot per random run ID, plus one transient replacement file. */
        internal fun writeSummary(directory: File, id: String, json: String) {
            require(id.matches(Regex("[a-f0-9-]{36}")))
            require(json.length <= 16_384)
            directory.mkdirs()
            directory.listFiles { file -> file.extension == "tmp" }?.forEach { it.delete() }
            val target = File(directory, "$id.json")
            val temporary = File(directory, "$id.tmp")
            try {
                temporary.writeText(json)
                check(temporary.renameTo(target))
            } finally { temporary.delete() }
            directory.listFiles { file -> file.extension == "json" }
                ?.sortedByDescending { it.lastModified() }?.drop(12)?.forEach { it.delete() }
        }

        /** Decoded pixels times pixel aspect; account for unapplied rotation only. */
        internal fun displayAspect(width: Int, height: Int, pixelAspect: Float, rotation: Int = 0): Float? {
            if (width <= 0 || height <= 0 || !pixelAspect.isFinite() || pixelAspect <= 0) return null
            val ratio = width.toFloat() * pixelAspect / height
            val result = if (((rotation % 360) + 360) % 360 in listOf(90, 270)) 1 / ratio else ratio
            return result.takeIf { it.isFinite() && it > 0 }
        }
    }
}
