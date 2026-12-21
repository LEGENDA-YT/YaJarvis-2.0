package dev.alicebridge.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.alicebridge.domain.JarvisExecutionMode
import org.json.JSONObject
import java.io.File

class JarvisCoreService : Service() {
    private lateinit var audio: JarvisAudioBridge

    @Volatile
    private var currentPort: Int = 0

    @Volatile
    private var activeMode: JarvisExecutionMode = JarvisExecutionMode.COMPANION_ONLY

    private val binder = object : IJarvisCore.Stub() {
        override fun startCore(configJson: String): Int {
            val loaded = JarvisNative.ensureLoaded()
            if (loaded.isFailure) return -3

            val incoming = runCatching { JSONObject(configJson) }.getOrElse { return -2 }
            val mode = JarvisExecutionMode.fromWire(incoming.optString("mode"))
            activeMode = mode
            promoteForeground(mode)

            val dataDir = File(filesDir, "jarvis").apply { mkdirs() }
            val cacheDir = File(cacheDir, "jarvis").apply { mkdirs() }
            val payload = JSONObject()
                .put("data_dir", dataDir.absolutePath)
                .put("cache_dir", cacheDir.absolutePath)
                .put("native_lib_dir", applicationInfo.nativeLibraryDir.orEmpty())
                .put("listen", incoming.optString("listen", "127.0.0.1:8080"))
                .put("listen_explicit", incoming.optBoolean("listen_explicit", false))
                .put("mode", mode.wireValue)

            val port = JarvisNative.nativeStartCore(payload.toString())
            if (port > 0) {
                currentPort = port
                audio.configure(mode)
            }
            return port
        }

        override fun stopCore() {
            audio.stop()
            if (JarvisNative.ensureLoaded().isSuccess) {
                JarvisNative.nativeStopCore()
            }
            currentPort = 0
            stopForeground(STOP_FOREGROUND_REMOVE)
        }

        override fun statusJson(): String {
            if (JarvisNative.ensureLoaded().isFailure) {
                return JSONObject()
                    .put("schema", 1)
                    .put("state", "ERROR")
                    .put("port", 0)
                    .put("mode", activeMode.wireValue)
                    .put("last_error", JarvisNative.lastLoadError())
                    .toString()
            }
            return JarvisNative.nativeGetStatusJson()
        }

        override fun setMode(mode: String): Boolean {
            val next = JarvisExecutionMode.fromWire(mode)
            activeMode = next
            promoteForeground(next)
            audio.configure(next)
            return true
        }

        override fun boundPort(): Int = currentPort
    }

    override fun onCreate() {
        super.onCreate()
        audio = JarvisAudioBridge(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Ядро YaJarvis", NotificationManager.IMPORTANCE_LOW),
        )
        runCatching { promoteForeground(JarvisExecutionMode.COMPANION_ONLY) }
            .onFailure { Log.w(TAG, "Deferred FGS promotion in onCreate", it) }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { promoteForeground(activeMode) }
            .onFailure { Log.w(TAG, "FGS promotion failed in onStartCommand", it) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        audio.stop()
        if (JarvisNative.ensureLoaded().isSuccess) {
            JarvisNative.nativeStopCore()
        }
        currentPort = 0
        super.onDestroy()
    }

    private fun promoteForeground(mode: JarvisExecutionMode) {
        val text = when (mode) {
            JarvisExecutionMode.COMPANION_ONLY -> "Веб-панель и модули активны (компаньон)"
            JarvisExecutionMode.HYBRID_ON_DEVICE -> "Гибридный режим (панель + голос)"
            JarvisExecutionMode.ON_DEVICE_ONLY -> "Локальный голосовой ассистент активен"
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("YaJarvis Core")
            .setContentText(text)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val useMic = mode != JarvisExecutionMode.COMPANION_ONLY && audio.hasRecordPermission()
            val fgsType = if (useMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            try {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } catch (se: SecurityException) {
                Log.w(TAG, "Fallback to DATA_SYNC FGS type", se)
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "JarvisCoreService"
        private const val CHANNEL_ID = "jarvis-core-v1"
        private const val NOTIFICATION_ID = 201
    }
}