package dev.alicebridge.jarvis

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import dev.alicebridge.domain.JarvisExecutionMode
import java.util.concurrent.atomic.AtomicBoolean

internal class JarvisAudioBridge(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val running = AtomicBoolean(false)

    @Volatile
    private var currentMode: JarvisExecutionMode = JarvisExecutionMode.COMPANION_ONLY

    private var micThread: Thread? = null
    private var playThread: Thread? = null

    @Synchronized
    fun configure(mode: JarvisExecutionMode) {
        currentMode = mode
        JarvisNative.nativeSetAudioMode(mode.wireValue)
        if (mode == JarvisExecutionMode.COMPANION_ONLY) {
            stop()
        } else if (!running.get()) {
            start()
        } else if (hasRecordPermission() && (micThread == null || micThread?.isAlive != true)) {
            micThread = Thread(::captureLoop, "jarvis-mic").apply {
                isDaemon = true
                start()
            }
        }
    }

    @Synchronized
    fun start() {
        if (currentMode == JarvisExecutionMode.COMPANION_ONLY) return
        if (!running.compareAndSet(false, true)) return

        if (hasRecordPermission()) {
            micThread = Thread(::captureLoop, "jarvis-mic").apply {
                isDaemon = true
                start()
            }
        } else {
            Log.w(TAG, "RECORD_AUDIO not granted; starting playback-only bridge")
        }

        playThread = Thread(::playbackLoop, "jarvis-play").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        micThread?.interrupt()
        playThread?.interrupt()
        runCatching { micThread?.join(500L) }
        runCatching { playThread?.join(500L) }
        micThread = null
        playThread = null
    }

    fun hasRecordPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val minBytes = AudioRecord.getMinBufferSize(
            MIC_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) {
            Log.e(TAG, "AudioRecord.getMinBufferSize failed: $minBytes")
            return
        }
        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(MIC_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBytes, MIC_FRAME_SAMPLES * 2 * 4))
                .build()
        } catch (se: SecurityException) {
            Log.w(TAG, "RECORD_AUDIO revoked", se)
            return
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord init failed", t)
            return
        }

        val frame = ShortArray(MIC_FRAME_SAMPLES)
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord not initialized")
                return
            }
            recorder.startRecording()
            while (running.get() && currentMode != JarvisExecutionMode.COMPANION_ONLY) {
                val read = recorder.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                if (read > 0) {
                    JarvisNative.nativePushMicPcm(frame, read)
                } else if (read < 0) {
                    Log.w(TAG, "AudioRecord read error: $read")
                    Thread.sleep(50L)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
    }

    private fun playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ShortArray(PLAY_CHUNK_SAMPLES)
        val meta = IntArray(2)
        var track: AudioTrack? = null
        var activeRate = 0
        var activeGen = -1

        try {
            while (running.get() && currentMode != JarvisExecutionMode.COMPANION_ONLY) {
                val samples = JarvisNative.nativePollPlaybackPcm(buffer, meta, 100)
                if (samples < 0) break
                val rate = meta[0]
                val gen = meta[1]
                if (gen != activeGen) {
                    track?.let {
                        runCatching { it.pause() }
                        runCatching { it.flush() }
                        runCatching { it.play() }
                    }
                    activeGen = gen
                }
                if (samples == 0) continue

                if (track == null || rate != activeRate) {
                    track?.let {
                        runCatching { it.stop() }
                        runCatching { it.release() }
                    }
                    track = createTrack(rate)
                    activeRate = rate
                    track?.play()
                }
                track?.write(buffer, 0, samples, AudioTrack.WRITE_BLOCKING)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            track?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
        }
    }

    private fun createTrack(sampleRate: Int): AudioTrack? {
        val safeRate = sampleRate.coerceIn(8_000, 48_000)
        val minBytes = AudioTrack.getMinBufferSize(
            safeRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) return null
        return try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(safeRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBytes, safeRate / 5 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "AudioTrack init failed for $safeRate Hz", t)
            null
        }
    }

    companion object {
        private const val TAG = "JarvisAudioBridge"
        private const val MIC_SAMPLE_RATE = 16_000
        private const val MIC_FRAME_SAMPLES = 320
        private const val PLAY_CHUNK_SAMPLES = 1920
    }
}