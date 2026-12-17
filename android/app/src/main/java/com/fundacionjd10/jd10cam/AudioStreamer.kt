package com.fundacionjd10.jd10cam

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Captures the microphone (48 kHz float, stereo when the device offers it) and sends it to NDI
 * in 20 ms chunks. Off by default; only started when the user enables audio.
 */
class AudioStreamer(private val shouldSend: () -> Boolean) {
    @Volatile private var running = false
    private var thread: Thread? = null

    /** Peak level of the last chunk in dBFS (-100 = silence), for the on-screen meter. */
    @Volatile var peakDb = -100f
        private set

    /** Caller must hold RECORD_AUDIO. */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBuf <= 0) return false
        val record = try {
            AudioRecord.Builder()
                // CAMCORDER: the mic tuned for video recording (matches the camera direction).
                .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minBuf * 4, SAMPLE_RATE * 2 * 4 / 4)) // >= 250 ms
                .build()
        } catch (e: Exception) {
            Log.e("JD10Cam", "AudioRecord failed", e)
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        running = true
        thread = Thread({
            val channels = record.channelCount
            val buf = FloatArray(CHUNK_FRAMES * channels)
            record.startRecording()
            Log.i("JD10Cam", "Audio capture started: $SAMPLE_RATE Hz, $channels ch")
            while (running) {
                val n = record.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n <= 0) continue
                var peak = 0f
                for (i in 0 until n) peak = max(peak, abs(buf[i]))
                peakDb = if (peak > 0f) 20 * log10(peak) else -100f
                if (shouldSend()) NdiSender.sendAudio(buf, n / channels, channels, SAMPLE_RATE)
            }
            record.stop()
            record.release()
            peakDb = -100f
            Log.i("JD10Cam", "Audio capture stopped")
        }, "ndi-audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        return true
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    val isRunning get() = running

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val CHUNK_FRAMES = 960 // 20 ms
    }
}
