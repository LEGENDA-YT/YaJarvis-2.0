package dev.alicebridge.domain

object ContractV1 {
    const val SCHEMA_VERSION: Int = 1
    const val HEADER_JARVIS: String = "X-Jarvis"
    const val HEADER_JARVIS_VALUE: String = "1"
    const val HEALTH_ENDPOINT: String = "/healthz"
    const val LOOPBACK_HOST: String = "127.0.0.1"
    const val LAN_BIND_HOST: String = "0.0.0.0"
    const val DEFAULT_RESOLVER_IPV4: String = "78.24.223.83"
    const val DEFAULT_DNS_PORT: Int = 53
    const val DEFAULT_LOCAL_DNS_PROXY_PORT: Int = 5354
    const val DEFAULT_HTTP_PROBE_PORT: Int = 80
    const val DEFAULT_JARVIS_PORT: Int = 8080
    val DEFAULT_JARVIS_FALLBACK_PORTS: List<Int> = listOf(8088, 8081, 8090)
}

enum class JarvisExecutionMode(val wireValue: String) {
    HYBRID_ON_DEVICE("hybrid"),
    COMPANION_ONLY("companion"),
    ON_DEVICE_ONLY("on_device"),
    ;

    companion object {
        fun fromWire(value: String?): JarvisExecutionMode =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) }
                ?: HYBRID_ON_DEVICE
    }
}

data class NetworkTimeouts(
    val dnsConnectMs: Int = 2_000,
    val dnsReadMs: Int = 2_500,
    val probeConnectMs: Int = 2_500,
    val probeReadMs: Int = 6_000,
    val httpProbeReadMs: Int = 4_000,
    val healthCheckMs: Int = 2_000,
    val maxRetries: Int = 3,
    val retryBaseDelayMs: Long = 350L,
    val retryMaxDelayMs: Long = 4_000L,
) {
    init {
        require(dnsConnectMs in 200..30_000) { "dnsConnectMs out of range: $dnsConnectMs" }
        require(dnsReadMs in 200..30_000) { "dnsReadMs out of range: $dnsReadMs" }
        require(probeConnectMs in 200..30_000) { "probeConnectMs out of range: $probeConnectMs" }
        require(probeReadMs in 200..60_000) { "probeReadMs out of range: $probeReadMs" }
        require(httpProbeReadMs in 200..30_000) { "httpProbeReadMs out of range: $httpProbeReadMs" }
        require(healthCheckMs in 200..15_000) { "healthCheckMs out of range: $healthCheckMs" }
        require(maxRetries in 1..10) { "maxRetries out of range: $maxRetries" }
        require(retryBaseDelayMs in 50L..10_000L) { "retryBaseDelayMs out of range: $retryBaseDelayMs" }
        require(retryMaxDelayMs >= retryBaseDelayMs) { "retryMaxDelayMs < retryBaseDelayMs" }
    }

    fun retryDelayMs(attemptIndex: Int): Long {
        val shift = attemptIndex.coerceIn(0, 10)
        val scaled = retryBaseDelayMs * (1L shl shift)
        return scaled.coerceAtMost(retryMaxDelayMs)
    }
}

data class WatchdogPolicy(
    val healthIntervalMs: Long = 5_000L,
    val maxConsecutiveFailures: Int = 3,
    val baseBackoffMs: Long = 1_000L,
    val maxBackoffMs: Long = 30_000L,
    val maxRestartsInWindow: Int = 5,
    val restartWindowMs: Long = 120_000L,
) {
    init {
        require(healthIntervalMs in 1_000L..60_000L) { "healthIntervalMs out of range" }
        require(maxConsecutiveFailures in 1..10) { "maxConsecutiveFailures out of range" }
        require(baseBackoffMs in 250L..30_000L) { "baseBackoffMs out of range" }
        require(maxBackoffMs >= baseBackoffMs) { "maxBackoffMs < baseBackoffMs" }
        require(maxRestartsInWindow in 1..20) { "maxRestartsInWindow out of range" }
        require(restartWindowMs >= 10_000L) { "restartWindowMs out of range" }
    }

    fun backoffDelayMs(restartAttempt: Int): Long {
        val shift = restartAttempt.coerceIn(0, 10)
        val scaled = baseBackoffMs * (1L shl shift)
        return scaled.coerceAtMost(maxBackoffMs)
    }
}

data class UnifiedConfig(
    val schemaVersion: Int = ContractV1.SCHEMA_VERSION,
    val resolverIpv4: String = ContractV1.DEFAULT_RESOLVER_IPV4,
    val dnsPort: Int = ContractV1.DEFAULT_DNS_PORT,
    val localDnsProxyPort: Int = ContractV1.DEFAULT_LOCAL_DNS_PROXY_PORT,
    val httpProbePort: Int = ContractV1.DEFAULT_HTTP_PROBE_PORT,
    val jarvisPort: Int = ContractV1.DEFAULT_JARVIS_PORT,
    val jarvisFallbackPorts: List<Int> = ContractV1.DEFAULT_JARVIS_FALLBACK_PORTS,
    val jarvisAllowLan: Boolean = false,
    val jarvisAutoStart: Boolean = true,
    val jarvisMode: JarvisExecutionMode = JarvisExecutionMode.HYBRID_ON_DEVICE,
    val timeouts: NetworkTimeouts = NetworkTimeouts(),
    val watchdog: WatchdogPolicy = WatchdogPolicy(),
) {
    val jarvisBindHost: String
        get() = if (jarvisAllowLan) ContractV1.LAN_BIND_HOST else ContractV1.LOOPBACK_HOST

    val jarvisListenAddr: String
        get() = "$jarvisBindHost:$jarvisPort"

    fun validate(): UnifiedConfig = apply {
        require(schemaVersion == ContractV1.SCHEMA_VERSION) { "Unsupported config schema: $schemaVersion" }
        require(resolverIpv4.isNotBlank()) { "resolverIpv4 must not be blank" }
        require(dnsPort in 1..65535) { "dnsPort out of range: $dnsPort" }
        require(localDnsProxyPort in 1024..65535) { "localDnsProxyPort out of range: $localDnsProxyPort" }
        require(httpProbePort in 1..65535) { "httpProbePort out of range: $httpProbePort" }
        require(jarvisPort in 1024..65535) { "jarvisPort out of range: $jarvisPort" }
        require(jarvisFallbackPorts.all { it in 1024..65535 }) { "Invalid fallback port" }
    }
}