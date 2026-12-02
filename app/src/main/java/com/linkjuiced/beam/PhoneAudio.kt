package com.linkjuiced.beam

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Sends what other apps play (YouTube, Spotify, …) instead of the microphone.
 *
 * WebRTC's recorder (WebRtcAudioRecord) reads from its `audioRecord` field on every loop.
 * When it starts recording, we replace that field with an AudioRecord that captures phone
 * playback, and close the microphone. The module stays muted (silence) until the swap has
 * succeeded, so the microphone can never be sent.
 */
class PhoneAudio : JavaAudioDeviceModule.AudioRecordStateCallback, JavaAudioDeviceModule.SamplesReadyCallback {

    @Volatile var projection: MediaProjection? = null
    @Volatile var module: JavaAudioDeviceModule? = null
    @Volatile var status = "Sound: waiting for the projector"
    @Volatile private var peak = 0
    private var playback: AudioRecord? = null

    /** Called on WebRTC's recording thread right before its read loop starts. */
    override fun onWebRtcAudioRecordStart() {
        val m = module ?: return
        m.setMicrophoneMute(true)
        try {
            val p = projection ?: throw IllegalStateException("no screen-share session")
            val input = JavaAudioDeviceModule::class.java.getDeclaredField("audioInput").apply { isAccessible = true }.get(m)
                ?: throw IllegalStateException("no WebRTC recorder")
            val field = input.javaClass.getDeclaredField("audioRecord").apply { isAccessible = true }
            val mic = field.get(input) as AudioRecord
            val rate = mic.sampleRate
            val channels = mic.channelCount
            val pb = buildPlaybackRecord(p, rate, channels, mic.bufferSizeInFrames * channels * 2)
            pb.startRecording()
            field.set(input, pb)
            playback = pb
            // Close the microphone: from here on WebRTC only reads phone playback
            runCatching { mic.stop() }
            runCatching { mic.release() }
            m.setMicrophoneMute(false)
            status = "Sound: capture started ($rate Hz, $channels ch)"
            Log.i("Beam", "Swapped WebRTC input to playback capture: $rate Hz, $channels ch")
        } catch (e: Throwable) {
            // Stay muted: better silence than the microphone
            status = "Sound: capture failed: ${e.javaClass.simpleName} ${e.message ?: ""}"
            Log.e("Beam", "Playback capture swap failed", e)
        }
    }

    override fun onWebRtcAudioRecordStop() {
        playback = null   // WebRTC stops and releases the AudioRecord it holds (ours)
    }

    /** Level of what is actually being sent. */
    override fun onWebRtcAudioRecordSamplesReady(samples: JavaAudioDeviceModule.AudioSamples) {
        if (playback == null) return
        val d = samples.data
        var p = 0
        var i = 0
        while (i + 1 < d.size) {
            val v = (d[i].toInt() and 0xff) or (d[i + 1].toInt() shl 8)
            val a = if (v < 0) -v else v
            if (a > p) p = a
            i += 2
        }
        peak = maxOf(p, peak * 9 / 10)
        val pct = peak * 100 / 32768
        status = if (pct > 0) "Sound: sending phone audio · level $pct%"
                 else "Sound: sending, but the phone is silent (is something playing?)"
    }

    @SuppressLint("MissingPermission")
    private fun buildPlaybackRecord(p: MediaProjection, rate: Int, channels: Int, minBytes: Int): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(p)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(mask)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf * 2, minBytes, rate * channels * 2 / 10))
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    fun release() {
        projection = null
        module = null
    }
}
