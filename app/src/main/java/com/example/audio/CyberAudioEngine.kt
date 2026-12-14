package com.example.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Log
import com.example.model.AudioRouting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.math.tanh

class CyberAudioEngine(private val context: Context) {

    private val sampleRate = 48000
    private val channelConfigIn = AudioFormat.CHANNEL_IN_MONO
    private val channelConfigOut = AudioFormat.CHANNEL_OUT_STEREO // High-Res 48kHz Stereo Output (Left + Right)
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    @Volatile private var isMicCaptureRunning = false
    private var recordThread: Thread? = null
    private var broadcastThread: Thread? = null
    private val audioBroadcastQueue = LinkedBlockingQueue<ByteArray>(24)
    private val audioStreams = CopyOnWriteArrayList<OutputStream>()

    private val _micDbLevel = MutableStateFlow(-60f)
    val micDbLevel: StateFlow<Float> = _micDbLevel

    private val _connectedAudioDeviceName = MutableStateFlow("Phone Speaker")
    val connectedAudioDeviceName: StateFlow<String> = _connectedAudioDeviceName

    private val _activeMicDeviceName = MutableStateFlow("Phone Mic")
    val activeMicDeviceName: StateFlow<String> = _activeMicDeviceName

    private val _isHeadphoneConnected = MutableStateFlow(false)
    val isHeadphoneConnected: StateFlow<Boolean> = _isHeadphoneConnected

    @Volatile
    private var currentRouting: AudioRouting = AudioRouting.AUTO
    @Volatile
    private var preferHiFiSpeakerMode: Boolean = true
    @Volatile
    private var isSpeakerPlaybackActive: Boolean = false
    @Volatile
    private var lastSpeakerVolume: Float = 0.85f
    @Volatile
    private var preferredInputDevice: AudioDeviceInfo? = null
    @Volatile
    private var preferredInputId: Int = -1
    @Volatile
    private var isUsingBtMic: Boolean = false
    @Volatile
    private var activeScope: CoroutineScope? = null
    @Volatile
    private var activeUseNoiseSuppression: Boolean = false
    @Volatile
    private var activeUseEchoCancel: Boolean = false
    @Volatile
    private var activeOnPcmChunk: ((ByteArray, Int) -> Unit)? = null

    // Decoupled Low-Latency Adaptive Byte-Based Jitter Buffer (48kHz Stereo S16LE = 192 bytes/ms)
    private val speakerQueue = LinkedBlockingQueue<ByteArray>(48)
    private val queuedSpeakerBytes = AtomicInteger(0)
    private val speakerAlignLock = Any()
    private val speakerAlignBuf = ByteArray(4)
    private var speakerAlignLen = 0
    @Volatile private var needTrimFade = false
    @Volatile private var isSpeakerWorkerRunning = false
    private var speakerWorkerThread: Thread? = null

    // Adaptive buffering thresholds (bytes @ 48kHz stereo = 192 bytes/ms)
    @Volatile private var isBuffering = true
    private val prebufferBytes = 7680    // 40ms smooth initial cushion against Wi-Fi DTIM bursts
    private val targetTrimBytes = 11520  // 60ms trim target when catching up after severe lag
    private val maxCushionBytes = 30720  // 160ms ceiling before draining excess lag

    fun isMicCapturing(): Boolean = isMicCaptureRunning && recordThread?.isAlive == true

    private val audioDeviceCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                updateConnectedDevices()
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                updateConnectedDevices()
            }
        }
    } else null

    init {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback != null && audioManager != null) {
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
            }
        } catch (_: Exception) {}
        updateConnectedDevices()
    }

    fun updateConnectedDevices() {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                var hasHeadphone = false
                var label = "Phone Speaker"

                val wired = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                }
                val usb = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                }
                val bt = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
                } ?: devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }

                if (wired != null) {
                    hasHeadphone = true
                    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) wired.productName?.toString() else null
                    label = if (!name.isNullOrBlank()) name else "Wired Headphones"
                } else if (usb != null) {
                    hasHeadphone = true
                    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) usb.productName?.toString() else null
                    label = if (!name.isNullOrBlank()) name else "USB-C Headset"
                } else if (bt != null) {
                    hasHeadphone = true
                    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) bt.productName?.toString() else null
                    label = if (!name.isNullOrBlank()) name else "Bluetooth Headset"
                } else {
                    label = "Phone Speaker"
                }

                _isHeadphoneConnected.value = hasHeadphone
                _connectedAudioDeviceName.value = label
            } else {
                @Suppress("DEPRECATION")
                val isWiredOn = audioManager.isWiredHeadsetOn
                @Suppress("DEPRECATION")
                val isBtOn = audioManager.isBluetoothA2dpOn || audioManager.isBluetoothScoOn
                _isHeadphoneConnected.value = isWiredOn || isBtOn
                _connectedAudioDeviceName.value = if (isWiredOn) "Wired Headphones" else if (isBtOn) "Bluetooth Headset" else "Phone Speaker"
            }

            syncInputRoutingAndCapture(audioManager)
        } catch (e: Exception) {
            Log.w("CyberAudioEngine", "Failed to update connected devices", e)
        }
    }

    internal enum class InputDeviceChoice {
        WIRED_HEADSET,
        USB_HEADSET,
        BLUETOOTH_SCO,
        BUILTIN_MIC
    }

    internal fun shouldPreserveHiFiMedia(
        preferHiFi: Boolean,
        routing: AudioRouting,
        outputDeviceTypes: IntArray
    ): Boolean {
        if (!preferHiFi || routing == AudioRouting.EARPIECE) return false
        if (routing == AudioRouting.AUTO) {
            return true
        }
        return outputDeviceTypes.any {
            it == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it == AudioDeviceInfo.TYPE_BLE_SPEAKER) ||
                it == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

    internal fun resolveInputDeviceChoice(
        hasWired: Boolean,
        hasUsb: Boolean,
        hasBtSco: Boolean,
        preferHiFiMedia: Boolean
    ): InputDeviceChoice {
        return when {
            hasWired -> InputDeviceChoice.WIRED_HEADSET
            hasUsb -> InputDeviceChoice.USB_HEADSET
            hasBtSco && !preferHiFiMedia -> InputDeviceChoice.BLUETOOTH_SCO
            else -> InputDeviceChoice.BUILTIN_MIC
        }
    }

    private fun syncInputRoutingAndCapture(audioManager: AudioManager) {
        val wasBtMic = isUsingBtMic
        val prevInputId = preferredInputId
        selectPreferredInputDevice(audioManager)

        if (wasBtMic && !isUsingBtMic) {
            deactivateBluetoothMic(audioManager)
        }
        if (currentRouting == AudioRouting.AUTO && !isUsingBtMic) {
            applyAudioRouting(AudioRouting.AUTO)
        }
        if (isMicCapturing() && (wasBtMic != isUsingBtMic || preferredInputId != prevInputId)) {
            restartMicCaptureWithCurrentDevice(wasBtMic)
        }
    }

    fun setSpeakerPlaybackPreferred(enabled: Boolean) {
        preferHiFiSpeakerMode = enabled
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            syncInputRoutingAndCapture(audioManager)
        } catch (e: Exception) {
            Log.w("CyberAudioEngine", "Failed to update speaker playback preference", e)
        }
    }

    private fun restartMicCaptureWithCurrentDevice(wasBtMic: Boolean) {
        if (wasBtMic != isUsingBtMic) {
            val scope = activeScope ?: return
            Log.i("CyberAudioEngine", "Switching mic profile (BT=$isUsingBtMic) -> ${_activeMicDeviceName.value}")
            stopMicCapture()
            startMicCapture(
                scope = scope,
                enableNoiseSuppression = activeUseNoiseSuppression,
                enableEchoCancellation = activeUseEchoCancel,
                onPcmChunk = activeOnPcmChunk
            )
        } else {
            try {
                preferredInputDevice?.let { dev ->
                    audioRecord?.setPreferredDevice(dev)
                    Log.i("CyberAudioEngine", "Hot-switched AudioRecord preferredDevice -> ${_activeMicDeviceName.value}")
                }
            } catch (_: Exception) {}
        }
    }

    private fun isHiFiMediaActive(audioManager: AudioManager): Boolean {
        val outputTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }.toIntArray()
        } else {
            IntArray(0)
        }
        return shouldPreserveHiFiMedia(
            preferHiFi = isSpeakerPlaybackActive || preferHiFiSpeakerMode,
            routing = currentRouting,
            outputDeviceTypes = outputTypes
        )
    }

    private fun selectPreferredInputDevice(audioManager: AudioManager) {
        try {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val wired = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
            val usb = inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
            val bt = inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            val builtin = inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !it.address.contains("back", ignoreCase = true))
            } ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

            // Preserve Hi-Fi Stereo A2DP media output whenever PC -> Phone speaker audio is active;
            // using Bluetooth HFP/SCO mic locks headphones into low-bandwidth mono phone-call mode.
            val preserveHiFi = isHiFiMediaActive(audioManager)
            val choice = resolveInputDeviceChoice(
                hasWired = wired != null,
                hasUsb = usb != null,
                hasBtSco = bt != null,
                preferHiFiMedia = preserveHiFi && builtin != null
            )

            when (choice) {
                InputDeviceChoice.WIRED_HEADSET -> {
                    val dev = wired!!
                    preferredInputDevice = dev
                    preferredInputId = dev.id
                    isUsingBtMic = false
                    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) dev.productName?.toString()?.takeIf { it.isNotBlank() } else null
                    _activeMicDeviceName.value = name ?: "Wired Headset Mic"
                }
                InputDeviceChoice.USB_HEADSET -> {
                    val dev = usb!!
                    preferredInputDevice = dev
                    preferredInputId = dev.id
                    isUsingBtMic = false
                    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) dev.productName?.toString()?.takeIf { it.isNotBlank() } else null
                    _activeMicDeviceName.value = name ?: "USB Headset Mic"
                }
                InputDeviceChoice.BLUETOOTH_SCO -> {
                    val dev = bt!!
                    preferredInputDevice = dev
                    preferredInputId = dev.id
                    isUsingBtMic = true
                    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) dev.productName?.toString()?.takeIf { it.isNotBlank() } else null
                    _activeMicDeviceName.value = name ?: "Bluetooth Headset Mic"
                }
                InputDeviceChoice.BUILTIN_MIC -> {
                    preferredInputDevice = builtin
                    preferredInputId = builtin?.id ?: -1
                    isUsingBtMic = false
                    _activeMicDeviceName.value = "Phone Mic"
                }
            }
        } catch (se: SecurityException) {
            Log.w("CyberAudioEngine", "Input device query permission notice: ${se.message}")
        } catch (e: Exception) {
            Log.w("CyberAudioEngine", "Failed to select input device", e)
        }
    }

    private fun activateBluetoothMicIfNeeded(audioManager: AudioManager) {
        if (!isUsingBtMic) return
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val comm = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
                if (comm != null) {
                    audioManager.setCommunicationDevice(comm)
                    return
                }
            }
            @Suppress("DEPRECATION")
            audioManager.startBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = true
        } catch (se: SecurityException) {
            Log.w("CyberAudioEngine", "Bluetooth mic activation permission notice: ${se.message}")
        } catch (e: Exception) {
            Log.w("CyberAudioEngine", "Failed to activate BT mic", e)
        }
    }

    private fun deactivateBluetoothMic(audioManager: AudioManager) {
        try {
            @Suppress("DEPRECATION")
            if (audioManager.isBluetoothScoOn) {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
            if (currentRouting != AudioRouting.EARPIECE) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice()
                }
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {}
    }

    @Volatile
    private var isMuted = false
    @Volatile
    private var micGain = 1.0f

    @SuppressLint("MissingPermission")
    fun startMicCapture(
        scope: CoroutineScope,
        enableNoiseSuppression: Boolean = false,
        enableEchoCancellation: Boolean = false,
        onPcmChunk: ((ByteArray, Int) -> Unit)? = null
    ) {
        if (isMicCapturing()) return
        activeScope = scope
        activeUseNoiseSuppression = enableNoiseSuppression
        activeUseEchoCancel = enableEchoCancellation
        activeOnPcmChunk = onPcmChunk

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null) {
            selectPreferredInputDevice(audioManager)
            if (isUsingBtMic && !isHiFiMediaActive(audioManager)) {
                activateBluetoothMicIfNeeded(audioManager)
            } else if (currentRouting != AudioRouting.EARPIECE) {
                deactivateBluetoothMic(audioManager)
            }
        }

        val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfigIn, audioFormat)
        val bufferSize = (minBufSize * 2).coerceAtLeast(3840)

        try {
            var record: AudioRecord? = null
            // Use MIC first so Samsung/Android captures clean near-field voice & headset mics
            // without VOICE_RECOGNITION far-field AGC or dual-mic close-speech cancellation!
            val sources = if (isUsingBtMic) {
                intArrayOf(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.CAMCORDER
                )
            } else {
                intArrayOf(
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.CAMCORDER,
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                )
            }
            for (src in sources) {
                try {
                    val candidate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        AudioRecord.Builder()
                            .setAudioSource(src)
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setEncoding(audioFormat)
                                    .setSampleRate(sampleRate)
                                    .setChannelMask(channelConfigIn)
                                    .build()
                            )
                            .setBufferSizeInBytes(bufferSize)
                            .build()
                    } else {
                        AudioRecord(
                            src,
                            sampleRate,
                            channelConfigIn,
                            audioFormat,
                            bufferSize
                        )
                    }
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        preferredInputDevice?.let { dev ->
                            try { candidate.setPreferredDevice(dev) } catch (_: Exception) {}
                        }
                        record = candidate
                        Log.i("CyberAudioEngine", "AudioRecord initialized with source=$src, mic='${_activeMicDeviceName.value}'")
                        break
                    } else {
                        candidate.release()
                    }
                } catch (_: Exception) {}
            }

            audioRecord = record

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e("CyberAudioEngine", "AudioRecord initialization failed (hardware in use or missing permission)")
                stopMicCapture()
                return
            }

            // Never enable HAL NoiseSuppressor / AcousticEchoCanceler on near-field/headset capture unless explicitly opted in;
            // default-ON AEC/NS on Samsung treats loud close speech or dual-mic input as echo/noise and cancels it!
            val audioSessionId = audioRecord?.audioSessionId ?: 0
            val isExternalHeadset = preferredInputDevice?.let {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            } == true

            if (audioSessionId != 0 && !isExternalHeadset) {
                if (enableNoiseSuppression && NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(audioSessionId).apply {
                        enabled = true
                    }
                }
                if (enableEchoCancellation && AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(audioSessionId).apply {
                        enabled = true
                    }
                }
            }

            audioBroadcastQueue.clear()
            isMicCaptureRunning = true
            audioRecord?.startRecording()

            // Dedicated real-time URGENT_AUDIO network broadcast worker (isolated from camera GC & coroutine pools)
            broadcastThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                while (isMicCaptureRunning) {
                    val chunk = try {
                        audioBroadcastQueue.poll(100, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: continue

                    val iterator = audioStreams.iterator()
                    while (iterator.hasNext()) {
                        val stream = iterator.next()
                        try {
                            stream.write(chunk)
                            stream.flush()
                        } catch (_: Exception) {
                            audioStreams.remove(stream)
                        }
                    }
                }
            }, "CyberAudioBroadcastThread").apply {
                isDaemon = true
                start()
            }

            // Dedicated real-time URGENT_AUDIO capture thread with 10ms framing, click-free mute slew, DC blocker & soft limiter
            recordThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val chunkSamples = 480 // 10.0ms quantum @ 48kHz — halves latency and aligns with Windows WASAPI 10ms period
                val pcmBuffer = ShortArray(chunkSamples)
                val byteBuffer = ByteArray(chunkSamples * 2)
                var smoothedGain = if (isMuted) 0f else micGain
                var dcPrevX = 0f
                var dcPrevY = 0f

                while (isMicCaptureRunning && audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    val readShorts = audioRecord?.read(pcmBuffer, 0, pcmBuffer.size) ?: 0
                    if (readShorts > 0) {
                        var sumSquares = 0.0
                        val targetGain = if (isMuted) 0f else micGain
                        for (i in 0 until readShorts) {
                            val raw = pcmBuffer[i].toFloat()
                            val hp = raw - dcPrevX + 0.995f * dcPrevY
                            dcPrevX = raw
                            dcPrevY = hp

                            smoothedGain += (targetGain - smoothedGain) * 0.015f
                            var boosted = hp * smoothedGain
                            val absVal = abs(boosted)
                            if (absVal > 26000f) {
                                val sign = if (boosted >= 0f) 1f else -1f
                                val excess = (absVal - 26000f) / 6500f
                                boosted = sign * (26000f + 6500f * tanh(excess.toDouble()).toFloat())
                            }
                            val sampleInt = boosted.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            val sampleShort = sampleInt.toShort()
                            byteBuffer[i * 2] = (sampleShort.toInt() and 0xFF).toByte()
                            byteBuffer[i * 2 + 1] = ((sampleShort.toInt() shr 8) and 0xFF).toByte()

                            sumSquares += (sampleShort * sampleShort).toDouble()
                        }

                        val rms = sqrt(sumSquares / readShorts)
                        val db = if (rms > 1.0) (20 * log10(rms / 32767.0)).toFloat().coerceIn(-60f, 0f) else -60f
                        _micDbLevel.value = db

                        val bytesToWrite = readShorts * 2
                        onPcmChunk?.invoke(byteBuffer, bytesToWrite)

                        val packet = byteBuffer.copyOf(bytesToWrite)
                        while (audioBroadcastQueue.remainingCapacity() == 0) {
                            audioBroadcastQueue.poll()
                        }
                        audioBroadcastQueue.offer(packet)
                    } else if (readShorts < 0) {
                        try { Thread.sleep(4) } catch (_: InterruptedException) { break }
                    }
                }
            }, "CyberAudioRecordThread").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            Log.e("CyberAudioEngine", "Failed to start AudioRecord", e)
            stopMicCapture()
        }
    }

    fun stopMicCapture() {
        isMicCaptureRunning = false
        recordThread?.interrupt()
        recordThread = null
        broadcastThread?.interrupt()
        broadcastThread = null
        audioBroadcastQueue.clear()
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        noiseSuppressor?.release()
        noiseSuppressor = null
        echoCanceler?.release()
        echoCanceler = null
        activeScope = null

        if (isUsingBtMic) {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager != null) {
                deactivateBluetoothMic(audioManager)
            }
        }
        _micDbLevel.value = -60f
    }

    fun addAudioStream(stream: OutputStream) {
        audioStreams.add(stream)
    }

    fun removeAudioStream(stream: OutputStream) {
        audioStreams.remove(stream)
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
    }

    fun setGain(gain: Float) {
        micGain = gain.coerceIn(0.1f, 3.0f)
    }

    // --- Speaker Output Engine (PC System Audio -> Phone Speaker / Headphone) ---
    fun initSpeakerPlayback(routing: AudioRouting = AudioRouting.AUTO, volume: Float = 1.0f) {
        try {
            currentRouting = routing
            isSpeakerPlaybackActive = true
            preferHiFiSpeakerMode = true
            lastSpeakerVolume = volume.coerceIn(0f, 1f)

            val audioManagerForMic = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManagerForMic != null) {
                syncInputRoutingAndCapture(audioManagerForMic)
            }

            if (audioTrack != null && audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                setSpeakerVolume(lastSpeakerVolume)
                setAudioRouting(routing)
                return
            }

            audioTrack?.release()
            audioTrack = null

            // High-resolution stereo AudioTrack hardware cushion (~80ms HAL ring avoids Samsung fast-track underruns while blocking writes keep ~40-60ms real-time latency)
            val minBufSize = AudioTrack.getMinBufferSize(sampleRate, channelConfigOut, audioFormat)
            val bufferSize = (minBufSize * 3).coerceAtLeast(15360)

            applyAudioRouting(routing)

            // Ensure Android volume is audible across STREAM_MUSIC
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager != null) {
                try {
                    val maxMusic = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val curMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    if (curMusic < maxMusic / 2) {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (maxMusic * 0.9f).toInt().coerceAtLeast(1), 0)
                    }
                } catch (_: Exception) {}
            }

            val usage = if (routing == AudioRouting.EARPIECE) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }
            val contentType = if (routing == AudioRouting.EARPIECE) {
                AudioAttributes.CONTENT_TYPE_SPEECH
            } else {
                AudioAttributes.CONTENT_TYPE_MUSIC
            }

            var track: AudioTrack? = null
            try {
                val attrBuilder = AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(contentType)

                val trackBuilder = AudioTrack.Builder()
                    .setAudioAttributes(attrBuilder.build())
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(audioFormat)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelConfigOut)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && routing == AudioRouting.EARPIECE) {
                    trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }

                track = trackBuilder.build()
            } catch (e: Exception) {
                Log.w("CyberAudioEngine", "AudioTrack.Builder failed, using legacy constructor", e)
            }

            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                track?.release()
                Log.i("CyberAudioEngine", "Using robust legacy AudioTrack fallback for STREAM_MUSIC")
                @Suppress("DEPRECATION")
                track = AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    sampleRate,
                    channelConfigOut,
                    audioFormat,
                    bufferSize,
                    AudioTrack.MODE_STREAM
                )
            }

            audioTrack = track

            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                audioTrack?.setVolume(volume.coerceIn(0f, 1f))
                audioTrack?.play()
                Log.i("CyberAudioEngine", "AudioTrack initialized & PLAYING")
            } else {
                Log.e("CyberAudioEngine", "AudioTrack failed to initialize in both builder and legacy fallback")
            }
        } catch (e: Exception) {
            Log.e("CyberAudioEngine", "Failed to init AudioTrack", e)
        }
    }

    fun setSpeakerVolume(volume: Float) {
        lastSpeakerVolume = volume.coerceIn(0f, 1f)
        try {
            audioTrack?.setVolume(lastSpeakerVolume)
        } catch (e: Exception) {
            Log.w("CyberAudioEngine", "Failed to set speaker volume", e)
        }
    }

    fun setAudioRouting(routing: AudioRouting) {
        currentRouting = routing
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager != null) {
                syncInputRoutingAndCapture(audioManager)
            }
        } catch (_: Exception) {}
        applyAudioRouting(routing)
    }

    private fun applyAudioRouting(routing: AudioRouting) {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            when (routing) {
                AudioRouting.AUTO -> {
                    if (isUsingBtMic && isMicCapturing() && !isHiFiMediaActive(audioManager)) {
                        activateBluetoothMicIfNeeded(audioManager)
                        Log.i("CyberAudioEngine", "[AUTO] Keeping Bluetooth headset mic active")
                    } else {
                        // MODE_NORMAL + clearing SCO guarantees pristine Hi-Fi Stereo A2DP / wired playback instead of phone-call HFP
                        deactivateBluetoothMic(audioManager)
                        audioManager.mode = AudioManager.MODE_NORMAL
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            audioManager.clearCommunicationDevice()
                        }
                        @Suppress("DEPRECATION")
                        audioManager.isSpeakerphoneOn = false
                        Log.i("CyberAudioEngine", "[AUTO] Routed to MODE_NORMAL (Hi-Fi media playback)")
                    }
                }

                AudioRouting.SPEAKERPHONE -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val commDevices = audioManager.availableCommunicationDevices
                        val speaker = commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                        if (speaker != null && _isHeadphoneConnected.value) {
                            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                            audioManager.setCommunicationDevice(speaker)
                            Log.i("CyberAudioEngine", "Force routed to BUILTIN_SPEAKER over headphones")
                        } else {
                            audioManager.mode = AudioManager.MODE_NORMAL
                            audioManager.clearCommunicationDevice()
                            @Suppress("DEPRECATION")
                            audioManager.isSpeakerphoneOn = true
                            Log.i("CyberAudioEngine", "Routed to SPEAKERPHONE (MODE_NORMAL)")
                        }
                    } else {
                        audioManager.mode = AudioManager.MODE_NORMAL
                        @Suppress("DEPRECATION")
                        audioManager.isSpeakerphoneOn = true
                        Log.i("CyberAudioEngine", "Routed to SPEAKERPHONE (MODE_NORMAL)")
                    }
                }

                AudioRouting.EARPIECE -> {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val commDevices = audioManager.availableCommunicationDevices
                        val earpiece = commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                        if (earpiece != null) {
                            audioManager.setCommunicationDevice(earpiece)
                        } else {
                            audioManager.clearCommunicationDevice()
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        audioManager.isSpeakerphoneOn = false
                    }
                    Log.i("CyberAudioEngine", "Force routed to EARPIECE (MODE_IN_COMMUNICATION)")
                }
            }
        } catch (e: Exception) {
            Log.w("CyberAudioEngine", "Failed to apply audio routing", e)
        }
    }

    private fun applySoftFadeIn(pcmStereo: ByteArray) {
        val numFrames = kotlin.math.min(32, pcmStereo.size / 4)
        for (i in 0 until numFrames) {
            val factor = (i + 1).toFloat() / numFrames.toFloat()
            val byteIdx = i * 4

            // Left channel 16-bit LE
            var left = (pcmStereo[byteIdx].toInt() and 0xFF) or (pcmStereo[byteIdx + 1].toInt() shl 8)
            if (left >= 32768) left -= 65536
            val rampedLeft = (left * factor).toInt().coerceIn(-32768, 32767)
            pcmStereo[byteIdx] = (rampedLeft and 0xFF).toByte()
            pcmStereo[byteIdx + 1] = ((rampedLeft shr 8) and 0xFF).toByte()

            // Right channel 16-bit LE
            var right = (pcmStereo[byteIdx + 2].toInt() and 0xFF) or (pcmStereo[byteIdx + 3].toInt() shl 8)
            if (right >= 32768) right -= 65536
            val rampedRight = (right * factor).toInt().coerceIn(-32768, 32767)
            pcmStereo[byteIdx + 2] = (rampedRight and 0xFF).toByte()
            pcmStereo[byteIdx + 3] = ((rampedRight shr 8) and 0xFF).toByte()
        }
    }

    private fun convertMonoToStereo(monoPcm: ByteArray, offset: Int, length: Int): ByteArray {
        val samples = length / 2
        val stereo = ByteArray(samples * 4)
        for (i in 0 until samples) {
            val b0 = monoPcm[offset + i * 2]
            val b1 = monoPcm[offset + i * 2 + 1]
            val outIdx = i * 4
            // Left
            stereo[outIdx] = b0
            stereo[outIdx + 1] = b1
            // Right
            stereo[outIdx + 2] = b0
            stereo[outIdx + 3] = b1
        }
        return stereo
    }

    private fun ensureSpeakerWorkerStarted() {
        if (isSpeakerWorkerRunning && speakerWorkerThread?.isAlive == true) return
        isSpeakerWorkerRunning = true

        speakerWorkerThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)

            if (audioTrack == null || audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
                initSpeakerPlayback(currentRouting, lastSpeakerVolume)
            }

            var needsFadeIn = true
            var emptyPolls = 0

            while (isSpeakerWorkerRunning) {
                try {
                    val track = audioTrack
                    if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                        Thread.sleep(15)
                        continue
                    }

                    // Adaptive pre-buffering gate: accumulate ~40ms before starting/resuming after underrun
                    if (isBuffering) {
                        if (queuedSpeakerBytes.get() < prebufferBytes) {
                            Thread.sleep(4)
                            continue
                        } else {
                            isBuffering = false
                            needsFadeIn = true
                            emptyPolls = 0
                        }
                    }

                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        try {
                            track.play()
                        } catch (_: Exception) {}
                    }

                    val chunk = speakerQueue.poll(15, TimeUnit.MILLISECONDS)
                    if (chunk == null) {
                        emptyPolls++
                        needsFadeIn = true
                        if (emptyPolls >= 4) {
                            isBuffering = true
                        }
                        continue
                    }
                    emptyPolls = 0
                    queuedSpeakerBytes.addAndGet(-chunk.size)
                    if (queuedSpeakerBytes.get() < 0) queuedSpeakerBytes.set(0)

                    // Apply anti-click micro-ramp on start, trim seam, or recovery
                    if (needsFadeIn || needTrimFade) {
                        applySoftFadeIn(chunk)
                        needsFadeIn = false
                        needTrimFade = false
                    }

                    var totalWritten = 0
                    while (totalWritten < chunk.size && isSpeakerWorkerRunning) {
                        val toWrite = chunk.size - totalWritten
                        val written = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            track.write(chunk, totalWritten, toWrite, AudioTrack.WRITE_BLOCKING)
                        } else {
                            track.write(chunk, totalWritten, toWrite)
                        }
                        if (written <= 0) {
                            break
                        }
                        totalWritten += written
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.w("CyberAudioEngine", "Speaker playback worker exception", e)
                }
            }
        }, "CyberAudioPlaybackThread").apply {
            isDaemon = true
            start()
        }
    }

    internal fun prepareSpeakerStereoFrame(
        data: ByteArray,
        offset: Int,
        length: Int,
        channels: Int = 2
    ): ByteArray? {
        if (length <= 0) return null
        val frameUnit = if (channels == 1) 2 else 4
        synchronized(speakerAlignLock) {
            val total = speakerAlignLen + length
            val alignedLen = (total / frameUnit) * frameUnit
            val newRemainder = total - alignedLen

            if (alignedLen <= 0) {
                System.arraycopy(data, offset, speakerAlignBuf, speakerAlignLen, length)
                speakerAlignLen = total
                return null
            }

            val alignedBytes = ByteArray(alignedLen)
            var dstPos = 0
            if (speakerAlignLen > 0) {
                System.arraycopy(speakerAlignBuf, 0, alignedBytes, 0, speakerAlignLen)
                dstPos = speakerAlignLen
            }
            val copyFromInput = alignedLen - dstPos
            System.arraycopy(data, offset, alignedBytes, dstPos, copyFromInput)

            if (newRemainder > 0) {
                System.arraycopy(data, offset + copyFromInput, speakerAlignBuf, 0, newRemainder)
            }
            speakerAlignLen = newRemainder

            return if (channels == 1) {
                convertMonoToStereo(alignedBytes, 0, alignedBytes.size)
            } else {
                alignedBytes
            }
        }
    }

    fun playSpeakerPcmChunk(data: ByteArray, offset: Int, length: Int, channels: Int = 2) {
        if (length <= 0) return
        try {
            ensureSpeakerWorkerStarted()

            val chunk = prepareSpeakerStereoFrame(data, offset, length, channels) ?: return

            // Smooth Wi-Fi jitter drift control using byte/ms cushion instead of fixed packet count
            if (queuedSpeakerBytes.get() > maxCushionBytes) {
                while (queuedSpeakerBytes.get() > targetTrimBytes) {
                    val dropped = speakerQueue.poll() ?: break
                    queuedSpeakerBytes.addAndGet(-dropped.size)
                    needTrimFade = true
                }
                if (queuedSpeakerBytes.get() < 0) queuedSpeakerBytes.set(0)
            }

            if (speakerQueue.offer(chunk)) {
                queuedSpeakerBytes.addAndGet(chunk.size)
            }

            if (isBuffering && queuedSpeakerBytes.get() >= prebufferBytes) {
                isBuffering = false
            }
        } catch (e: Exception) {
            Log.w("CyberAudioEngine", "Error enqueuing speaker PCM chunk", e)
        }
    }

    fun stopSpeakerPlayback() {
        isSpeakerPlaybackActive = false
        isSpeakerWorkerRunning = false
        isBuffering = true
        needTrimFade = false
        speakerWorkerThread?.interrupt()
        speakerWorkerThread = null
        speakerQueue.clear()
        queuedSpeakerBytes.set(0)
        synchronized(speakerAlignLock) {
            speakerAlignLen = 0
        }

        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager != null) {
                deactivateBluetoothMic(audioManager)
            }
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
    }

    fun release() {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback != null && audioManager != null) {
                audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            }
        } catch (_: Exception) {}
        stopMicCapture()
        stopSpeakerPlayback()
        audioStreams.clear()
    }
}
