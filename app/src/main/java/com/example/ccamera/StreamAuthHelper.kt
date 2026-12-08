package com.example.ccamera

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest

object StreamAuthHelper {
    private const val TAG = "StreamAuthHelper"
    private const val AUTH_PREFIX = "MCAUTH "
    private const val HANDSHAKE_TIMEOUT_MS = 450
    private const val MAX_LINE_BYTES = 256

    fun isLegacyTcpAllowed(context: Context?): Boolean {
        if (context == null) return false
        val prefs = context.getSharedPreferences("vcam_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("allow_legacy_tcp", false)
    }

    fun setLegacyTcpAllowed(context: Context, allowed: Boolean) {
        val prefs = context.getSharedPreferences("vcam_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("allow_legacy_tcp", allowed).apply()
        Log.i(TAG, "allow_legacy_tcp обновлён: $allowed")
    }

    fun isTokenValid(context: Context?, token: String): Boolean {
        if (token.isBlank()) return false
        if (PairingManager.isEphemeralTokenValid(token)) return true
        if (context == null) return false
        val prefs = context.getSharedPreferences("vcam_paired_clients", Context.MODE_PRIVATE)
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        var matched = false
        for (value in prefs.all.values) {
            val stored = value as? String ?: continue
            if (MessageDigest.isEqual(tokenBytes, stored.toByteArray(Charsets.UTF_8))) {
                matched = true
            }
        }
        return matched
    }

    fun authenticateClientSocket(context: Context?, socket: Socket): Boolean {
        return authenticateClientSocketWithToken(context, socket).first
    }

    fun authenticateClientSocketWithToken(context: Context?, socket: Socket): Pair<Boolean, String?> {
        val remoteAddr = socket.inetAddress
        if (remoteAddr != null && remoteAddr.isLoopbackAddress) {
            return Pair(true, null)
        }

        val allowLegacy = isLegacyTcpAllowed(context)
        val prevTimeout = try { socket.soTimeout } catch (_: Exception) { 0 }
        val baos = ByteArrayOutputStream()
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val input = socket.getInputStream()
            while (baos.size() < MAX_LINE_BYTES) {
                val b = input.read()
                if (b == -1) {
                    return Pair(false, null)
                }
                if (b == '\n'.code) {
                    break
                }
                if (b != '\r'.code) {
                    baos.write(b)
                }
            }
            val line = baos.toString(Charsets.UTF_8.name())
            if (!line.startsWith(AUTH_PREFIX)) {
                Log.w(TAG, "Отклонено TCP-подключение без корректного MCAUTH от ${socket.remoteSocketAddress}")
                return Pair(false, null)
            }
            val token = line.substring(AUTH_PREFIX.length).trim()
            val ok = isTokenValid(context, token)
            if (!ok) {
                Log.w(TAG, "Отклонено TCP-подключение с недействительным токеном от ${socket.remoteSocketAddress}")
            }
            return Pair(ok, if (ok) token else null)
        } catch (_: SocketTimeoutException) {
            if (baos.size() == 0 && allowLegacy) {
                Log.i(TAG, "Legacy TCP handshake fallback разрешён для ${socket.remoteSocketAddress}")
                return Pair(true, null)
            }
            Log.w(TAG, "Таймаут TCP handshake от ${socket.remoteSocketAddress}")
            return Pair(false, null)
        } catch (e: Exception) {
            Log.w(TAG, "Ошибка TCP handshake: ${e.message}")
            return Pair(false, null)
        } finally {
            try {
                socket.soTimeout = prevTimeout
            } catch (_: Exception) {}
        }
    }
}
