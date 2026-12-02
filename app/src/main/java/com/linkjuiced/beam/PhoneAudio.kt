package com.linkjuiced.beam

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import org.webrtc.audio.AudioRecordDataCallback
import java.nio.ByteBuffer

/**
 * Captures what other apps are playing (YouTube, Spotify, …) and swaps it into WebRTC's
 * recording buffer, so the projector gets phone audio instead of the microphone.
 * The mic is still opened by WebRTC (that's what drives the audio clock), but its sound is
 * overwritten before it is encoded and never leaves the phone.
 */
class PhoneAudio : AudioRecordDataCallback {

    @Volatile var projection: MediaProjection? = null
    /** Human-readable state for the app screen. */
    @Volatile var status = "Sound: waiting for the projector"
    @Volatile private var peak = 0
    @Volatile private var callbacks = 0L
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var channels = 0
    private var rate = 0

    // Ring buffer between the capture thread and WebRTC's audio thread (~0.5 s)
    private val ring = ByteArray(48000 * 2 * 2 / 2)
    private var readPos = 0
    private var writePos = 0
    private var filled = 0
    private val lock = Object()
    private var scratch = ByteArray(0)

    override fun onAudioDataRecorded(audioFormat: Int, channelCount: Int, sampleRate: Int, audioBuffer: ByteBuffer) {
        callbacks++
        if (record == null || channelCount != channels || sampleRate != rate) start(channelCount, sampleRate)
        val n = audioBuffer.capacity()
        if (scratch.size < n) scratch = ByteArray(n)
        synchronized(lock) {
            val take = minOf(n, filled)
            for (i in 0 until take) { scratch[i] = ring[readPos]; readPos = (readPos + 1) % ring.size }
            filled -= take
            for (i in take until n) scratch[i] = 0          // not enough phone audio yet: silence
        }
        val dup = audioBuffer.duplicate()
        dup.clear()
        dup.put(scratch, 0, n)
    }

    @SuppressLint("MissingPermission")
    private fun start(channelCount: Int, sampleRate: Int) {
        val p = projection ?: return
        stop()
        channels = channelCount
        rate = sampleRate
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val mask = if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(mask)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, sampleRate * channelCount * 2 / 10))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            r.startRecording()
            record = r
            running = true
            thread = Thread({
                val buf = ByteArray(sampleRate * channelCount * 2 / 100)   // 10 ms
                while (running) {
                    val got = r.read(buf, 0, buf.size)
                    if (got <= 0) { status = "Sound: capture read error ($got)"; Thread.sleep(10); continue }
                    var p = 0
                    var i = 0
                    while (i + 1 < got) {
                        val v = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
                        val a = if (v < 0) -v else v
                        if (a > p) p = a
                        i += 2
                    }
                    peak = maxOf(p, peak * 9 / 10)
                    val pct = peak * 100 / 32768
                    status = if (pct > 0) "Sound: capturing phone audio · level $pct%" else "Sound: capturing, but the phone is silent (is something playing?)" 
                    synchronized(lock) {
                        for (i in 0 until got) {
                            ring[writePos] = buf[i]
                            writePos = (writePos + 1) % ring.size
                            if (filled < ring.size) filled++ else readPos = (readPos + 1) % ring.size
                        }
                    }
                }
            }, "BeamAudio").apply { priority = Thread.MAX_PRIORITY; start() }
            status = "Sound: capture started"
            Log.i("Beam", "Phone audio capture started: $sampleRate Hz, $channelCount ch")
        } catch (e: Exception) {
            status = "Sound: capture failed: ${e.javaClass.simpleName} ${e.message ?: ""}"
            Log.e("Beam", "Phone audio capture failed", e)
        }
    }

    /** Final shutdown: stops capturing and prevents the audio thread from restarting it. */
    fun release() {
        projection = null
        stop()
    }

    fun stop() {
        running = false
        thread?.join(200)
        thread = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        synchronized(lock) { readPos = 0; writePos = 0; filled = 0 }
    }
}
