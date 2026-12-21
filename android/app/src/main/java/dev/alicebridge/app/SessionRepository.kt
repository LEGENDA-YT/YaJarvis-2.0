package dev.alicebridge.app

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import dev.alicebridge.domain.ConnectionMethod
import dev.alicebridge.domain.ContractV1
import dev.alicebridge.domain.JarvisExecutionMode
import dev.alicebridge.domain.PhoneRootProgress
import dev.alicebridge.domain.SetupPhase
import dev.alicebridge.domain.SetupReducer
import dev.alicebridge.domain.SetupSession
import dev.alicebridge.domain.StartupGate
import dev.alicebridge.domain.StationEvent
import dev.alicebridge.domain.UnifiedConfig
import dev.alicebridge.jarvis.JarvisSupervisor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BridgeApplication : Application() {
    lateinit var repository: SessionRepository
        private set

    lateinit var jarvis: JarvisSupervisor
        private set

    override fun onCreate() {
        super.onCreate()
        if (getProcessName().endsWith(":jarvis")) return
        repository = SessionRepository(this)
        jarvis = JarvisSupervisor(this) { repository.unifiedConfig() }
        val config = getSharedPreferences("v2-config", MODE_PRIVATE)
        if (!config.getBoolean("public_defaults_1_0_0", false)) {
            val old = getSharedPreferences("config", MODE_PRIVATE)
            val resolver = config.getString(
                "resolver",
                old.getString("resolver", ContractV1.DEFAULT_RESOLVER_IPV4),
            ).orEmpty()
            val releaseResolver = if (
                resolver.isBlank() ||
                resolver in setOf("192.168.1.113", "192.168.1.115", "179.254.167.126")
            ) {
                ContractV1.DEFAULT_RESOLVER_IPV4
            } else {
                resolver
            }
            config.edit()
                .putString("resolver", releaseResolver)
                .putBoolean("public_defaults_1_0_0", true)
                .apply()
            repository.state.value.session?.takeIf { it.resolver == "192.168.1.113" }?.let {
                repository.save(it.copy(resolver = ContractV1.DEFAULT_RESOLVER_IPV4))
            }
        }
        repository.state.value.session?.takeIf {
            it.modelId == "station2" && (it.platform.isBlank() || it.platform == "null")
        }?.let {
            repository.save(it.copy(platform = "yandexmidi"))
        }
    }
}

data class JournalLine(val time: String, val kind: String, val text: String)

data class AppSnapshot(
    val session: SetupSession? = null,
    val running: Boolean = false,
    val busy: Boolean = false,
    val hotspotReady: Boolean = false,
    val headline: String = "Подготовим вашу Алису",
    val detail: String = "Выберите модель, затем покажем, как сбросить настройки и подключить колонку.",
    val error: String = "",
    val backend: String = "",
    val backendStatus: String = "",
    val stationInfo: Map<String, String> = emptyMap(),
    val journal: List<JournalLine> = emptyList(),
    val candidates: List<String> = emptyList(),
    val shizukuProbe: String = "",
    val homeLaunchToken: Long = 0,
    val startupGate: StartupGate = StartupGate(),
    val phoneRoot: PhoneRootProgress = PhoneRootProgress(),
    val directMode: Boolean = false,
    val homeLaunching: Boolean = false,
    val tools: ToolsSnapshot = ToolsSnapshot(),
)

class SessionRepository(context: Context) {
    private val appContext = context.applicationContext
    private val file = AtomicFile(File(appContext.filesDir, "alicebridge-v2-session.json"))
    private val logFile = File(appContext.filesDir, "alicebridge-v2-events.jsonl")
    private val prevLogFile = File(appContext.filesDir, "alicebridge-v2-events.previous.jsonl")
    private val stateLock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ab-session-io").apply { isDaemon = true }
    }
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    private val mutable = MutableStateFlow(AppSnapshot(session = load()))
    val state = mutable.asStateFlow()

    @Volatile
    var activeTools: dev.alicebridge.station.StationTools? = null

    private var feedbackSignature = ""
    private var httpSignature = ""

    fun unifiedConfig(): UnifiedConfig {
        val prefs = appContext.getSharedPreferences("v2-config", Context.MODE_PRIVATE)
        val resolver = prefs.getString("resolver", ContractV1.DEFAULT_RESOLVER_IPV4)
            .orEmpty()
            .ifBlank { ContractV1.DEFAULT_RESOLVER_IPV4 }
        val jarvisPort = prefs.getInt("jarvis_port", ContractV1.DEFAULT_JARVIS_PORT)
        val allowLan = prefs.getBoolean("jarvis_allow_lan", false)
        val autoStart = prefs.getBoolean("jarvis_auto_start", true)
        val mode = JarvisExecutionMode.fromWire(prefs.getString("jarvis_mode", null))
        return runCatching {
            UnifiedConfig(
                resolverIpv4 = resolver,
                jarvisPort = jarvisPort,
                jarvisAllowLan = allowLan,
                jarvisAutoStart = autoStart,
                jarvisMode = mode,
            ).validate()
        }.getOrElse { UnifiedConfig() }
    }

    fun updateUnifiedConfig(config: UnifiedConfig) {
        val validated = config.validate()
        appContext.getSharedPreferences("v2-config", Context.MODE_PRIVATE).edit()
            .putString("resolver", validated.resolverIpv4)
            .putInt("jarvis_port", validated.jarvisPort)
            .putBoolean("jarvis_allow_lan", validated.jarvisAllowLan)
            .putBoolean("jarvis_auto_start", validated.jarvisAutoStart)
            .putString("jarvis_mode", validated.jarvisMode.wireValue)
            .apply()
    }

    fun change(block: (AppSnapshot) -> AppSnapshot) {
        synchronized(stateLock) {
            mutable.value = block(mutable.value)
        }
    }

    fun save(session: SetupSession) {
        val bytes = encode(session).toString().toByteArray(Charsets.UTF_8)
        synchronized(stateLock) {
            mutable.value = mutable.value.copy(session = session)
        }
        ioExecutor.execute {
            writeAtomicSession(bytes)
        }
    }

    fun event(event: StationEvent) {
        val next = synchronized(stateLock) {
            val current = mutable.value.session ?: return
            val reduced = SetupReducer.reduce(current, event)
            if (reduced == current) return
            mutable.value = mutable.value.copy(session = reduced)
            reduced
        }
        val bytes = encode(next).toString().toByteArray(Charsets.UTF_8)
        ioExecutor.execute {
            writeAtomicSession(bytes)
        }
    }

    fun recordBackendFeedback(sessionId: String, data: JSONObject) {
        val shouldLogHttp: Pair<String, String>?
        synchronized(stateLock) {
            val signature = "$sessionId:$data"
            if (signature == feedbackSignature) return
            feedbackSignature = signature
            shouldLogHttp = data.optJSONObject("activity")?.let { activity ->
                val key = "$sessionId:${data.optString("server_boot")}:${activity.optLong("id")}:${activity.optString("http")}"
                if (httpSignature != key && activity.optLong("id") > 0) {
                    httpSignature = key
                    if (activity.optString("attribution") == "source_ip") {
                        "HTTP" to "Запросы из сети телефона поступают · сеанс активен"
                    } else if (activity.optString("method").isNotBlank()) {
                        "HTTP" to "${activity.optString("method")} ${activity.optString("path")} · ответ ${
                            activity.optString("http").ifBlank { "ожидается" }
                        }"
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        }
        shouldLogHttp?.let { (kind, msg) -> log(kind, msg) }
        log("VERBOSE", "BACKEND · статус запросов колонки через DNS TXT\n${data.toString(2)}")
    }

    fun log(kind: String, text: String) {
        val entryJson: String
        synchronized(stateLock) {
            val currentPassword = mutable.value.session?.password.orEmpty()
            val safe = DiagnosticText.redact(text)
                .let { value ->
                    if (currentPassword.isNotEmpty()) value.replace(currentPassword, "<пароль скрыт>") else value
                }
                .take(5000)
            val previous = mutable.value.journal.lastOrNull()
            if (previous?.text == safe && previous.kind == kind) return
            val line = JournalLine(LocalTime.now().format(timeFormatter), kind, safe)
            mutable.value = mutable.value.copy(journal = (mutable.value.journal + line).takeLast(400))
            entryJson = JSONObject()
                .put("time", System.currentTimeMillis())
                .put("kind", kind)
                .put("message", safe)
                .toString() + "\n"
        }
        ioExecutor.execute {
            appendLogLine(entryJson)
        }
    }

    fun diagnosticLog(maxBytes: Int = MAX_DIAGNOSTIC_LOG_BYTES): String {
        flushIo(2_000L)
        if (!logFile.exists()) return ""
        return try {
            RandomAccessFile(logFile, "r").use { raf ->
                val len = raf.length()
                val start = (len - maxBytes.toLong()).coerceAtLeast(0L)
                raf.seek(start)
                val toRead = (len - start).toInt()
                val buf = ByteArray(toRead)
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
        } catch (_: IOException) {
            ""
        }
    }

    fun diagnosticState(): String {
        val snap = mutable.value
        val socLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
        } else {
            Build.HARDWARE.orEmpty()
        }
        return JSONObject()
            .put("app", BuildConfig.VERSION_NAME)
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("fingerprint", Build.FINGERPRINT)
            .put("security_patch", Build.VERSION.SECURITY_PATCH)
            .put("soc", socLabel)
            .put("session", snap.session?.let { encode(it).removeSecrets() })
            .put("backend", snap.backend)
            .put("error", snap.error)
            .put(
                "tools",
                JSONObject().apply {
                    val t = snap.tools
                    put("busy", t.busy)
                    put("operation", t.operation)
                    put("error", t.error)
                    put("profile_ready", t.profileReady)
                    put("yam_ready", t.yamReady)
                    put("yse_ready", t.yseReady)
                    put("ssh_ready", t.sshReady)
                    put("zsh_ready", t.zshReady)
                    put("wifi_pending", t.homeWifiPending)
                    put(
                        "steps",
                        JSONArray(
                            t.steps.map {
                                JSONObject().put("id", it.id).put("status", it.status).put("detail", it.detail)
                            },
                        ),
                    )
                },
            )
            .put(
                "station_agent",
                JSONObject().apply {
                    val tools = snap.tools
                    put("installed", tools.agentReady)
                    put("version", tools.agentVersion)
                    put("latest", tools.agentLatest)
                    put("update_available", tools.agentUpdate)
                    runCatching { JSONObject(tools.agentReport) }.getOrNull()?.let { report ->
                        report.remove("home_ssid_hex")
                        report.optJSONObject("wifi")?.remove("ssid_hex")
                        put("status", report)
                    }
                },
            )
            .put("shizuku", snap.shizukuProbe)
            .put("shizuku_network", dev.alicebridge.bridge.ShizukuNetwork.lastStatus)
            .put(
                "station_info",
                JSONObject(
                    snap.stationInfo.filterKeys {
                        it in setOf(
                            "ID", "VERSION", "KERNEL", "DISK", "BOOT", "VERIFIED_BOOT",
                            "VERITY_MODE", "FLASH_LOCKED", "SYSTEM_MOUNTS",
                        )
                    },
                ),
            )
            .toString(2)
    }

    private fun writeAtomicSession(value: ByteArray) {
        val stream = try {
            file.startWrite()
        } catch (_: IOException) {
            return
        }
        try {
            stream.write(value)
            file.finishWrite(stream)
        } catch (_: Exception) {
            file.failWrite(stream)
        }
    }

    private fun appendLogLine(line: String) {
        try {
            if (logFile.exists() && logFile.length() > MAX_LOG_FILE_BYTES) {
                if (prevLogFile.exists()) prevLogFile.delete()
                if (!logFile.renameTo(prevLogFile)) {
                    logFile.writeText("", Charsets.UTF_8)
                }
            }
            logFile.appendText(line, Charsets.UTF_8)
        } catch (_: IOException) {
            // Do not crash caller on full storage or transient FS error.
        }
    }

    private fun flushIo(timeoutMs: Long) {
        runCatching {
            ioExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun JSONObject.removeSecrets() = apply {
        val identity = optString("stationIdentity")
        if (identity.isNotBlank()) {
            put(
                "stationIdentityHash",
                MessageDigest.getInstance("SHA-256")
                    .digest(identity.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                    .take(24),
            )
        }
        remove("password")
        remove("ssid")
        remove("id")
        remove("stationIdentity")
    }

    private fun encode(s: SetupSession) = JSONObject().apply {
        put("id", s.id)
        put("modelId", s.modelId)
        put("platform", s.platform)
        put("ssid", s.ssid)
        put("password", s.password)
        put("resolver", s.resolver)
        put("method", s.method.name)
        put("legacyWpa", s.legacyWpa)
        put("phase", s.phase.name)
        put("stationIp", s.stationIp)
        put("stationIdentity", s.stationIdentity)
        put("currentVersion", s.currentVersion)
        put("targetVersion", s.targetVersion)
        put("transferredBytes", s.transferredBytes)
        put("totalBytes", s.totalBytes)
        put("completedOperations", JSONArray(s.completedOperations.toList()))
        put("lastObservation", s.lastObservation)
        put("lastEventKey", s.lastEventKey)
        put("lastAdbAddress", s.lastAdbAddress)
    }

    private fun load(): SetupSession? = try {
        val s = JSONObject(String(file.readFully(), Charsets.UTF_8))
        val phase = runCatching { SetupPhase.valueOf(s.optString("phase")) }
            .getOrDefault(SetupPhase.PREPARING)
        SetupSession(
            s.getString("id"),
            s.getString("modelId"),
            s.getString("platform"),
            s.getString("ssid"),
            s.getString("password"),
            s.getString("resolver"),
            ConnectionMethod.valueOf(s.getString("method")),
            s.optBoolean("legacyWpa"),
            phase = phase,
            stationIp = s.optString("stationIp"),
            stationIdentity = s.optString("stationIdentity"),
            currentVersion = s.optString("currentVersion"),
            targetVersion = s.optString("targetVersion"),
            transferredBytes = s.optLong("transferredBytes"),
            totalBytes = s.optLong("totalBytes"),
            lastObservation = s.optLong("lastObservation"),
            lastEventKey = s.optString("lastEventKey"),
            lastAdbAddress = s.optString("lastAdbAddress"),
            completedOperations = s.optJSONArray("completedOperations")
                ?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                ?: emptySet(),
        )
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val MAX_LOG_FILE_BYTES: Long = 2_000_000L
        private const val MAX_DIAGNOSTIC_LOG_BYTES: Int = 256 * 1024
    }
}