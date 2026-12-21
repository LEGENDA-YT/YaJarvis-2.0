package dev.alicebridge.jarvis

internal object JarvisNative {
    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadError: String = ""

    @Synchronized
    fun ensureLoaded(): Result<Unit> {
        if (loaded) return Result.success(Unit)
        return try {
            System.loadLibrary("yajarvis_core")
            loaded = true
            loadError = ""
            Result.success(Unit)
        } catch (t: Throwable) {
            loadError = "${t.javaClass.simpleName}: ${t.message}"
            Result.failure(IllegalStateException("Не удалось загрузить libyajarvis_core.so: $loadError", t))
        }
    }

    fun lastLoadError(): String = loadError

    @JvmStatic
    external fun nativeStartCore(configJson: String): Int

    @JvmStatic
    external fun nativeStopCore(): Boolean

    @JvmStatic
    external fun nativeGetStatusJson(): String

    @JvmStatic
    external fun nativeSetAudioMode(mode: String): Boolean

    @JvmStatic
    external fun nativePushMicPcm(samples: ShortArray, length: Int): Boolean

    @JvmStatic
    external fun nativePollPlaybackPcm(outBuffer: ShortArray, outMeta: IntArray, timeoutMs: Int): Int
}