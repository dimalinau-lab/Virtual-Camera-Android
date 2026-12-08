package com.example.ccamera

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread

/**
 * Обработчик мгновенного сопряжения по QR-коду (vcam://pair?ip=...&port=8889&token=...&name=...).
 * Сохраняет криптографический токен (используется и для авторизации, и для AES-256-GCM)
 * и отправляет UDP-подтверждение на ПК для автоматического запуска стрима.
 */
object QrPairingHelper {
    private const val TAG = "QrPairingHelper"

    data class QrPairData(
        val pcIp: String,
        val udpPort: Int,
        val pairToken: String,
        val pcName: String
    )

    fun parseUri(raw: String?): QrPairData? {
        if (raw.isNullOrBlank()) return null
        val uri = try { Uri.parse(raw.trim()) } catch (_: Exception) { return null }
        if (uri.scheme != "vcam" || uri.host != "pair") return null

        val ip = uri.getQueryParameter("ip")?.trim() ?: return null
        if (!isPrivateLanIp(ip)) return null

        val port = uri.getQueryParameter("port")?.toIntOrNull()?.coerceIn(1024, 65535) ?: 8888
        val token = uri.getQueryParameter("token")?.trim() ?: return null
        if (token.length < 16) return null

        val pcName = uri.getQueryParameter("name")?.trim()?.ifBlank { "VirtualCamPC" } ?: "VirtualCamPC"
        return QrPairData(ip, port, token, pcName)
    }

    private fun isPrivateLanIp(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val b = parts.map { it.toIntOrNull() ?: return false }
        if (b.any { it !in 0..255 }) return false
        return b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168)
    }

    fun handleIntent(context: Context, intent: Intent?): Boolean {
        val dataStr = intent?.dataString ?: return false
        return completeQrPairing(context, dataStr)
    }

    fun completeQrPairing(context: Context, rawUri: String): Boolean {
        val parsed = parseUri(rawUri) ?: return false

        // 1. Сохраняем токен синхронно (commit) до отправки UDP-пакета, чтобы ПК сразу прошёл авторизацию
        val clientId = "pc-${parsed.pcName}"
        val prefs = context.getSharedPreferences("vcam_paired_clients", Context.MODE_PRIVATE)
        prefs.edit().putString(clientId, parsed.pairToken).commit()
        PcWakeManager.savePcInfo(context, ip = parsed.pcIp, mode = "wifi")

        Toast.makeText(context, "QR: подключение к ${parsed.pcName}...", Toast.LENGTH_SHORT).show()

        // 2. Отправляем 3 UDP-пакета подтверждения на ПК (unicast + LAN broadcast на порт 8888)
        thread(isDaemon = true, name = "QrPair-UdpAck") {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply { broadcast = true }
                val payload = JSONObject().apply {
                    put("service", "VirtualCamNative")
                    put("action", "qr_pair")
                    put("pair_token", parsed.pairToken)
                    put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}")
                }.toString().toByteArray(Charsets.UTF_8)

                val addr = InetAddress.getByName(parsed.pcIp)
                val bcast = InetAddress.getByName("255.255.255.255")
                val packet = DatagramPacket(payload, payload.size, addr, parsed.udpPort)
                val bcastPacket = DatagramPacket(payload, payload.size, bcast, parsed.udpPort)
                repeat(3) {
                    try { socket.send(packet) } catch (_: Exception) {}
                    try { socket.send(bcastPacket) } catch (_: Exception) {}
                    Thread.sleep(150)
                }
                Log.i(TAG, "QR pairing UDP ack sent to ${parsed.pcIp}:${parsed.udpPort}")
            } catch (e: Exception) {
                Log.w(TAG, "QR pairing UDP ack error: ${e.message}")
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }
        return true
    }
}
