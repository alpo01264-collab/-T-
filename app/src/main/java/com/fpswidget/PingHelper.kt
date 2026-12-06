package com.fpswidget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Ping: TCP-connect до 1.1.1.1:53 (быстро, без ICMP-прав).
 * Если недоступно — HTTPS HEAD до https://www.google.com/generate_204
 */
object PingHelper {

    suspend fun measure(): Long? = withContext(Dispatchers.IO) {
        tcpPing("1.1.1.1", 53, 1500)
            ?: tcpPing("8.8.8.8", 53, 1500)
            ?: httpsPing()
    }

    private fun tcpPing(host: String, port: Int, timeoutMs: Int): Long? {
        return try {
            val start = System.nanoTime()
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), timeoutMs)
            }
            (System.nanoTime() - start) / 1_000_000
        } catch (_: Exception) {
            null
        }
    }

    private fun httpsPing(): Long? {
        var conn: HttpsURLConnection? = null
        return try {
            val start = System.nanoTime()
            conn = URL("https://www.google.com/generate_204").openConnection() as HttpsURLConnection
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            conn.requestMethod = "HEAD"
            conn.connect()
            conn.responseCode // форсируем запрос
            (System.nanoTime() - start) / 1_000_000
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
