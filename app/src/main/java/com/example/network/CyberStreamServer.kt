package com.example.network

import android.util.Log
import com.example.model.CyberFilter
import com.example.model.StreamResolution
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class CyberStreamServer(
    private val port: Int = 8080,
    private val onRemoteControlAction: (action: String, value: String) -> Unit,
    private val onSpeakerPcmReceived: (ByteArray, Int, Int) -> Unit,
    private val onAudioFeedConnected: ((OutputStream) -> Unit)? = null,
    private val onAudioFeedDisconnected: ((OutputStream) -> Unit)? = null,
    private val telemetryProvider: (() -> JSONObject?)? = null,
    private val onClientConnected: ((String, String?) -> Unit)? = null
) {
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private val isRunning = AtomicBoolean(false)

    private val connectedClientsCount = AtomicInteger(0)
    private val totalBytesSent = AtomicLong(0)
    private val activeMjpegChannels = ConcurrentHashMap<OutputStream, Channel<ByteArray>>()
    private val activeWsChannels = ConcurrentHashMap<OutputStream, Channel<ByteArray>>()
    private val activeAudioStreams = CopyOnWriteArrayList<OutputStream>()
    private val activeClientSockets = CopyOnWriteArrayList<Socket>()

    // Track unique connected PC host IPs across all media & telemetry channels
    private val activeMjpegClientIps = ConcurrentHashMap<OutputStream, String>()
    private val activeWsClientIps = ConcurrentHashMap<OutputStream, String>()
    private val activeAudioClientIps = ConcurrentHashMap<OutputStream, String>()
    private val activeSpeakerClientIps = ConcurrentHashMap<OutputStream, String>()
    private val telemetryClients = ConcurrentHashMap<String, Long>()
    private val isSpeakerFeedActive = AtomicBoolean(false)
    private val currentSpeakerSocket = AtomicReference<Socket?>(null)
    private val activeSpeakerEpoch = AtomicLong(0)
    private val lastTelemetryRequestTime = AtomicLong(0)

    private val _connectedClientsFlow = MutableStateFlow(0)
    val connectedClientsFlow: StateFlow<Int> = _connectedClientsFlow

    private val _bitrateKbpsFlow = MutableStateFlow(0)
    val bitrateKbpsFlow: StateFlow<Int> = _bitrateKbpsFlow

    @Volatile
    private var latestJpegFrame: ByteArray? = null

    private var bytesInLastSecond = AtomicLong(0)
    private var lastBitrateCalcTime = System.currentTimeMillis()

    fun updateFrame(jpegBytes: ByteArray) {
        if (!isRunning.get() || jpegBytes.isEmpty()) return
        latestJpegFrame = jpegBytes

        // Broadcast non-blocking to all active MJPEG stream clients (drops old frames on overflow)
        if (activeMjpegChannels.isNotEmpty()) {
            for ((_, channel) in activeMjpegChannels) {
                channel.trySend(jpegBytes)
            }
        }

        // Broadcast non-blocking to all active ultra-low latency WebSocket clients
        if (activeWsChannels.isNotEmpty()) {
            for ((_, channel) in activeWsChannels) {
                channel.trySend(jpegBytes)
            }
        }

        // Periodic bitrate update
        val now = System.currentTimeMillis()
        if (now - lastBitrateCalcTime >= 1000) {
            val bytes = bytesInLastSecond.getAndSet(0)
            val kbps = ((bytes * 8) / 1024).toInt()
            _bitrateKbpsFlow.value = kbps
            lastBitrateCalcTime = now
        }
    }

    fun start(scope: CoroutineScope) {
        if (isRunning.get()) return

        serverJob = scope.launch(Dispatchers.IO) {
            try {
                serverSocket = ServerSocket(port).apply {
                    reuseAddress = true
                }
                isRunning.set(true)
                Log.d("CyberStreamServer", "DASMO CYBER CAPTURE Server active on port $port")

                while (isActive && isRunning.get()) {
                    try {
                        val clientSocket = serverSocket?.accept() ?: break
                        launch(Dispatchers.IO) {
                            handleClient(clientSocket)
                        }
                    } catch (e: Exception) {
                        if (!isRunning.get()) break
                        Log.w("CyberStreamServer", "Accept error", e)
                    }
                }
            } catch (e: Exception) {
                Log.e("CyberStreamServer", "Server socket failed", e)
            } finally {
                stop()
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        withContext(Dispatchers.IO) {
            activeClientSockets.add(socket)
            try {
                socket.tcpNoDelay = true
                socket.sendBufferSize = 131072   // 128KB — prevents multi-frame kernel TCP bloat while sustaining 60fps
                socket.receiveBufferSize = 32768
                socket.soTimeout = 15000
                socket.setPerformancePreferences(0, 2, 1)
                try { socket.trafficClass = 0x10 } catch (_: Exception) {}
                socket.setSoLinger(false, 0)     // Instant socket close — avoids TIME_WAIT latency on disconnect
                val inputStream = socket.getInputStream()
                val outputStream = socket.getOutputStream()

                val headerLines = readHttpHeaderLines(inputStream)
                if (headerLines.isEmpty()) return@withContext

                val requestLine = headerLines[0]
                val parts = requestLine.split(" ")
                if (parts.size < 2) return@withContext

                val method = parts[0]
                val uri = parts[1]

                // Read headers
                val headers = mutableMapOf<String, String>()
                for (i in 1 until headerLines.size) {
                    val headerParts = headerLines[i].split(":", limit = 2)
                    if (headerParts.size == 2) {
                        headers[headerParts[0].trim().lowercase()] = headerParts[1].trim()
                    }
                }

                val normalizedIp = normalizeRemoteIp(socket.inetAddress?.hostAddress)
                val queryPcName = extractQueryParam(uri, "pc_name")?.takeIf { it.isNotBlank() }
                val headerPcName = headers["x-dasmo-host"]?.trim()?.takeIf { it.isNotBlank() }
                val resolvedPcName = headerPcName ?: queryPcName
                if (normalizedIp != null) {
                    onClientConnected?.invoke(normalizedIp, resolvedPcName)
                }

                // Handle CORS preflight
                if (method.equals("OPTIONS", ignoreCase = true)) {
                    val optionsResp = (
                        "HTTP/1.1 204 No Content\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: Content-Type, Authorization\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray()
                    outputStream.write(optionsResp)
                    outputStream.flush()
                    socket.close()
                    return@withContext
                }

                val hostHeader = headers["host"]?.split(":")?.get(0)
                val resolvedHostIp = if (!hostHeader.isNullOrEmpty() && hostHeader != "0.0.0.0" && hostHeader != "localhost") {
                    hostHeader
                } else {
                    socket.localAddress.hostAddress?.takeIf { it != "0.0.0.0" } ?: "127.0.0.1"
                }

                // 1. Check for WebSocket Upgrade (Tri-Channel Dedicated Zero-Queue Engine)
                val isWsUpgrade = headers["upgrade"]?.equals("websocket", ignoreCase = true) == true ||
                        headers["connection"]?.contains("upgrade", ignoreCase = true) == true ||
                        uri.startsWith("/ws/")

                val secKey = headers["sec-websocket-key"]
                if (isWsUpgrade && !secKey.isNullOrEmpty()) {
                    val magic = secKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
                    val sha1 = java.security.MessageDigest.getInstance("SHA-1").digest(magic.toByteArray(Charsets.UTF_8))
                    val acceptKey = android.util.Base64.encodeToString(sha1, android.util.Base64.NO_WRAP)

                    val wsHandshake = (
                        "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $acceptKey\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8)
                    outputStream.write(wsHandshake)
                    outputStream.flush()

                    socket.soTimeout = 0

                    when {
                        // Channel A: Video WebSocket (60 FPS Binary JPEG frames)
                        uri.startsWith("/ws/video") || uri.startsWith("/ws/stream") -> {
                            try { socket.trafficClass = 0x80 } catch (_: Exception) {} // Wi-Fi WMM AC_VI Video priority
                            val wsChannel = Channel<ByteArray>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                            activeWsChannels[outputStream] = wsChannel
                            if (normalizedIp != null) activeWsClientIps[outputStream] = normalizedIp
                            updateClientCount()
                            latestJpegFrame?.let { wsChannel.trySend(it) }

                            try {
                                while (socket.isConnected && !socket.isClosed && isRunning.get()) {
                                    val frame = wsChannel.receiveCatching().getOrNull() ?: break
                                    if (frame.isEmpty()) {
                                        try {
                                            sendWsTextFrame(outputStream, """{"event":"stream_stopped"}""")
                                        } catch (_: Exception) {}
                                        break
                                    }
                                    sendWsBinaryFrame(outputStream, frame)
                                    val bytes = frame.size.toLong()
                                    totalBytesSent.addAndGet(bytes)
                                    bytesInLastSecond.addAndGet(bytes)
                                }
                            } catch (_: Exception) {
                            } finally {
                                activeWsChannels.remove(outputStream)
                                activeWsClientIps.remove(outputStream)
                                wsChannel.close()
                                updateClientCount()
                                try { socket.close() } catch (_: Exception) {}
                            }
                        }

                        // Channel B: Phone Mic WebSocket (Phone Mic -> PC Virtual Mic)
                        uri.startsWith("/ws/mic") || uri.startsWith("/ws/audio") -> {
                            socket.soTimeout = 0 // Prevent 15s idle read timeout disconnecting active mic streams
                            socket.sendBufferSize = 32768
                            try { socket.trafficClass = 0xB8 } catch (_: Exception) {} // Wi-Fi WMM AC_VO Voice priority
                            val wsOut = QueuedAudioOutputStream(WebSocketBinaryOutputStream(outputStream))
                            activeAudioStreams.add(wsOut)
                            if (normalizedIp != null) activeAudioClientIps[wsOut] = normalizedIp
                            updateClientCount()
                            onAudioFeedConnected?.invoke(wsOut)

                            try {
                                val dummy = ByteArray(256)
                                while (socket.isConnected && !socket.isClosed && isRunning.get()) {
                                    val r = inputStream.read(dummy)
                                    if (r == -1) break
                                }
                            } catch (_: Exception) {
                            } finally {
                                activeAudioStreams.remove(wsOut)
                                activeAudioClientIps.remove(wsOut)
                                wsOut.close()
                                updateClientCount()
                                onAudioFeedDisconnected?.invoke(wsOut)
                                try { socket.close() } catch (_: Exception) {}
                            }
                        }

                        // Channel C: Speaker WebSocket (PC Audio -> Phone Loudspeaker)
                        uri.startsWith("/ws/speaker") -> {
                            socket.soTimeout = 0 // Prevent 15s silent gap timeout dropping PC -> Phone speaker stream
                            socket.tcpNoDelay = true
                            socket.receiveBufferSize = 32768
                            try { socket.trafficClass = 0xB8 } catch (_: Exception) {}
                            val reqChannels = extractQueryParam(uri, "channels")?.toIntOrNull() ?: 2
                            val sessionEpoch = activeSpeakerEpoch.incrementAndGet()
                            val prevSpeakerSock = currentSpeakerSocket.getAndSet(socket)
                            if (prevSpeakerSock != null && prevSpeakerSock !== socket) {
                                try { prevSpeakerSock.close() } catch (_: Exception) {}
                            }
                            if (normalizedIp != null) activeSpeakerClientIps[outputStream] = normalizedIp
                            isSpeakerFeedActive.set(activeSpeakerClientIps.isNotEmpty())
                            updateClientCount()
                            Log.i("CyberStreamServer", "[WS SPEAKER] PC speaker stream connected (${reqChannels}ch, epoch=$sessionEpoch) from ${normalizedIp ?: socket.inetAddress?.hostAddress}")

                            try {
                                while (socket.isConnected && !socket.isClosed && isRunning.get() && activeSpeakerEpoch.get() == sessionEpoch) {
                                    val pcmPayload = readWsFrame(inputStream) ?: break
                                    if (pcmPayload.isNotEmpty() && activeSpeakerEpoch.get() == sessionEpoch) {
                                        if (reqChannels == 1) {
                                            val stereo = convertMonoToStereoPcm(pcmPayload, pcmPayload.size)
                                            onSpeakerPcmReceived(stereo, 0, stereo.size)
                                        } else {
                                            onSpeakerPcmReceived(pcmPayload, 0, pcmPayload.size)
                                        }
                                    }
                                }
                            } catch (_: Exception) {
                            } finally {
                                currentSpeakerSocket.compareAndSet(socket, null)
                                activeSpeakerClientIps.remove(outputStream)
                                isSpeakerFeedActive.set(activeSpeakerClientIps.isNotEmpty())
                                updateClientCount()
                                try { socket.close() } catch (_: Exception) {}
                            }
                        }

                        else -> {
                            // Default fallback: Video WebSocket
                            val wsChannel = Channel<ByteArray>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                            activeWsChannels[outputStream] = wsChannel
                            if (normalizedIp != null) activeWsClientIps[outputStream] = normalizedIp
                            updateClientCount()
                            latestJpegFrame?.let { wsChannel.trySend(it) }

                            try {
                                while (socket.isConnected && !socket.isClosed && isRunning.get()) {
                                    val frame = wsChannel.receiveCatching().getOrNull() ?: break
                                    if (frame.isEmpty()) {
                                        try {
                                            sendWsTextFrame(outputStream, """{"event":"stream_stopped"}""")
                                        } catch (_: Exception) {}
                                        break
                                    }
                                    sendWsBinaryFrame(outputStream, frame)
                                }
                            } finally {
                                activeWsChannels.remove(outputStream)
                                activeWsClientIps.remove(outputStream)
                                wsChannel.close()
                                updateClientCount()
                                try { socket.close() } catch (_: Exception) {}
                            }
                        }
                    }
                    return@withContext
                }

                when {
                    // MJPEG Video Stream (Ultra-Low Latency Conflated Stream)
                    uri.startsWith("/video_feed") || uri.startsWith("/mjpeg") || uri.startsWith("/live.mjpg") -> {
                        socket.soTimeout = 0 // Infinite timeout for video stream
                        val responseHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                            "Connection: close\r\n" +
                            "Server: DASMO-CYBER-CAPTURE/1.0\r\n" +
                            "Cache-Control: no-cache, no-store, must-revalidate, pre-check=0, post-check=0, max-age=0\r\n" +
                            "Pragma: no-cache\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Content-Type: multipart/x-mixed-replace; boundary=--cyberframe\r\n\r\n"
                        ).toByteArray()

                        outputStream.write(responseHeader)
                        outputStream.flush()

                        val channel = Channel<ByteArray>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                        activeMjpegChannels[outputStream] = channel
                        if (normalizedIp != null) activeMjpegClientIps[outputStream] = normalizedIp
                        updateClientCount()

                        try {
                            while (socket.isConnected && !socket.isClosed && isRunning.get()) {
                                val frame = channel.receiveCatching().getOrNull() ?: break
                                val header = "--cyberframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n".toByteArray()
                                val footer = "\r\n".toByteArray()

                                outputStream.write(header)
                                outputStream.write(frame)
                                outputStream.write(footer)
                                outputStream.flush()

                                val bytes = header.size + frame.size + footer.size
                                totalBytesSent.addAndGet(bytes.toLong())
                                bytesInLastSecond.addAndGet(bytes.toLong())
                            }
                        } catch (_: Exception) {
                        } finally {
                            activeMjpegChannels.remove(outputStream)
                            activeMjpegClientIps.remove(outputStream)
                            channel.close()
                            updateClientCount()
                            try { socket.close() } catch (_: Exception) {}
                        }
                        return@withContext
                    }

                    // Single Frame Snapshot
                    uri.startsWith("/snapshot.jpg") -> {
                        val frame = latestJpegFrame
                        if (frame != null) {
                            val response = (
                                "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: image/jpeg\r\n" +
                                "Content-Length: ${frame.size}\r\n" +
                                "Access-Control-Allow-Origin: *\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray()
                            outputStream.write(response)
                            outputStream.write(frame)
                            outputStream.flush()
                        } else {
                            val notFound = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n".toByteArray()
                            outputStream.write(notFound)
                        }
                        socket.close()
                    }

                    // Control API (REST)
                    uri.startsWith("/api/control") -> {
                        val queryIndex = uri.indexOf("?")
                        if (queryIndex != -1) {
                            val query = uri.substring(queryIndex + 1)
                            val params = query.split("&").associate {
                                val p = it.split("=")
                                val k = if (p.isNotEmpty()) try { java.net.URLDecoder.decode(p[0], "UTF-8") } catch (_: Exception) { p[0] } else ""
                                val v = if (p.size == 2) try { java.net.URLDecoder.decode(p[1], "UTF-8") } catch (_: Exception) { p[1] } else ""
                                k to v
                            }
                            val action = params["action"] ?: ""
                            val value = params["value"] ?: ""
                            onRemoteControlAction(action, value)
                        }

                        val jsonResp = JSONObject().apply {
                            put("status", "ok")
                            put("timestamp", System.currentTimeMillis())
                        }.toString()

                        val jsonBytes = jsonResp.toByteArray(Charsets.UTF_8)
                        val responseHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json; charset=utf-8\r\n" +
                            "Content-Length: ${jsonBytes.size}\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                        outputStream.write(responseHeader)
                        outputStream.write(jsonBytes)
                        outputStream.flush()
                        socket.close()
                    }

                    // Status JSON (Real Live Hardware Telemetry)
                    uri.startsWith("/status.json") -> {
                        lastTelemetryRequestTime.set(System.currentTimeMillis())
                        if (normalizedIp != null) {
                            telemetryClients[normalizedIp] = System.currentTimeMillis()
                        }
                        updateClientCount()

                        val activeChannelsTotal = activeMjpegChannels.size + activeWsChannels.size + activeAudioStreams.size + activeSpeakerClientIps.size
                        val json = (telemetryProvider?.invoke() ?: JSONObject()).apply {
                            put("app", "DASMO CYBER CAPTURE")
                            put("version", "1.7.7")
                            put("clients", connectedClientsCount.get())
                            put("active_channels", activeChannelsTotal)
                            put("bitrate_kbps", _bitrateKbpsFlow.value)
                            put("total_bytes", totalBytesSent.get())
                            put("active_mjpeg_streams", activeMjpegChannels.size)
                            put("active_ws_streams", activeWsChannels.size)
                            put("websocket_url", "ws://$resolvedHostIp:$port/ws/video")
                            put("websocket_video_url", "ws://$resolvedHostIp:$port/ws/video")
                            put("websocket_mic_url", "ws://$resolvedHostIp:$port/ws/mic")
                            put("websocket_speaker_url", "ws://$resolvedHostIp:$port/ws/speaker")
                            put("client_ip", normalizedIp ?: "")
                        }.toString()

                        val jsonBytes = json.toByteArray(Charsets.UTF_8)
                        val responseHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json; charset=utf-8\r\n" +
                            "Content-Length: ${jsonBytes.size}\r\n" +
                            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                        outputStream.write(responseHeader)
                        outputStream.write(jsonBytes)
                        outputStream.flush()
                        socket.close()
                    }

                    // Phone Microphone Audio Stream (Phone to PC)
                    uri.startsWith("/audio_feed") || uri.startsWith("/mic_feed.wav") || uri.startsWith("/mic.pcm") || uri.startsWith("/audio_stream") -> {
                        socket.soTimeout = 0
                        socket.sendBufferSize = 32768
                        try { socket.trafficClass = 0xB8 } catch (_: Exception) {}
                        val responseHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                            "Connection: close\r\n" +
                            "Server: DASMO-CYBER-CAPTURE/1.0\r\n" +
                            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                            "Pragma: no-cache\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Content-Type: audio/x-raw; rate=48000; channels=1; format=s16le\r\n\r\n"
                        ).toByteArray()

                        outputStream.write(responseHeader)
                        outputStream.flush()

                        val queuedAudioOut = QueuedAudioOutputStream(outputStream)
                        activeAudioStreams.add(queuedAudioOut)
                        if (normalizedIp != null) activeAudioClientIps[queuedAudioOut] = normalizedIp
                        updateClientCount()
                        onAudioFeedConnected?.invoke(queuedAudioOut)

                        try {
                            val dummy = ByteArray(256)
                            while (isRunning.get()) {
                                val read = inputStream.read(dummy)
                                if (read == -1) break
                            }
                        } catch (_: Exception) {
                        } finally {
                            activeAudioStreams.remove(queuedAudioOut)
                            activeAudioClientIps.remove(queuedAudioOut)
                            queuedAudioOut.close()
                            updateClientCount()
                            onAudioFeedDisconnected?.invoke(queuedAudioOut)
                            try { socket.close() } catch (_: Exception) {}
                        }
                        return@withContext
                    }

                    // Speaker audio stream receiver (PC plays audio to phone speaker)
                    uri.startsWith("/speaker_feed") && method.equals("POST", ignoreCase = true) -> {
                        socket.soTimeout = 0
                        val contentType = headers["content-type"] ?: ""
                        val hdrChannels = Regex("channels=(\\d+)").find(contentType)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        val reqChannels = extractQueryParam(uri, "channels")?.toIntOrNull() ?: hdrChannels ?: 2
                        val sessionEpoch = activeSpeakerEpoch.incrementAndGet()
                        val prevSpeakerSock = currentSpeakerSocket.getAndSet(socket)
                        if (prevSpeakerSock != null && prevSpeakerSock !== socket) {
                            try { prevSpeakerSock.close() } catch (_: Exception) {}
                        }

                        val respHeader = "HTTP/1.1 200 OK\r\nServer: DASMO-CYBER-CAPTURE/1.0\r\nAccess-Control-Allow-Origin: *\r\nConnection: keep-alive\r\n\r\n".toByteArray()
                        outputStream.write(respHeader)
                        outputStream.flush()

                        if (normalizedIp != null) activeSpeakerClientIps[outputStream] = normalizedIp
                        isSpeakerFeedActive.set(activeSpeakerClientIps.isNotEmpty())
                        updateClientCount()
                        Log.i("CyberStreamServer", "[SPEAKER] PC audio stream connected (${reqChannels}ch, epoch=$sessionEpoch) from ${normalizedIp ?: socket.inetAddress?.hostAddress}")

                        val buffer = ByteArray(4096)
                        val frameStep = if (reqChannels == 1) 2 else 4
                        var leftoverCount = 0
                        val leftoverBytes = ByteArray(4)
                        try {
                            while (socket.isConnected && !socket.isClosed && isRunning.get() && activeSpeakerEpoch.get() == sessionEpoch) {
                                val read = inputStream.read(buffer)
                                if (read <= 0) break

                                val totalBytes = leftoverCount + read
                                val alignedLen = (totalBytes / frameStep) * frameStep
                                val newLeftover = totalBytes - alignedLen

                                if (alignedLen > 0) {
                                    val aligned = ByteArray(alignedLen)
                                    var dst = 0
                                    if (leftoverCount > 0) {
                                        System.arraycopy(leftoverBytes, 0, aligned, 0, leftoverCount)
                                        dst = leftoverCount
                                    }
                                    val copyIn = alignedLen - dst
                                    System.arraycopy(buffer, 0, aligned, dst, copyIn)
                                    if (newLeftover > 0) {
                                        System.arraycopy(buffer, copyIn, leftoverBytes, 0, newLeftover)
                                    }
                                    leftoverCount = newLeftover

                                    if (activeSpeakerEpoch.get() == sessionEpoch) {
                                        if (reqChannels == 1) {
                                            val stereo = convertMonoToStereoPcm(aligned, aligned.size)
                                            onSpeakerPcmReceived(stereo, 0, stereo.size)
                                        } else {
                                            onSpeakerPcmReceived(aligned, 0, aligned.size)
                                        }
                                    }
                                } else {
                                    System.arraycopy(buffer, 0, leftoverBytes, leftoverCount, read)
                                    leftoverCount = totalBytes
                                }
                            }
                        } catch (e: Exception) {
                            Log.w("CyberStreamServer", "[SPEAKER] Audio stream error: ${e.message}")
                        } finally {
                            currentSpeakerSocket.compareAndSet(socket, null)
                            activeSpeakerClientIps.remove(outputStream)
                            isSpeakerFeedActive.set(activeSpeakerClientIps.isNotEmpty())
                            updateClientCount()
                            Log.i("CyberStreamServer", "[SPEAKER] PC audio stream disconnected")
                        }
                    }

                    // Download 1-Click Desktop Virtual Camera & Mic Driver (Named "DASMO CYBER CAPTURE")
                    uri.startsWith("/download/dasmo_virtualcam.py") -> {
                        val scriptBytes = getDasmoPythonBridgeScript(resolvedHostIp).toByteArray(Charsets.UTF_8)
                        val responseHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/x-python\r\n" +
                            "Content-Disposition: attachment; filename=\"dasmo_virtualcam.py\"\r\n" +
                            "Content-Length: ${scriptBytes.size}\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                        outputStream.write(responseHeader)
                        outputStream.write(scriptBytes)
                        outputStream.flush()
                        socket.close()
                    }

                    uri.startsWith("/download/dasmo_install.bat") -> {
                        val batBytes = getDasmoBatchScript(resolvedHostIp).toByteArray(Charsets.UTF_8)
                        val responseHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/x-bat\r\n" +
                            "Content-Disposition: attachment; filename=\"install_dasmo_camera.bat\"\r\n" +
                            "Content-Length: ${batBytes.size}\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                        outputStream.write(responseHeader)
                        outputStream.write(batBytes)
                        outputStream.flush()
                        socket.close()
                    }

                    // Cyber Web Portal & Companion Hub
                    else -> {
                        val htmlBytes = getCyberPortalHtml().toByteArray(Charsets.UTF_8)
                        val responseHeader = (
                            "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html; charset=UTF-8\r\n" +
                            "Content-Length: ${htmlBytes.size}\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                        outputStream.write(responseHeader)
                        outputStream.write(htmlBytes)
                        outputStream.flush()
                        socket.close()
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    val out = socket.getOutputStream()
                    if (!activeMjpegChannels.containsKey(out) && !activeWsChannels.containsKey(out)) {
                        socket.close()
                    }
                } catch (_: Exception) {}
                activeClientSockets.remove(socket)
            }
        }
    }

    private fun readHttpHeaderLines(inputStream: java.io.InputStream): List<String> {
        val lines = mutableListOf<String>()
        val curLine = StringBuilder()
        while (true) {
            val b = inputStream.read()
            if (b == -1) break
            val c = b.toChar()
            if (c == '\n') {
                val line = curLine.toString().trimEnd('\r')
                if (line.isEmpty()) {
                    break
                }
                lines.add(line)
                curLine.setLength(0)
            } else {
                curLine.append(c)
            }
            if (lines.size > 100 || curLine.length > 4096) break
        }
        return lines
    }

    private fun normalizeRemoteIp(rawIp: String?): String? {
        if (rawIp.isNullOrBlank()) return null
        var clean = rawIp.trim()
        if (clean.startsWith("::ffff:", ignoreCase = true)) {
            clean = clean.substring(7)
        }
        val zoneIdx = clean.indexOf('%')
        if (zoneIdx > 0) clean = clean.substring(0, zoneIdx)
        if (clean == "127.0.0.1" || clean == "::1" || clean == "0.0.0.0" || clean == "0:0:0:0:0:0:0:1") {
            return null
        }
        return clean
    }

    private fun extractQueryParam(uri: String, key: String): String? {
        val qIdx = uri.indexOf('?')
        if (qIdx == -1 || qIdx >= uri.length - 1) return null
        val query = uri.substring(qIdx + 1)
        for (pair in query.split("&")) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx > 0) {
                val k = try { java.net.URLDecoder.decode(pair.substring(0, eqIdx), "UTF-8") } catch (_: Exception) { pair.substring(0, eqIdx) }
                if (k == key) {
                    return try { java.net.URLDecoder.decode(pair.substring(eqIdx + 1), "UTF-8") } catch (_: Exception) { pair.substring(eqIdx + 1) }
                }
            }
        }
        return null
    }

    private fun updateClientCount() {
        val now = System.currentTimeMillis()
        val uniqueIps = HashSet<String>()

        activeMjpegClientIps.values.forEach { if (it.isNotBlank()) uniqueIps.add(it) }
        activeWsClientIps.values.forEach { if (it.isNotBlank()) uniqueIps.add(it) }
        activeAudioClientIps.values.forEach { if (it.isNotBlank()) uniqueIps.add(it) }
        activeSpeakerClientIps.values.forEach { if (it.isNotBlank()) uniqueIps.add(it) }

        val expired = telemetryClients.entries.filter { (now - it.value) > 5000 }.map { it.key }
        expired.forEach { telemetryClients.remove(it) }
        uniqueIps.addAll(telemetryClients.keys)

        val count = uniqueIps.size
        connectedClientsCount.set(count)
        _connectedClientsFlow.value = count
    }

    private fun sendWsFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val finOpcode = (0x80 or (opcode and 0x0F)).toByte()
        val len = payload.size
        val header = when {
            len < 126 -> byteArrayOf(finOpcode, len.toByte())
            len <= 65535 -> byteArrayOf(
                finOpcode,
                126.toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> byteArrayOf(
                finOpcode,
                127.toByte(),
                0, 0, 0, 0,
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
        }
        out.write(header)
        out.write(payload)
        out.flush()
    }

    private fun sendWsBinaryFrame(out: OutputStream, frame: ByteArray) {
        sendWsFrame(out, 0x02, frame)
    }

    private fun sendWsTextFrame(out: OutputStream, text: String) {
        sendWsFrame(out, 0x01, text.toByteArray(Charsets.UTF_8))
    }

    private inner class WebSocketBinaryOutputStream(private val rawOut: OutputStream) : OutputStream() {
        private val writeLock = Any()
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            val chunk = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
            synchronized(writeLock) {
                sendWsBinaryFrame(rawOut, chunk)
            }
        }
        override fun flush() {
            synchronized(writeLock) {
                try { rawOut.flush() } catch (_: Exception) {}
            }
        }
        override fun close() {
            synchronized(writeLock) {
                try { rawOut.close() } catch (_: Exception) {}
            }
        }
    }

    private fun convertMonoToStereoPcm(mono: ByteArray, length: Int): ByteArray {
        val samples = length / 2
        val stereo = ByteArray(samples * 4)
        for (i in 0 until samples) {
            val b0 = mono[i * 2]
            val b1 = mono[i * 2 + 1]
            val outIdx = i * 4
            stereo[outIdx] = b0
            stereo[outIdx + 1] = b1
            stereo[outIdx + 2] = b0
            stereo[outIdx + 3] = b1
        }
        return stereo
    }

    /** Per-client non-blocking audio writer so one slow TCP socket never stalls mic broadcast or drops packets for other clients. */
    private inner class QueuedAudioOutputStream(
        private val delegate: OutputStream,
        capacity: Int = 32
    ) : OutputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>(capacity)
        private val open = AtomicBoolean(true)
        private val writerThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                while (open.get() && isRunning.get()) {
                    val chunk = try {
                        queue.poll(100, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: continue
                    delegate.write(chunk)
                    delegate.flush()
                }
            } catch (_: Exception) {
            } finally {
                open.set(false)
                queue.clear()
                try { delegate.close() } catch (_: Exception) {}
            }
        }, "CyberAudioClientTx").apply {
            isDaemon = true
            start()
        }

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (!open.get()) throw java.io.IOException("Audio stream closed")
            val copy = b.copyOfRange(off, off + len)
            while (queue.remainingCapacity() == 0) {
                queue.poll()
            }
            queue.offer(copy)
        }

        override fun flush() {
            if (!open.get()) throw java.io.IOException("Audio stream closed")
        }

        override fun close() {
            if (open.compareAndSet(true, false)) {
                queue.clear()
                writerThread.interrupt()
                try { delegate.close() } catch (_: Exception) {}
            }
        }
    }

    private fun readWsFrame(input: InputStream): ByteArray? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null

        val opcode = b0 and 0x0F
        if (opcode == 8) return null // WS Close frame

        val isMasked = (b1 and 0x80) != 0
        var payloadLen = (b1 and 0x7F).toLong()

        if (payloadLen == 126L) {
            val b2 = input.read()
            val b3 = input.read()
            if (b2 == -1 || b3 == -1) return null
            payloadLen = ((b2 and 0xFF) shl 8 or (b3 and 0xFF)).toLong()
        } else if (payloadLen == 127L) {
            var len = 0L
            for (i in 0 until 8) {
                val b = input.read()
                if (b == -1) return null
                len = (len shl 8) or (b and 0xFF).toLong()
            }
            payloadLen = len
        }

        val maskKey = ByteArray(4)
        if (isMasked) {
            var readMask = 0
            while (readMask < 4) {
                val r = input.read(maskKey, readMask, 4 - readMask)
                if (r == -1) return null
                readMask += r
            }
        }

        val payload = ByteArray(payloadLen.toInt())
        var totalRead = 0
        while (totalRead < payload.size) {
            val r = input.read(payload, totalRead, payload.size - totalRead)
            if (r == -1) return null
            totalRead += r
        }

        if (isMasked) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }

        // Return audio bytes for Binary frames (opcode 2)
        // Return empty array for Ping (9), Pong (10), or Text (1) to keep connection alive
        return when (opcode) {
            2 -> payload
            8 -> null // WS Close frame
            else -> ByteArray(0)
        }
    }

    fun notifyStreamStoppedAndStop() {
        if (activeWsChannels.isEmpty()) {
            stop()
            return
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        activeWsChannels.values.forEach { ch ->
            try { ch.trySend(ByteArray(0)) } catch (_: Exception) {}
        }

        Thread({
            try { Thread.sleep(45) } catch (_: InterruptedException) {}
            stop()
        }, "CyberStreamStop").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        isRunning.set(false)
        latestJpegFrame = null
        _bitrateKbpsFlow.value = 0
        bytesInLastSecond.set(0)
        isSpeakerFeedActive.set(false)
        activeSpeakerEpoch.incrementAndGet()
        currentSpeakerSocket.getAndSet(null)?.let {
            try { it.close() } catch (_: Exception) {}
        }

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        activeMjpegChannels.forEach { (stream, channel) ->
            try { channel.close() } catch (_: Exception) {}
            try { stream.close() } catch (_: Exception) {}
        }
        activeMjpegChannels.clear()
        activeMjpegClientIps.clear()

        activeWsChannels.forEach { (stream, channel) ->
            try { channel.close() } catch (_: Exception) {}
            try { stream.close() } catch (_: Exception) {}
        }
        activeWsChannels.clear()
        activeWsClientIps.clear()

        activeAudioStreams.forEach { stream ->
            try { stream.close() } catch (_: Exception) {}
        }
        activeAudioStreams.clear()
        activeAudioClientIps.clear()
        activeSpeakerClientIps.clear()
        telemetryClients.clear()

        activeClientSockets.forEach { sock ->
            try { sock.close() } catch (_: Exception) {}
        }
        activeClientSockets.clear()

        updateClientCount()
        serverJob?.cancel()
        serverJob = null
    }

    private fun getCyberPortalHtml(): String {
        return """
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>DASMO CYBER CAPTURE // PC COMPANION & CALL STATION</title>
    <link rel="preconnect" href="https://fonts.googleapis.com">
    <link href="https://fonts.googleapis.com/css2?family=JetBrains+Mono:wght@400;600;800&family=Orbitron:wght@700;900&family=Plus+Jakarta+Sans:wght@400;600;700&display=swap" rel="stylesheet">
    <style>
        :root {
            --cyan: #00e5ff;
            --blue: #1e88e5;
            --dark: #080c14;
            --surface: #0e1422;
            --card: #141c2e;
            --border: #263554;
            --text: #f0f6fc;
            --muted: #8b9bb4;
            --green: #00e676;
            --red: #ff3d71;
            --amber: #ffab00;
        }
        * { box-sizing: border-box; margin: 0; padding: 0; }
        body {
            background-color: var(--dark);
            color: var(--text);
            font-family: 'Plus Jakarta Sans', sans-serif;
            min-height: 100vh;
            display: flex;
            flex-direction: column;
            overflow-x: hidden;
        }
        header {
            background: linear-gradient(180deg, #0e1422 0%, rgba(14,20,34,0.9) 100%);
            border-bottom: 1px solid var(--border);
            padding: 16px 28px;
            display: flex;
            justify-content: space-between;
            align-items: center;
        }
        .brand { display: flex; align-items: center; gap: 14px; }
        .logo-box {
            width: 42px; height: 42px; border-radius: 10px;
            background: linear-gradient(135deg, var(--cyan) 0%, var(--blue) 100%);
            display: grid; place-items: center;
            font-family: 'Orbitron', monospace; font-weight: 900; color: #000; font-size: 20px;
            box-shadow: 0 0 16px rgba(0, 229, 255, 0.4);
        }
        .title {
            font-family: 'Orbitron', monospace; font-size: 20px; font-weight: 800;
            letter-spacing: 1px; color: var(--cyan); text-shadow: 0 0 10px rgba(0, 229, 255, 0.3);
        }
        .status-badge {
            background: rgba(0, 230, 118, 0.15); border: 1px solid var(--green);
            color: var(--green); padding: 6px 14px; border-radius: 20px;
            font-family: 'JetBrains Mono', monospace; font-size: 12px; font-weight: 600;
            display: flex; align-items: center; gap: 8px;
        }
        .pulse-dot {
            width: 8px; height: 8px; border-radius: 50%; background: var(--green);
            box-shadow: 0 0 8px var(--green); animation: pulse 1.5s infinite;
        }
        @keyframes pulse { 0% { opacity: 1; transform: scale(1); } 50% { opacity: 0.4; transform: scale(1.3); } 100% { opacity: 1; transform: scale(1); } }
        
        main {
            flex: 1; max-width: 1360px; margin: 0 auto; width: 100%;
            padding: 24px; display: grid; grid-template-columns: 1fr 380px; gap: 24px;
        }
        @media (max-width: 960px) { main { grid-template-columns: 1fr; } }

        .viewfinder-card {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 18px; padding: 20px; display: flex; flex-direction: column;
            gap: 18px; box-shadow: 0 8px 32px rgba(0,0,0,0.5);
        }
        .viewfinder-wrapper {
            position: relative; background: #000; border-radius: 14px;
            overflow: hidden; aspect-ratio: 16 / 9; border: 2px solid var(--border);
            box-shadow: inset 0 0 40px rgba(0, 229, 255, 0.08);
        }
        .video-stream { width: 100%; height: 100%; object-fit: contain; display: block; }
        .hud-overlay {
            position: absolute; inset: 0; pointer-events: none;
            display: flex; flex-direction: column; justify-content: space-between;
            padding: 14px; font-family: 'JetBrains Mono', monospace; font-size: 11px;
            color: var(--cyan); text-shadow: 0 0 4px #000;
        }
        .hud-top, .hud-bottom { display: flex; justify-content: space-between; }

        .call-station-bar {
            background: #0b101c; border: 1px solid var(--border); border-radius: 12px;
            padding: 14px; display: flex; flex-wrap: wrap; gap: 12px; align-items: center; justify-content: space-between;
        }
        .call-btn {
            flex: 1; min-width: 140px; padding: 12px 16px; border-radius: 10px;
            border: 1px solid var(--border); background: var(--card); color: var(--text);
            font-family: 'JetBrains Mono', monospace; font-weight: 700; font-size: 12px;
            cursor: pointer; display: flex; align-items: center; justify-content: center; gap: 8px;
            transition: all 0.2s;
        }
        .call-btn:hover { border-color: var(--cyan); background: rgba(0,229,255,0.12); color: var(--cyan); }
        .call-btn.btn-red { border-color: var(--red); color: var(--red); }
        .call-btn.btn-red:hover { background: rgba(255,61,113,0.15); }
        .call-btn.btn-active { background: var(--cyan); color: #000; font-weight: 800; }

        .controls-card {
            background: var(--surface); border: 1px solid var(--border);
            border-radius: 18px; padding: 22px; display: flex; flex-direction: column;
            gap: 18px; box-shadow: 0 8px 32px rgba(0,0,0,0.5);
        }
        .section-title {
            font-family: 'Orbitron', monospace; font-size: 13px; color: var(--cyan);
            letter-spacing: 0.8px; border-bottom: 1px solid var(--border); padding-bottom: 8px;
            display: flex; justify-content: space-between; align-items: center;
        }

        .btn-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
        button {
            background: var(--card); border: 1px solid var(--border); color: var(--text);
            padding: 11px; border-radius: 8px; font-family: 'JetBrains Mono', monospace;
            font-size: 11px; font-weight: 600; cursor: pointer; transition: all 0.2s ease;
            display: flex; align-items: center; justify-content: center; gap: 6px;
        }
        button:hover { border-color: var(--cyan); background: rgba(0, 229, 255, 0.1); color: var(--cyan); }

        .slider-group {
            display: flex; flex-direction: column; gap: 6px;
            font-family: 'JetBrains Mono', monospace; font-size: 11px; color: var(--muted);
        }
        input[type="range"] { accent-color: var(--cyan); width: 100%; }

        .guide-box {
            background: var(--card); border: 1px solid var(--border); border-radius: 12px;
            padding: 14px; font-size: 12px; line-height: 1.5; color: var(--muted);
            display: flex; flex-direction: column; gap: 10px;
        }
        .guide-step { display: flex; gap: 10px; align-items: flex-start; }
        .step-num {
            background: var(--cyan); color: #000; font-family: 'Orbitron', monospace;
            font-weight: 900; font-size: 10px; width: 18px; height: 18px; border-radius: 50%;
            display: grid; place-items: center; flex-shrink: 0; margin-top: 2px;
        }

        .url-box {
            background: #090d16; border: 1px dashed var(--cyan); border-radius: 8px;
            padding: 8px 12px; font-family: 'JetBrains Mono', monospace; font-size: 11px;
            color: var(--cyan); word-break: break-all; user-select: all;
        }

        footer {
            padding: 16px; text-align: center; font-family: 'JetBrains Mono', monospace;
            font-size: 11px; color: var(--muted); border-top: 1px solid var(--border);
        }
    </style>
</head>
<body>
    <header>
        <div class="brand">
            <div class="logo-box">DC</div>
            <div>
                <div class="title">DASMO CYBER CAPTURE</div>
                <div style="font-size: 11px; color: var(--muted); font-family: 'JetBrains Mono';">WHATSAPP DESKTOP & VIDEO CALL STATION · ZERO USB WIRELESS</div>
            </div>
        </div>
        <div class="status-badge">
            <div class="pulse-dot"></div>
            <span>CALL BRIDGE ACTIVE</span>
        </div>
    </header>

    <main>
        <div class="viewfinder-card">
            <!-- Viewfinder -->
            <div class="viewfinder-wrapper">
                <canvas class="video-stream" id="portalCanvas" style="display: none; width: 100%; height: 100%; object-fit: contain;"></canvas>
                <img class="video-stream" id="portalImg" src="/video_feed" alt="DASMO Cyber Live Stream" />
                <div class="hud-overlay">
                    <div class="hud-top">
                        <span>[CALL LINK: 100% AIR LINK]</span>
                        <span id="clockDisplay">00:00:00</span>
                    </div>
                    <div class="hud-bottom">
                        <span id="callStatusBadge">FEED: LIVE 60 FPS</span>
                        <span>LATENCY: &lt;20ms</span>
                    </div>
                </div>
            </div>

            <!-- Simultaneous In-Call Control Bar -->
            <div class="call-station-bar">
                <button class="call-btn" id="btnPauseVideo" onclick="togglePauseVideo()">
                    <span>⏸️</span> <span id="txtPauseVideo">Pause Video</span>
                </button>
                <button class="call-btn" id="btnMuteMic" onclick="toggleMuteMic()">
                    <span>🎤</span> <span id="txtMuteMic">Mute Mic</span>
                </button>
                <button class="call-btn" id="btnSpeaker" onclick="toggleSpeaker()">
                    <span>🔊</span> <span id="txtSpeaker">Speaker: ON</span>
                </button>
                <button class="call-btn" onclick="sendAction('flip')">
                    <span>🔄</span> <span>Flip Camera</span>
                </button>
            </div>

            <!-- Audio Web Relays (Listen on PC & Stream PC Mic to Phone) -->
            <div style="display: flex; gap: 12px; flex-wrap: wrap;">
                <button style="flex: 1;" onclick="toggleListenPhoneMic()">
                    🎙️ <span id="txtListenMic">Listen to Phone Mic on PC</span>
                </button>
                <button style="flex: 1;" onclick="toggleRelayPcAudio()">
                    🔊 <span id="txtRelayAudio">Relay PC Audio to Phone Speaker</span>
                </button>
                <button onclick="window.open('/snapshot.jpg', '_blank')">📸 Snapshot</button>
            </div>

            <!-- Streaming Endpoints & 1-Click Desktop Driver -->
            <div class="guide-box">
                <div style="font-family: 'Orbitron'; color: var(--cyan); font-weight: 700; font-size: 11px;">
                    NATIVE DESKTOP DRIVER: "DASMO CYBER CAPTURE"
                </div>
                <div style="font-size: 12px; color: var(--text);">
                    Want WhatsApp Desktop to show <b>"DASMO CYBER CAPTURE"</b> directly in its camera device menu instead of generic third-party names? Download the native 1-click driver bridge:
                </div>
                <div style="display: flex; gap: 10px; flex-wrap: wrap; margin-top: 4px;">
                    <a href="/download/dasmo_install.bat" download style="text-decoration: none; flex: 1;">
                        <button style="width: 100%; background: linear-gradient(135deg, rgba(0,229,255,0.2) 0%, rgba(41,121,255,0.2) 100%); border-color: var(--cyan); color: #fff;">
                            📥 Download Windows 1-Click Installer (.BAT)
                        </button>
                    </a>
                    <a href="/download/dasmo_virtualcam.py" download style="text-decoration: none; flex: 1;">
                        <button style="width: 100%; border-color: var(--cyan);">
                            🐍 Download Python Bridge (.PY)
                        </button>
                    </a>
                </div>
                <div style="margin-top: 6px;">Video Feed (MJPEG): <div class="url-box" id="streamUrl">http://${'$'}{window.location.host}/video_feed</div></div>
                <div>Audio Feed (PCM): <div class="url-box" id="audioUrl">http://${'$'}{window.location.host}/audio_feed</div></div>
            </div>
        </div>

        <div class="controls-card">
            <div class="section-title">
                <span>WHATSAPP DESKTOP SETUP</span>
                <span style="font-size: 10px; color: var(--green);">3-WAY SYNC</span>
            </div>

            <div class="guide-box">
                <div class="guide-step">
                    <div class="step-num">1</div>
                    <div>
                        <b style="color: var(--text);">Camera Input ("DASMO CYBER CAPTURE"):</b><br/>
                        Run the 1-click Windows installer above. Open WhatsApp Desktop &gt; <b>Settings &gt; Audio & Video &gt; Camera</b> and select <b>"DASMO CYBER CAPTURE"</b>!
                    </div>
                </div>
                <div class="guide-step">
                    <div class="step-num">2</div>
                    <div>
                        <b style="color: var(--text);">Microphone Input ("DASMO Phone Mic"):</b><br/>
                        Select <b>"DASMO Audio Bridge / Virtual Mic"</b> or click <i>"Listen to Phone Mic on PC"</i> to route crisp mobile mic audio directly into your WhatsApp call.
                    </div>
                </div>
                <div class="guide-step">
                    <div class="step-num">3</div>
                    <div>
                        <b style="color: var(--text);">Audio Output (Mobile Speaker):</b><br/>
                        Click <i>"Relay PC Audio to Phone Speaker"</i> above to hear the incoming call voices in real-time through your phone speaker or earpiece!
                    </div>
                </div>
            </div>

            <div class="section-title">HARDWARE ADJUSTMENTS</div>
            <div class="slider-group">
                <label for="zoomSlider">CAMERA ZOOM: <span id="zoomVal">1.0x</span></label>
                <input type="range" id="zoomSlider" min="1" max="8" step="0.5" value="1" oninput="onZoomChange(this.value)">
            </div>

            <div class="slider-group">
                <label for="micGainSlider">PHONE MIC GAIN: <span id="gainVal">1.0x</span></label>
                <input type="range" id="micGainSlider" min="0.2" max="3.0" step="0.1" value="1.0" oninput="onGainChange(this.value)">
            </div>

            <div class="btn-grid">
                <button onclick="sendAction('torch')">⚡ Torch Flash</button>
                <button onclick="sendAction('routing', 'SPEAKERPHONE')">🔊 Loudspeaker</button>
                <button onclick="sendAction('routing', 'EARPIECE')">👂 Earpiece Mode</button>
                <button onclick="sendAction('filter', 'CYBER_HUD')">🎯 Cyber HUD</button>
            </div>

            <div class="section-title">CYBER FILTERS</div>
            <div class="btn-grid">
                <button onclick="sendAction('filter', 'NONE')">Clear Raw</button>
                <button onclick="sendAction('filter', 'MATRIX_RAIN')">Matrix Rain</button>
                <button onclick="sendAction('filter', 'NIGHT_VISION')">Night Vision</button>
                <button onclick="sendAction('filter', 'CHROMA_GREEN')">Chroma Green</button>
            </div>
        </div>
    </main>

    <footer>
        DASMO CYBER CAPTURE // ZERO-USB WIRELESS DESKTOP CALL STATION · SIMULTANEOUS MIC / VIDEO / SPEAKER CONTROL
    </footer>

    <script>
        document.getElementById('streamUrl').innerText = window.location.origin + '/video_feed';
        document.getElementById('audioUrl').innerText = window.location.origin + '/audio_feed';

        let isVideoPaused = false;
        let isMicMuted = false;
        let isSpeakerOn = true;

        function updateClock() {
            const now = new Date();
            document.getElementById('clockDisplay').innerText = now.toLocaleTimeString();
        }
        setInterval(updateClock, 1000);
        updateClock();

        function sendAction(action, value = '') {
            fetch('/api/control?action=' + encodeURIComponent(action) + '&value=' + encodeURIComponent(value))
                .catch(err => console.error(err));
        }

        function togglePauseVideo() {
            isVideoPaused = !isVideoPaused;
            sendAction('pause_video', isVideoPaused ? 'true' : 'false');
            const btn = document.getElementById('btnPauseVideo');
            const txt = document.getElementById('txtPauseVideo');
            if (isVideoPaused) {
                btn.classList.add('btn-red');
                txt.innerText = 'Resume Video';
                document.getElementById('callStatusBadge').innerText = 'FEED: PAUSED (PRIVACY)';
                document.getElementById('callStatusBadge').style.color = '#ff3d71';
            } else {
                btn.classList.remove('btn-red');
                txt.innerText = 'Pause Video';
                document.getElementById('callStatusBadge').innerText = 'FEED: LIVE 30 FPS';
                document.getElementById('callStatusBadge').style.color = '#00e5ff';
            }
        }

        function toggleMuteMic() {
            isMicMuted = !isMicMuted;
            sendAction('mute', isMicMuted ? 'true' : 'false');
            const btn = document.getElementById('btnMuteMic');
            const txt = document.getElementById('txtMuteMic');
            if (isMicMuted) {
                btn.classList.add('btn-red');
                txt.innerText = 'Unmute Mic';
            } else {
                btn.classList.remove('btn-red');
                txt.innerText = 'Mute Mic';
            }
        }

        function toggleSpeaker() {
            isSpeakerOn = !isSpeakerOn;
            sendAction('speaker', isSpeakerOn ? 'true' : 'false');
            const txt = document.getElementById('txtSpeaker');
            txt.innerText = isSpeakerOn ? 'Speaker: ON' : 'Speaker: OFF';
        }

        function onZoomChange(val) {
            document.getElementById('zoomVal').innerText = val + 'x';
            sendAction('zoom', val);
        }

        function onGainChange(val) {
            document.getElementById('gainVal').innerText = val + 'x';
            sendAction('gain', val);
        }

        // Web Audio Player for Phone Mic
        let audioCtx = null;
        let isListening = false;
        function toggleListenPhoneMic() {
            const btnText = document.getElementById('txtListenMic');
            if (!isListening) {
                try {
                    const audioEl = new Audio('/audio_feed');
                    audioEl.play().then(() => {
                        isListening = true;
                        btnText.innerText = 'Stop Listening to Mic';
                    }).catch(e => {
                        console.log('Direct audio tag fallback', e);
                        alert('Audio feed active on: ' + window.location.origin + '/audio_feed');
                    });
                } catch(e) {
                    alert('Audio stream at ' + window.location.origin + '/audio_feed');
                }
            } else {
                isListening = false;
                btnText.innerText = 'Listen to Phone Mic on PC';
            }
        }

        // Relay PC Audio (Mic/Speaker capture) to Phone Speaker
        let relayStream = null;
        let isRelaying = false;
        async function toggleRelayPcAudio() {
            const btnText = document.getElementById('txtRelayAudio');
            if (!isRelaying) {
                try {
                    relayStream = await navigator.mediaDevices.getUserMedia({ audio: true });
                    const audioContext = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 48000 });
                    const source = audioContext.createMediaStreamSource(relayStream);
                    const processor = audioContext.createScriptProcessor(4096, 1, 1);
                    
                    processor.onaudioprocess = (e) => {
                        if (!isRelaying) return;
                        const inputData = e.inputBuffer.getChannelData(0);
                        const pcmData = new Int16Array(inputData.length);
                        for (let i = 0; i < inputData.length; i++) {
                            const s = Math.max(-1, Math.min(1, inputData[i]));
                            pcmData[i] = s < 0 ? s * 0x8000 : s * 0x7FFF;
                        }
                        fetch('/speaker_feed', {
                            method: 'POST',
                            body: pcmData.buffer
                        }).catch(() => {});
                    };

                    source.connect(processor);
                    processor.connect(audioContext.destination);

                    isRelaying = true;
                    btnText.innerText = 'Stop PC Audio Relay';
                } catch(err) {
                    console.error('Audio capture error', err);
                    alert('Could not access PC microphone/audio: ' + err.message);
                }
            } else {
                isRelaying = false;
                if (relayStream) {
                    relayStream.getTracks().forEach(t => t.stop());
                }
                btnText.innerText = 'Relay PC Audio to Phone Speaker';
            }
        }

        // Ultra-Low Latency Zero-Queue WebSocket Canvas Video Stream
        (function initZeroQueueStream() {
            const cv = document.getElementById('portalCanvas');
            const im = document.getElementById('portalImg');
            if (!cv || !im) return;
            const ctx = cv.getContext('2d', { alpha: false, desynchronized: true });
            const wsProto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
            const wsUrl = wsProto + '//' + window.location.host + '/ws/video';
            let pending = null;
            let rendering = false;
            try {
                const ws = new WebSocket(wsUrl);
                ws.binaryType = 'arraybuffer';
                ws.onopen = () => { cv.style.display = 'block'; im.style.display = 'none'; };
                ws.onmessage = (e) => {
                    if (e.data instanceof ArrayBuffer) {
                        pending = e.data;
                        if (!rendering) draw();
                    }
                };
                function draw() {
                    if (!pending || rendering) return;
                    rendering = true;
                    const buf = pending;
                    pending = null;
                    createImageBitmap(new Blob([buf], { type: 'image/jpeg' })).then(bm => {
                        if (cv.width !== bm.width || cv.height !== bm.height) { cv.width = bm.width; cv.height = bm.height; }
                        ctx.drawImage(bm, 0, 0);
                        bm.close();
                        rendering = false;
                        if (pending) draw();
                    }).catch(() => { rendering = false; });
                }
            } catch (_) {}
        })();
    </script>
</body>
</html>
        """.trimIndent()
    }

    private fun getDasmoPythonBridgeScript(hostIp: String): String {
        return """
# ==============================================================================
# DASMO CYBER CAPTURE // ULTRA-LOW LATENCY REAL-TIME VIRTUAL CAMERA DRIVER
# Device Name: "DASMO CYBER CAPTURE"
# Latency: Sub-30ms Real-Time (Zero-Buffer Grabber)
# Compatible with: WhatsApp Desktop, Zoom, Microsoft Teams, Google Meet, Discord
# ==============================================================================

import os
import sys
import time
import threading
import urllib.request
import numpy as np

# Force FFmpeg low-latency and zero-buffering before importing cv2
os.environ["OPENCV_FFMPEG_CAPTURE_OPTIONS"] = "fflags;nobuffer|flags;low_delay|max_delay;0"

try:
    import cv2
except ImportError:
    print("[ERROR] OpenCV not installed. Run: pip install opencv-python")
    sys.exit(1)

try:
    import pyvirtualcam
except ImportError:
    print("[ERROR] pyvirtualcam not installed. Run: pip install pyvirtualcam")
    sys.exit(1)

PHONE_IP = "$hostIp"
STREAM_URL = f"http://{PHONE_IP}:8080/video_feed"

print("==========================================================")
print("  🚀 DASMO CYBER CAPTURE // ZERO-LATENCY DEVICE DRIVER     ")
print("  Device Registered: 'DASMO CYBER CAPTURE'                ")
print(f"  Streaming from: {STREAM_URL}")
print("==========================================================")

class FastRealtimeGrabber:
    # Zero-latency thread grabber that always drops stale buffer frames.
    def __init__(self, url):
        self.url = url
        self.cap = cv2.VideoCapture(url, cv2.CAP_FFMPEG)
        self.cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        self.latest_frame = None
        self.running = True
        self.lock = threading.Lock()
        self.has_first_frame = False

        self.thread = threading.Thread(target=self._update_loop, daemon=True)
        self.thread.start()

    def _update_loop(self):
        while self.running:
            if not self.cap.isOpened():
                time.sleep(0.5)
                self.cap = cv2.VideoCapture(self.url, cv2.CAP_FFMPEG)
                self.cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
                continue

            ret, frame = self.cap.read()
            if ret and frame is not None:
                with self.lock:
                    self.latest_frame = frame
                    self.has_first_frame = True
            else:
                time.sleep(0.003)

    def read(self):
        with self.lock:
            return self.latest_frame is not None, self.latest_frame

    def release(self):
        self.running = False
        if self.cap:
            self.cap.release()

grabber = FastRealtimeGrabber(STREAM_URL)

for _ in range(50):
    if grabber.has_first_frame:
        break
    time.sleep(0.1)

ret, frame = grabber.read()
if not ret or frame is None:
    print(f"[!] Could not connect to {STREAM_URL}. Ensure phone is streaming on the same Wi-Fi.")
    grabber.release()
    sys.exit(1)

h, w, _ = frame.shape
print(f"[+] Video Stream Resolution: {w}x{h} @ Real-Time 30 FPS")
print("[+] Registering Virtual Camera: 'DASMO CYBER CAPTURE'...")

def stream_camera(cam_instance):
    print(f"[SUCCESS] Virtual Camera active: '{cam_instance.device}'")
    print("[*] Open WhatsApp Desktop > Settings > Audio/Video > Camera")
    print(f"[*] Select: '{cam_instance.device}'")
    print("[*] Latency: Real-time Zero Buffer (<30ms)")
    print("[*] Press Ctrl+C to stop.")
    
    target_w = cam_instance.width
    target_h = cam_instance.height
    last_valid_frame = None

    while True:
        r, f = grabber.read()
        if r and f is not None:
            cur_h, cur_w = f.shape[:2]
            if cur_w != target_w or cur_h != target_h:
                f = cv2.resize(f, (target_w, target_h), interpolation=cv2.INTER_LINEAR)
            last_valid_frame = f
            cam_instance.send(f)
        elif last_valid_frame is not None:
            cam_instance.send(last_valid_frame)
        else:
            time.sleep(0.003)
            continue
        cam_instance.sleep_until_next_frame()

try:
    try:
        with pyvirtualcam.Camera(width=w, height=h, fps=30, device="DASMO CYBER CAPTURE", fmt=pyvirtualcam.PixelFormat.BGR) as cam:
            stream_camera(cam)
    except Exception as e:
        print(f"[*] Default device fallback notice: {e}")
        with pyvirtualcam.Camera(width=w, height=h, fps=30, fmt=pyvirtualcam.PixelFormat.BGR) as cam:
            stream_camera(cam)
except KeyboardInterrupt:
    print("\n[*] Stopping DASMO Cyber Capture Desktop Bridge...")
except Exception as fatal_e:
    print(f"[ERROR] {fatal_e}")
finally:
    grabber.release()
    print("[*] Closed cleanly.")
        """.trimIndent()
    }

    private fun getDasmoBatchScript(hostIp: String): String {
        return """
@echo off
title DASMO CYBER CAPTURE // 1-Click Desktop Virtual Camera Setup
color 0b
echo ==============================================================================
echo   DASMO CYBER CAPTURE - NATIVE DESKTOP VIRTUAL CAMERA DRIVER INSTALLER
echo   Device Name in WhatsApp Desktop: "DASMO CYBER CAPTURE"
echo ==============================================================================
echo.
echo [1/3] Checking Python environment...
python --version >nul 2>&1
if %errorlevel% neq 0 (
    echo [!] Python is not found. Please install Python from https://www.python.org/downloads/
    echo [!] Make sure to check "Add Python to PATH" during installation.
    pause
    exit /b
)

echo [2/3] Installing dependencies (opencv-python, pyvirtualcam)...
pip install --quiet opencv-python pyvirtualcam

echo [3/3] Downloading latest DASMO Bridge script from phone ($hostIp)...
curl -s -o dasmo_virtualcam.py http://$hostIp:8080/download/dasmo_virtualcam.py

echo.
echo ==============================================================================
echo   LAUNCHING DASMO CYBER CAPTURE VIRTUAL CAMERA DRIVER...
echo ==============================================================================
python dasmo_virtualcam.py
pause
        """.trimIndent()
    }
}
