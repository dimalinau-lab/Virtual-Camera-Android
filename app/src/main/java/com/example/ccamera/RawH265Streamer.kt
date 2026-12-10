package com.example.ccamera

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.DataOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RawH265Streamer(
    private val port: Int = 8554,
    @Volatile private var width: Int = 1280,
    @Volatile private var height: Int = 720,
    bitRate: Int = 5_500_000,
    @Volatile var frameRate: Int = 60,
    private val listener: StatusListener? = null,
    private val context: Context? = null
) {
    interface StatusListener {
        fun onStatusChanged(status: String, isConnected: Boolean)
    }

    companion object {
        private const val TAG = "RawH265Streamer"
        private const val MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_HEVC

        const val PKT_VIDEO_CONFIG: Byte = 1
        const val PKT_VIDEO_FRAME: Byte  = 2
        const val PKT_AUDIO_CONFIG: Byte = 3
        const val PKT_AUDIO: Byte        = 4
        const val PKT_STATUS: Byte       = 5
        const val PKT_PING: Byte         = 6
    }

    @Volatile
    var activeMimeType: String = MIME_TYPE
        private set

    private fun videoConfigFlags(): Byte =
        if (activeMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) 0x03 else 0x01

    private fun videoFrameFlags(isKey: Boolean): Byte {
        val codecBit = if (activeMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) 0x02 else 0x00
        val keyBit = if (isKey) 0x01 else 0x00
        return (codecBit or keyBit).toByte()
    }

    @Volatile
    var bitRate: Int = bitRate
        private set

    private var nominalBitrate: Int = bitRate
    private var lastAbrDropMs: Long = 0L
    private var lastAbrRecoverMs: Long = 0L

    @Volatile
    private var mediaCodec: MediaCodec? = null
    private val codecLock = Object()
    @Volatile
    private var isReinitInProgress = false
    var inputSurface: Surface? = null
        private set

    private var serverSocket: ServerSocket? = null
    @Volatile
    private var clientSocket: Socket? = null
    @Volatile
    private var dataOutputStream: DataOutputStream? = null
    @Volatile
    private var activeCrypto: StreamCrypto? = null

    private val isRunning = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)

    @Volatile
    var isPaused: Boolean = false
        private set

    private val serverExecutor = Executors.newSingleThreadExecutor()
    private val codecExecutor = Executors.newSingleThreadExecutor()

    class StreamPacket(
        var type: Byte = PKT_VIDEO_FRAME,
        var flags: Byte = 0,
        var data: ByteArray = ByteArray(256 * 1024),
        var size: Int = 0,
        var ptsUs: Long = 0L,
        var isVideo: Boolean = true,
        var isKey: Boolean = false,
        var tNs: Long = System.nanoTime()
    )

    private val networkExecutor = Executors.newSingleThreadExecutor()
    private val packetPool = ConcurrentLinkedQueue<StreamPacket>()
    private val packetQueue = LinkedBlockingDeque<StreamPacket>()

    val queueAgeMs: Long
        get() {
            val first = packetQueue.peekFirst() ?: return 0L
            return (System.nanoTime() - first.tNs) / 1_000_000L
        }

    private fun obtainPacket(minCapacity: Int): StreamPacket {
        val pkt = packetPool.poll() ?: StreamPacket(data = ByteArray(maxOf(minCapacity, 256 * 1024)))
        if (pkt.data.size < minCapacity) {
            pkt.data = ByteArray(maxOf(minCapacity, pkt.data.size * 2))
        }
        return pkt
    }

    private fun recyclePacket(pkt: StreamPacket) {
        pkt.size = 0
        if (packetPool.size < 32) {
            packetPool.offer(pkt)
        }
    }

    fun enqueuePacket(type: Byte, flags: Byte, src: ByteArray, length: Int, ptsUs: Long, isVideo: Boolean, isKey: Boolean = false) {
        if (!isConnected.get() || !isRunning.get()) return
        if (isPaused && isVideo) return

        val pkt = obtainPacket(length)
        pkt.type = type
        pkt.flags = flags
        pkt.size = length
        pkt.ptsUs = ptsUs
        pkt.isVideo = isVideo
        pkt.isKey = isKey
        pkt.tNs = System.nanoTime()
        if (length > 0) {
            System.arraycopy(src, 0, pkt.data, 0, length)
        }

        while (packetQueue.size >= 32) {
            // Бережём системные/конфиг пакеты и ключевые кадры при переполнении очереди
            val dropTarget = packetQueue.firstOrNull { it.type == PKT_VIDEO_FRAME && !it.isKey }
                ?: packetQueue.firstOrNull { it.isVideo && !it.isKey }
                ?: packetQueue.peekFirst()
                ?: break
            if (!packetQueue.remove(dropTarget)) {
                val old = packetQueue.poll()
                if (old != null) recyclePacket(old)
            } else {
                recyclePacket(dropTarget)
            }
        }

        packetQueue.offer(pkt)
    }

    fun enqueuePacket(type: Byte, flags: Byte, buffer: ByteBuffer, offset: Int, length: Int, ptsUs: Long, isVideo: Boolean, isKey: Boolean = false) {
        if (!isConnected.get() || !isRunning.get()) return
        if (isPaused && isVideo) return

        val pkt = obtainPacket(length)
        pkt.type = type
        pkt.flags = flags
        pkt.size = length
        pkt.ptsUs = ptsUs
        pkt.isVideo = isVideo
        pkt.isKey = isKey
        pkt.tNs = System.nanoTime()
        if (length > 0) {
            val origPos = buffer.position()
            buffer.position(offset)
            buffer.get(pkt.data, 0, length)
            buffer.position(origPos)
        }

        while (packetQueue.size >= 32) {
            // Бережём системные/конфиг пакеты и ключевые кадры при переполнении очереди
            val dropTarget = packetQueue.firstOrNull { it.type == PKT_VIDEO_FRAME && !it.isKey }
                ?: packetQueue.firstOrNull { it.isVideo && !it.isKey }
                ?: packetQueue.peekFirst()
                ?: break
            if (!packetQueue.remove(dropTarget)) {
                val old = packetQueue.poll()
                if (old != null) recyclePacket(old)
            } else {
                recyclePacket(dropTarget)
            }
        }

        packetQueue.offer(pkt)
    }

    fun enqueueAudio(pcm: ByteArray, size: Int, ptsUs: Long) {
        if (!isConnected.get() || isPaused) return
        enqueuePacket(PKT_AUDIO, 0, pcm, size, ptsUs, isVideo = false)
    }

    fun enqueueStatus(json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        enqueuePacket(PKT_STATUS, 0, bytes, bytes.size, 0L, isVideo = false)
    }

    fun checkAbrCongestion(ageMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (ageMs > 180L) {
            if (now - lastAbrDropMs > 3000L && bitRate > 1_500_000) {
                val reduced = (bitRate * 0.75).toInt().coerceAtLeast(1_000_000)
                Log.w(TAG, "[ABR] Очередь $ageMs мс > 180 мс! Снижение битрейта: $bitRate -> $reduced")
                updateBitrate(reduced)
                lastAbrDropMs = now
            }
        } else if (ageMs < 60L && bitRate < nominalBitrate) {
            if (now - lastAbrDropMs > 5000L && now - lastAbrRecoverMs > 3000L) {
                val recovered = (bitRate + 500_000).coerceAtMost(nominalBitrate)
                Log.i(TAG, "[ABR] Сеть свободна ($ageMs мс). Восстановление: $bitRate -> $recovered")
                updateBitrate(recovered)
                lastAbrRecoverMs = now
            }
        }
    }

    fun checkLatencyDrop(ageMs: Long) {
        if (ageMs > 300L) {
            Log.w(TAG, "[LATENCY DROP] Задержка очереди $ageMs мс > 300 мс! Сброс видеоочереди...")
            flushVideoQueue()
            requestKeyFrame()
        }
    }

    fun flushVideoQueue() {
        val it = packetQueue.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.isVideo) {
                it.remove()
                recyclePacket(p)
            }
        }
    }

    private var cachedCsdBuffer: ByteArray? = null

    fun start() {
        if (isRunning.getAndSet(true)) return

        initMediaCodec()
        startServerSocket()
        startNetworkSender()
        startCodecLoop()
    }

    fun updateBitrate(newBitrate: Int) {
        this.bitRate = newBitrate
        this.nominalBitrate = maxOf(this.nominalBitrate, newBitrate)
        synchronized(codecLock) {
            if (isReinitInProgress || !isRunning.get()) return
            val codec = mediaCodec ?: return
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBitrate)
                }
                codec.setParameters(params)
                Log.i(TAG, "Битрейт динамически обновлен: $newBitrate bps")
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка динамической смены битрейта", e)
            }
        }
    }

    fun pauseStreaming() {
        isPaused = true
    }

    fun resumeStreaming() {
        isPaused = false
        requestKeyFrame()
    }

    @Synchronized
    fun reinitCodec(newWidth: Int, newHeight: Int, newFps: Int, newBitrate: Int): Surface? {
        Log.i(TAG, "reinitCodec: $newWidth x $newHeight @ $newFps FPS, $newBitrate bps")
        this.width = newWidth
        this.height = newHeight
        this.frameRate = newFps
        this.bitRate = newBitrate
        this.nominalBitrate = newBitrate

        flushVideoQueue()
        synchronized(this) {
            cachedCsdBuffer = null
        }

        isReinitInProgress = true
        synchronized(codecLock) {
            stopCodecOnly()
            initMediaCodec()
            isReinitInProgress = false
        }
        return inputSurface
    }

    fun disconnectClient() {
        synchronized(this) {
            try {
                dataOutputStream?.close()
                clientSocket?.close()
            } catch (_: Exception) {}
            dataOutputStream = null
            clientSocket = null
            isConnected.set(false)
            while (true) {
                val leftover = packetQueue.poll() ?: break
                recyclePacket(leftover)
            }
        }
        if (isRunning.get()) {
            listener?.onStatusChanged("Ожидание подключения C++ клиента...", false)
        }
    }

    fun stopCodecOnly() {
        try {
            inputSurface?.release()
        } catch (_: Exception) {}
        inputSurface = null

        try {
            mediaCodec?.stop()
        } catch (_: Exception) {}
        try {
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null
    }

    private data class CodecAttempt(
        val mimeType: String,
        val w: Int,
        val h: Int,
        val fps: Int,
        val br: Int,
        val useVbr: Boolean,
        val opRate: Int,
        val intraRefresh: Boolean,
        val lowLatencyKeys: Boolean
    )

    private fun buildVideoFormat(a: CodecAttempt): MediaFormat {
        return MediaFormat.createVideoFormat(a.mimeType, a.w, a.h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (a.useVbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            setInteger(MediaFormat.KEY_BIT_RATE, a.br)
            setInteger(MediaFormat.KEY_FRAME_RATE, a.fps)

            if (a.lowLatencyKeys) {
                setInteger(MediaFormat.KEY_CAPTURE_RATE, a.fps)
                if (a.intraRefresh && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, a.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
                } else {
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }

                // Ультра-низкая задержка (Ultra Low-Latency):
                setInteger("latency", 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    if (a.opRate > 0) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, a.opRate)
                    }
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            } else {
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
        }
    }

    private fun tryConfigureEncoder(a: CodecAttempt): Pair<MediaCodec, String>? {
        val candidates = DeviceCompat.findHardwareEncoders(a.mimeType)
        val orderedNames = candidates.filter {
            DeviceCompat.isEncoderSizeSupported(it, a.mimeType, a.w, a.h, a.fps)
        }
        for (name in orderedNames) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createByCodecName(name)
                codec.configure(buildVideoFormat(a), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec to name
            } catch (_: Exception) {
                try { codec?.release() } catch (_: Exception) {}
            }
        }
        var fallbackCodec: MediaCodec? = null
        return try {
            fallbackCodec = MediaCodec.createEncoderByType(a.mimeType)
            fallbackCodec.configure(buildVideoFormat(a), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            fallbackCodec to "default:${a.mimeType}"
        } catch (_: Exception) {
            try { fallbackCodec?.release() } catch (_: Exception) {}
            null
        }
    }

    private fun initMediaCodec() {
        try {
            stopCodecOnly()

            val is4K = (width >= 3840 || height >= 2160)
            val isHighFps = (frameRate >= 60)
            val attempts = mutableListOf<CodecAttempt>()
            val hevc = MediaFormat.MIMETYPE_VIDEO_HEVC
            val avc = MediaFormat.MIMETYPE_VIDEO_AVC

            // 1. HEVC с низкой задержкой
            if (is4K) {
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, true, maxOf(frameRate, 60), false, true))
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, maxOf(frameRate, 60), false, true))
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, frameRate, true, true))
            } else if (isHighFps) {
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, maxOf(frameRate * 2, 120), false, true))
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, frameRate, false, true))
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, frameRate, true, true))
            } else {
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, frameRate, true, true))
                attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, frameRate, false, true))
            }
            // 2. HEVC без vendor/low-latency ключей (MediaTek / старые Exynos / Unisoc)
            attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, true, 0, false, false))
            attempts.add(CodecAttempt(hevc, width, height, frameRate, bitRate, false, 0, false, false))

            // 3. H.264 (AVC) фолбэк в текущем разрешении и FPS
            attempts.add(CodecAttempt(avc, width, height, frameRate, bitRate, false, frameRate, false, true))
            attempts.add(CodecAttempt(avc, width, height, frameRate, bitRate, true, 0, false, false))
            attempts.add(CodecAttempt(avc, width, height, frameRate, bitRate, false, 0, false, false))

            // 4. Снижение FPS до 30, если устройство не тянет 60 FPS аппаратно
            if (frameRate > 30) {
                attempts.add(CodecAttempt(hevc, width, height, 30, bitRate, true, 0, false, false))
                attempts.add(CodecAttempt(avc, width, height, 30, bitRate, true, 0, false, false))
            }

            // 5. Безопасный 720p30 H.264 фолбэк с сохранением ориентации
            if (width > 1280 || height > 1280) {
                val safeW = if (width >= height) 1280 else 720
                val safeH = if (width >= height) 720 else 1280
                val safeBr = minOf(bitRate, 4_000_000)
                attempts.add(CodecAttempt(avc, safeW, safeH, 30, safeBr, true, 0, false, false))
                attempts.add(CodecAttempt(avc, safeW, safeH, 30, safeBr, false, 0, false, false))
            }

            var configuredCodec: MediaCodec? = null
            var configuredAttempt: CodecAttempt? = null
            var configuredName = ""
            for (attempt in attempts) {
                val res = tryConfigureEncoder(attempt)
                if (res != null) {
                    configuredCodec = res.first
                    configuredName = res.second
                    configuredAttempt = attempt
                    break
                }
            }

            val codec = configuredCodec ?: throw RuntimeException("Failed to configure HEVC/AVC MediaCodec")
            val chosen = configuredAttempt!!
            activeMimeType = chosen.mimeType
            width = chosen.w
            height = chosen.h
            frameRate = chosen.fps
            bitRate = chosen.br

            inputSurface = codec.createInputSurface()
            codec.start()
            mediaCodec = codec

            synchronized(this) {
                cachedCsdBuffer = null
            }
            Log.i(TAG, "MediaCodec сконфигурирован (${chosen.mimeType}, ${chosen.w}x${chosen.h}@${chosen.fps}, hw=$configuredName, lowLat=${chosen.lowLatencyKeys}, br=${chosen.br})")
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка инициализации MediaCodec", e)
            listener?.onStatusChanged("Ошибка кодека: ${e.message}", false)
        }
    }

    private fun startServerSocket() {
        serverExecutor.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress("0.0.0.0", port))
                serverSocket = ss
                Log.i(TAG, "Видео-сервер слушает интерфейс 0.0.0.0 на порту $port")

                while (isRunning.get()) {
                    try {
                        val socket = ss.accept()
                        val (authOk, authToken) = StreamAuthHelper.authenticateClientSocketWithToken(
                            context ?: PairingManager.appContext,
                            socket
                        )
                        if (!authOk) {
                            try { socket.close() } catch (_: Exception) {}
                            continue
                        }
                        socket.tcpNoDelay = true // Отключаем задержку Nagle для мгновенной отправки
                        socket.keepAlive = true
                        socket.trafficClass = 0x10 // IPTOS_LOWDELAY для приоритетной сетевой отправки
                        socket.sendBufferSize = 256 * 1024 // 256 КБ буфер сокета: баланс под 4K IDR без скрытой очереди

                        var stream: DataOutputStream
                        synchronized(this) {
                            clientSocket?.close()
                            clientSocket = socket
                            stream = DataOutputStream(java.io.BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
                            dataOutputStream = stream
                            activeCrypto = if (!authToken.isNullOrBlank()) StreamCrypto(authToken) else null
                            isConnected.set(true)
                            isPaused = false
                        }

                        listener?.onStatusChanged("Стриминг активен", true)

                        // 1. Отправляем конфигурацию аудио (48000 Гц, 1 канал, 16-бит PCM)
                        val audioCfg = ByteBuffer.allocate(8).apply {
                            putInt(48000)
                            putShort(1.toShort())
                            putShort(16.toShort())
                        }.array()
                        enqueuePacket(PKT_AUDIO_CONFIG, 0, audioCfg, audioCfg.size, 0L, isVideo = false)

                        // 2. Отправляем кэшированный CSD (VPS/SPS/PPS) в заголовке MUX
                        synchronized(this) {
                            cachedCsdBuffer?.let { csd ->
                                enqueuePacket(PKT_VIDEO_CONFIG, videoConfigFlags(), csd, csd.size, 0L, isVideo = true, isKey = true)
                            }
                        }

                        // 3. Отправляем текущий статус потока
                        enqueueStatus("{\"width\":$width,\"height\":$height,\"fps\":$frameRate,\"bitrate\":$bitRate}")

                        // 4. Немедленно запрашиваем ключевой кадр (IDR / Key-frame) для нового клиента
                        requestKeyFrame()

                        val inStream = socket.getInputStream()
                        val buffer = ByteArray(128)
                        while (isRunning.get() && isConnected.get()) {
                            val read = inStream.read(buffer)
                            if (read == -1) break
                        }
                    } catch (e: IOException) {
                        if (!isRunning.get()) break
                    } finally {
                        disconnectClient()
                    }
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    Log.e(TAG, "Ошибка сервера видео", e)
                }
            }
        }
    }

    fun requestSyncFrame() {
        requestKeyFrame()
    }

    fun requestKeyFrame() {
        synchronized(codecLock) {
            if (isReinitInProgress || !isRunning.get()) return
            val codec = mediaCodec ?: return
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                codec.setParameters(params)
                Log.i(TAG, "Запрошен ключевой кадр (IDR / Sync Frame)")
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка запроса ключевого кадра", e)
            }
        }
    }

    private fun startNetworkSender() {
        networkExecutor.execute {
            Log.i(TAG, "Асинхронный поток отправки пакетов MUX (NetworkSender) запущен")
            val header = ByteArray(16)
            header[0] = 0x4D.toByte() // 'M'
            header[1] = 0x43.toByte() // 'C'
            val txScratch = ByteArray(128 * 1024 + 16)
            txScratch[0] = 0x4D.toByte()
            txScratch[1] = 0x43.toByte()

            var lastPacketSentMs = SystemClock.elapsedRealtime()
            while (isRunning.get()) {
                try {
                    val pkt = packetQueue.poll(50, TimeUnit.MILLISECONDS)
                    if (pkt == null) {
                        val nowMs = SystemClock.elapsedRealtime()
                        if (isConnected.get() && nowMs - lastPacketSentMs >= 1500L) {
                            val stream = dataOutputStream
                            if (stream != null) {
                                header[2] = PKT_PING
                                header[3] = 0
                                for (i in 4..15) header[i] = 0
                                stream.write(header, 0, 16)
                                stream.flush()
                                lastPacketSentMs = nowMs
                            }
                        }
                        continue
                    }
                    if (!isConnected.get() || (isPaused && pkt.isVideo)) {
                        recyclePacket(pkt)
                        continue
                    }

                    val stream = dataOutputStream ?: run {
                        recyclePacket(pkt)
                        continue
                    }

                    val crypto = activeCrypto
                    val rawLen = pkt.size
                    val shouldEncrypt = crypto != null && rawLen > 0 && pkt.type != PKT_PING && pkt.type != PKT_AUDIO_CONFIG
                    val outLen = if (shouldEncrypt) rawLen + StreamCrypto.OVERHEAD else rawLen

                    header[2] = pkt.type
                    header[3] = if (shouldEncrypt) (pkt.flags.toInt() or StreamCrypto.MC_FLAG_ENCRYPTED).toByte() else pkt.flags

                    header[4] = ((outLen ushr 24) and 0xFF).toByte()
                    header[5] = ((outLen ushr 16) and 0xFF).toByte()
                    header[6] = ((outLen ushr 8) and 0xFF).toByte()
                    header[7] = (outLen and 0xFF).toByte()

                    val pts = pkt.ptsUs
                    header[8] = ((pts ushr 56) and 0xFF).toByte()
                    header[9] = ((pts ushr 48) and 0xFF).toByte()
                    header[10] = ((pts ushr 40) and 0xFF).toByte()
                    header[11] = ((pts ushr 32) and 0xFF).toByte()
                    header[12] = ((pts ushr 24) and 0xFF).toByte()
                    header[13] = ((pts ushr 16) and 0xFF).toByte()
                    header[14] = ((pts ushr 8) and 0xFF).toByte()
                    header[15] = (pts and 0xFF).toByte()

                    val payloadBytes = if (shouldEncrypt) crypto!!.encrypt(pkt.data, rawLen, header) else pkt.data
                    val payloadLen = if (shouldEncrypt) payloadBytes.size else rawLen

                    if (payloadLen in 1..(txScratch.size - 16)) {
                        System.arraycopy(header, 2, txScratch, 2, 14)
                        System.arraycopy(payloadBytes, 0, txScratch, 16, payloadLen)
                        stream.write(txScratch, 0, 16 + payloadLen)
                    } else {
                        stream.write(header, 0, 16)
                        if (payloadLen > 0) {
                            stream.write(payloadBytes, 0, payloadLen)
                        }
                    }
                    if (pkt.isVideo || packetQueue.isEmpty()) {
                        stream.flush()
                    }
                    lastPacketSentMs = SystemClock.elapsedRealtime()
                    recyclePacket(pkt)
                } catch (e: Exception) {
                    if (isRunning.get() && isConnected.get()) {
                        Log.e(TAG, "Ошибка передачи пакета по сети", e)
                        disconnectClient()
                    }
                }
            }
        }
    }

    private fun startCodecLoop() {
        codecExecutor.execute {
            val bufferInfo = MediaCodec.BufferInfo()
            var lastFrameTimeNs = 0L
            var frameCount = 0
            var totalDeltaMs = 0L

            Log.i("ROUTING_DEBUG", "Поток чтения MediaCodec запущен")

            while (isRunning.get()) {
                if (isReinitInProgress) {
                    try { Thread.sleep(5) } catch (_: Exception) {}
                    continue
                }
                val codec = mediaCodec
                if (codec == null) {
                    try { Thread.sleep(10) } catch (_: Exception) {}
                    continue
                }

                try {
                    synchronized(codecLock) {
                        if (mediaCodec !== codec || isReinitInProgress) return@synchronized
                        var outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, 1_500L)
                        while (outputBufferIndex >= 0) {
                            val outputBuffer = codec.getOutputBuffer(outputBufferIndex)
                            if (outputBuffer != null && bufferInfo.size > 0) {
                                frameCount++
                                if (frameCount <= 5) {
                                    Log.i("ROUTING_DEBUG", "Кодек выдал кадр #${frameCount}, размер: ${bufferInfo.size} байт, флаги: ${bufferInfo.flags}")
                                }

                                val nowNs = System.nanoTime()
                                if (lastFrameTimeNs != 0L) {
                                    val deltaMs = (nowNs - lastFrameTimeNs) / 1_000_000f
                                    totalDeltaMs += deltaMs.toLong()
                                    if (frameCount % 60 == 0) {
                                        val avgDeltaMs = totalDeltaMs.toFloat() / 60f
                                        val calcFps = if (avgDeltaMs > 0) 1000f / avgDeltaMs else 0f
                                        Log.i(TAG, "MediaCodec output: дельта между буферами = ${String.format(java.util.Locale.US, "%.1f", deltaMs)}мс (~${String.format(java.util.Locale.US, "%.1f", calcFps)} FPS)")
                                        totalDeltaMs = 0L
                                    }
                                }
                                lastFrameTimeNs = nowNs

                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                                val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                                if (isCodecConfig) {
                                    cacheCsdBuffer(outputBuffer, bufferInfo)
                                    enqueuePacket(PKT_VIDEO_CONFIG, videoConfigFlags(), outputBuffer, bufferInfo.offset, bufferInfo.size, bufferInfo.presentationTimeUs, isVideo = true, isKey = true)
                                } else if (isConnected.get() && !isPaused && bufferInfo.size > 0) {
                                    val ageMs = queueAgeMs
                                    checkAbrCongestion(ageMs)
                                    checkLatencyDrop(ageMs)

                                    val flags: Byte = videoFrameFlags(isKeyFrame)
                                    enqueuePacket(PKT_VIDEO_FRAME, flags, outputBuffer, bufferInfo.offset, bufferInfo.size, bufferInfo.presentationTimeUs, isVideo = true, isKey = isKeyFrame)
                                }
                            }
                            codec.releaseOutputBuffer(outputBufferIndex, false)
                            if (!isRunning.get() || isReinitInProgress) break
                            outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, 0L)
                        }
                    }
                } catch (e: Exception) {
                    if (isRunning.get() && !isReinitInProgress) {
                        Log.w(TAG, "MediaCodec output loop warning: ${e.message}")
                    }
                }
            }
        }
    }

    private fun cacheCsdBuffer(buffer: ByteBuffer, bufferInfo: MediaCodec.BufferInfo) {
        val size = bufferInfo.size
        if (size <= 0) return
        val csd = ByteArray(size)
        val originalPos = buffer.position()
        buffer.get(csd, 0, size)
        buffer.position(originalPos)
        synchronized(this) {
            cachedCsdBuffer = csd
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return

        disconnectClient()
        packetPool.clear()

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        serverExecutor.shutdownNow()
        codecExecutor.shutdownNow()
        networkExecutor.shutdownNow()
        try {
            codecExecutor.awaitTermination(300, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        // ОБЯЗАТЕЛЬНО освобождаем inputSurface и MediaCodec под codecLock, чтобы исключить гонку с codecLoop/reinit!
        synchronized(codecLock) {
            try {
                inputSurface?.release()
            } catch (_: Exception) {}
            inputSurface = null

            try {
                mediaCodec?.stop()
            } catch (_: Exception) {}
            try {
                mediaCodec?.release()
            } catch (_: Exception) {}
            mediaCodec = null
        }

        Log.i(TAG, "RawH265Streamer остановлен, inputSurface и MediaCodec полностью освобождены")
    }
}
