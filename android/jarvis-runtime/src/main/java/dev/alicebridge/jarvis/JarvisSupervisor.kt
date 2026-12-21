package dev.alicebridge.jarvis

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import dev.alicebridge.domain.ContractV1
import dev.alicebridge.domain.JarvisExecutionMode
import dev.alicebridge.domain.UnifiedConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque

enum class JarvisHealthState {
    STOPPED,
    STARTING,
    RUNNING,
    RESTARTING,
    DEGRADED,
}

data class JarvisRuntimeSnapshot(
    val state: JarvisHealthState = JarvisHealthState.STOPPED,
    val boundPort: Int = 0,
    val panelUrl: String = "",
    val mode: JarvisExecutionMode = JarvisExecutionMode.HYBRID_ON_DEVICE,
    val micOnline: Boolean = false,
    val version: String = "",
    val restarts: Int = 0,
    val lastError: String = "",
)

class JarvisSupervisor(
    context: Context,
    private val configProvider: () -> UnifiedConfig,
) {
    private val appContext = context.applicationContext ?: context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val restartTimestamps = ArrayDeque<Long>()

    private val mutable = MutableStateFlow(JarvisRuntimeSnapshot())
    val state: StateFlow<JarvisRuntimeSnapshot> = mutable.asStateFlow()

    @Volatile
    private var remote: IJarvisCore? = null

    @Volatile
    private var wantRunning: Boolean = false

    @Volatile
    var manuallyStopped: Boolean = false
        private set

    @Volatile
    private var bound: Boolean = false

    private var watchdogJob: Job? = null
    private var consecutiveFailures: Int = 0
    private var restartAttempt: Int = 0

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            remote = IJarvisCore.Stub.asInterface(binder)
            if (wantRunning) {
                scope.launch { bootCoreAndWatch() }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            if (wantRunning) {
                scheduleRecovery("Процесс :jarvis неожиданно завершился")
            }
        }

        override fun onBindingDied(name: ComponentName) {
            remote = null
            if (wantRunning) {
                scheduleRecovery("Соединение с процессом :jarvis разорвано")
            }
        }
    }

    fun start() {
        wantRunning = true
        manuallyStopped = false
        consecutiveFailures = 0
        restartAttempt = 0
        val cfg = configProvider()
        mutable.value = mutable.value.copy(
            state = JarvisHealthState.STARTING,
            mode = cfg.jarvisMode,
            lastError = "",
        )
        val intent = Intent(appContext, JarvisCoreService::class.java)
        runCatching { appContext.startForegroundService(intent) }
        if (!bound) {
            bound = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } else if (remote != null) {
            scope.launch { bootCoreAndWatch() }
        }
    }

    fun stop() {
        wantRunning = false
        manuallyStopped = true
        watchdogJob?.cancel()
        watchdogJob = null
        val service = remote
        scope.launch {
            runCatching { service?.stopCore() }
            if (bound) {
                bound = false
                runCatching { appContext.unbindService(connection) }
            }
            remote = null
            runCatching { appContext.stopService(Intent(appContext, JarvisCoreService::class.java)) }
            mutable.value = JarvisRuntimeSnapshot(
                state = JarvisHealthState.STOPPED,
                mode = configProvider().jarvisMode,
            )
        }
    }

    fun setMode(mode: JarvisExecutionMode) {
        scope.launch {
            runCatching { remote?.setMode(mode.wireValue) }
            mutable.value = mutable.value.copy(mode = mode)
        }
    }

    fun close() {
        stop()
        scope.cancel()
    }

    private suspend fun bootCoreAndWatch() {
        val service = remote ?: return
        val cfg = configProvider().validate()
        val payload = JSONObject()
            .put("listen", cfg.jarvisListenAddr)
            .put("listen_explicit", false)
            .put("mode", cfg.jarvisMode.wireValue)
            .toString()

        val port = runCatching { service.startCore(payload) }.getOrElse { e ->
            scheduleRecovery("IPC startCore: ${e.message}")
            return
        }

        if (port <= 0) {
            val detail = runCatching { JSONObject(service.statusJson()).optString("last_error") }
                .getOrDefault("Код ошибки запуска $port")
            scheduleRecovery(detail.ifBlank { "Не удалось запустить ядро ($port)" })
            return
        }

        consecutiveFailures = 0
        restartAttempt = 0
        mutable.value = mutable.value.copy(
            state = JarvisHealthState.RUNNING,
            boundPort = port,
            panelUrl = "http://${ContractV1.LOOPBACK_HOST}:$port",
            mode = cfg.jarvisMode,
            lastError = "",
        )
        startWatchdog(port)
    }

    private fun startWatchdog(port: Int) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive && wantRunning) {
                val cfg = configProvider()
                val health = probeHealthz(port, cfg.timeouts.healthCheckMs)
                if (health != null && health.optBoolean("ready")) {
                    consecutiveFailures = 0
                    mutable.value = mutable.value.copy(
                        state = JarvisHealthState.RUNNING,
                        boundPort = port,
                        panelUrl = "http://${ContractV1.LOOPBACK_HOST}:$port",
                        micOnline = health.optBoolean("mic"),
                        version = health.optString("version"),
                        lastError = "",
                    )
                } else {
                    consecutiveFailures++
                    if (consecutiveFailures >= cfg.watchdog.maxConsecutiveFailures) {
                        scheduleRecovery("Нет ответа от ${ContractV1.HEALTH_ENDPOINT} ($consecutiveFailures раза подряд)")
                        return@launch
                    }
                }
                delay(cfg.watchdog.healthIntervalMs)
            }
        }
    }

    private fun scheduleRecovery(reason: String) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            val policy = configProvider().watchdog
            val now = SystemClock.elapsedRealtime()
            while (restartTimestamps.isNotEmpty() && now - restartTimestamps.first() > policy.restartWindowMs) {
                restartTimestamps.removeFirst()
            }
            if (restartTimestamps.size >= policy.maxRestartsInWindow) {
                mutable.value = mutable.value.copy(
                    state = JarvisHealthState.DEGRADED,
                    lastError = "Превышен лимит перезапусков (${policy.maxRestartsInWindow}): $reason",
                )
                return@launch
            }
            restartTimestamps.addLast(now)
            val delayMs = policy.backoffDelayMs(restartAttempt)
            restartAttempt++
            mutable.value = mutable.value.copy(
                state = JarvisHealthState.RESTARTING,
                restarts = restartTimestamps.size,
                lastError = reason,
            )
            try {
                runCatching { remote?.stopCore() }
                delay(delayMs)
                if (!wantRunning) return@launch
                if (remote != null) {
                    bootCoreAndWatch()
                } else {
                    val intent = Intent(appContext, JarvisCoreService::class.java)
                    runCatching { appContext.startForegroundService(intent) }
                    if (!bound) {
                        bound = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    private fun probeHealthz(port: Int, timeoutMs: Int): JSONObject? {
        val url = URL("http://${ContractV1.LOOPBACK_HOST}:$port${ContractV1.HEALTH_ENDPOINT}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            useCaches = false
        }
        return try {
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(body)
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}