package dev.jellyfinvr

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the listening processor reads on the audio thread; written from the main or sensor thread. */
class ListeningState {
    @Volatile var settings = ListeningSettings()
    /** Head yaw from the screen in degrees, positive turned right. */
    @Volatile var headYaw = 0f
}

/**
 * Media3 audio processor for [ListeningSettings], fed 16-bit or float PCM by DefaultAudioSink
 * after decoding (so never for passthrough or offload, which Quest does not use).
 *
 * Stereo is always configured active, as a bit-exact copy while nothing is turned on, so
 * stereo sources change mode without a gap. A source with 3–8 channels is only taken when
 * processing is on at configure time, because it turns 5.1/7.1 into stereo and that changes
 * the sink's output format; [needsReconfigure] tells the engine when a change needs the audio
 * renderer restarted. Mono and more than eight channels pass through untouched.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ListeningProcessor(private val state: ListeningState) : BaseAudioProcessor() {
    private var renderer: ListeningRenderer? = null
    private var inputBuffer = FloatArray(0)
    private var outputBuffer = FloatArray(0)

    /** Last configured input: its channel count, and whether this processor took it. */
    @Volatile var configuredChannels = 0
        private set
    @Volatile var configuredActive = false
        private set

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        val channels = inputAudioFormat.channelCount
        configuredChannels = channels
        val usable = (encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_FLOAT) &&
            ListeningLayout.of(channels) != null
        configuredActive = usable && (channels == 2 || state.settings.processes)
        if (!configuredActive) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, 2, encoding)
    }

    /** True when [next] wants the multichannel source taken or released, which needs a new sink configuration. */
    fun needsReconfigure(next: ListeningSettings): Boolean =
        configuredChannels > 2 && ListeningLayout.of(configuredChannels) != null && configuredActive != next.processes

    override fun queueInput(inputBuffer: ByteBuffer) {
        val format = this.inputAudioFormat
        val channels = format.channelCount
        val float = format.encoding == C.ENCODING_PCM_FLOAT
        val bytes = if (float) 4 else 2
        val frames = inputBuffer.remaining() / (bytes * channels)
        if (frames == 0) return
        val settings = state.settings
        val output = replaceOutputBuffer(frames * 2 * bytes)
        if (channels == 2 && !settings.processes) {
            // Nothing on: hand stereo through unchanged; a later change starts from silence.
            renderer = null
            val end = inputBuffer.position() + frames * 2 * bytes
            val slice = inputBuffer.duplicate().apply { limit(end) }
            output.put(slice)
            inputBuffer.position(end)
            output.flip()
            return
        }
        val render = renderer ?: ListeningRenderer(format.sampleRate, channels).also { renderer = it }
        val samples = frames * channels
        if (this.inputBuffer.size < samples) this.inputBuffer = FloatArray(samples)
        if (outputBuffer.size < frames * 2) outputBuffer = FloatArray(frames * 2)
        val source = inputBuffer.order(ByteOrder.nativeOrder())
        if (float) for (i in 0 until samples) this.inputBuffer[i] = source.float
        else for (i in 0 until samples) this.inputBuffer[i] = source.short / 32768f
        render.render(this.inputBuffer, frames, outputBuffer, settings, state.headYaw)
        if (float) for (i in 0 until frames * 2) output.putFloat(outputBuffer[i])
        else for (i in 0 until frames * 2) {
            val v = (outputBuffer[i] * 32768f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output.putShort(v.toShort())
        }
        output.flip()
    }

    override fun onFlush() {
        // The pending format becomes current here, so the renderer is rebuilt for it.
        val format = inputAudioFormat
        renderer = if (configuredActive && format.channelCount > 0 && ListeningLayout.of(format.channelCount) != null)
            ListeningRenderer(format.sampleRate, format.channelCount).also { it.jumpYaw(currentYaw()) }
        else null
    }

    override fun onReset() {
        renderer = null
        inputBuffer = FloatArray(0)
        outputBuffer = FloatArray(0)
        configuredChannels = 0
        configuredActive = false
    }

    private fun currentYaw() = state.settings.let { if (it.usesHeadYaw) state.headYaw.takeIf { y -> y.isFinite() } ?: 0f else 0f }
}
