package dev.alicebridge.app

import dev.alicebridge.bridge.DnsWire
import dev.alicebridge.domain.ContractV1
import dev.alicebridge.domain.NetworkTimeouts
import dev.alicebridge.domain.SetupSession
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

/** Control feedback uses DNS TXT; speaker HTTP/TLS is never decrypted by the app. */
class BackendClient(
    private val token: String,
    private val timeouts: NetworkTimeouts = NetworkTimeouts(),
    private val dnsPort: Int = ContractV1.DEFAULT_DNS_PORT,
) {
    private val random = SecureRandom()

    fun poll(session: SetupSession, mode: String = "normal"): JSONObject {
        val hint = when (session.modelId) {
            "lite2" -> "ca-plum"
            "mini3" -> "ca-bergamot"
            else -> if (session.platform == "yandexstation") "yandexstation" else ""
        }
        val name = "status.$token.${hint.ifBlank { "base" }}.${
            if (mode == "manual") "manual" else "normal"
        }.alicebridge.invalid"

        var lastIoError: IOException? = null
        var response: ByteArray? = null
        var sentQuery: ByteArray? = null

        for (attempt in 0 until timeouts.maxRetries) {
            if (Thread.currentThread().isInterrupted) {
                throw IOException("Опрос статуса сервера прерван")
            }
            val query = DnsWire.query(name, 16, random.nextInt(65536))
            try {
                response = Socket().use { socket ->
                    socket.connect(InetSocketAddress(session.resolver, dnsPort), timeouts.dnsConnectMs)
                    socket.soTimeout = timeouts.dnsReadMs
                    DnsWire.writeFrame(socket.getOutputStream(), query)
                    DnsWire.readFrame(socket.getInputStream())
                }
                sentQuery = query
                break
            } catch (e: IOException) {
                lastIoError = e
                if (attempt + 1 < timeouts.maxRetries) {
                    try {
                        Thread.sleep(timeouts.retryDelayMs(attempt))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Опрос статуса сервера прерван", e)
                    }
                }
            }
        }

        val packet = response ?: throw (lastIoError ?: IOException("Нет ответа от DNS-сервера"))
        val query = sentQuery ?: error("Внутренняя ошибка формирования DNS-запроса")
        require(packet.size >= 12) { "DNS-ответ статуса усечён (${packet.size} Б)" }
        require(packet[0] == query[0] && packet[1] == query[1]) { "DNS ID статуса не совпал" }
        val echo = packet.clone().also { it[2] = (it[2].toInt() and 0x7f).toByte() }
        val question = DnsWire.question(echo)
        require(question.name() == name && question.type() == 16) { "DNS question статуса не совпал" }
        require(DnsWire.status(packet).startsWith("NOERROR")) { "Сервер не вернул статус через DNS" }

        val rawJson = DnsWire.txtAnswers(packet).firstOrNull()
            ?: error("В DNS нет статуса сервера")
        val payload = try {
            JSONObject(rawJson)
        } catch (e: JSONException) {
            throw IllegalStateException("Сервер вернул некорректный JSON статуса через DNS", e)
        }

        return payload.also {
            if (it.optString("status") in setOf("ambiguous", "model_mismatch")) {
                error(it.optString("message", "Не удалось однозначно определить сеанс колонки"))
            }
            if (session.modelId in setOf("lite2", "mini3")) {
                require(it.optString("retail_ca_mode") == session.platform) {
                    "Сервер ещё не поддерживает режим retail CA для выбранной модели. Нужен обновлённый backend; не подключайте колонку, пока режим без OTA не подтверждён."
                }
            }
            require(it.optInt("feedback_schema") >= 2) {
                "Обновите сервер AliceBridge: требуется feedback_schema=2. Старый статус не используем как подтверждение прогресса."
            }
        }
    }
}