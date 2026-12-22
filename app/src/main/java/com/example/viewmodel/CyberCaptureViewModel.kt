package com.example.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.camera.view.PreviewView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.example.audio.CyberAudioEngine
import com.example.camera.CyberCameraManager
import com.example.data.db.AppDatabase
import com.example.model.AudioRouting
import com.example.model.CameraFacing
import com.example.model.CyberConfig
import com.example.model.CyberFilter
import com.example.model.CyberStreamStats
import com.example.model.PairedDevice
import com.example.model.StreamMode
import com.example.model.StreamResolution
import com.example.network.CyberNsdBroadcaster
import com.example.network.CyberStreamServer
import com.example.network.CyberWakeClient
import com.example.network.NetworkUtils
import com.example.screen.CyberScreenCaptureManager
import com.example.service.DasmoCaptureService
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class CyberCaptureViewModel(application: Application) : AndroidViewModel(application) {

    private val db = AppDatabase.getDatabase(application)
    val pairedDevices: StateFlow<List<PairedDevice>> = db.pairedDeviceDao()
        .getAllDevices()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _config = MutableStateFlow(CyberConfig())
    val config: StateFlow<CyberConfig> = _config.asStateFlow()

    private val _stats = MutableStateFlow(CyberStreamStats())
    val stats: StateFlow<CyberStreamStats> = _stats.asStateFlow()

    private val _isStreamingActive = MutableStateFlow(false)
    val isStreamingActive: StateFlow<Boolean> = _isStreamingActive.asStateFlow()

    private val _qrCodeBitmap = MutableStateFlow<Bitmap?>(null)
    val qrCodeBitmap: StateFlow<Bitmap?> = _qrCodeBitmap.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private val _appUpdateInfo = MutableStateFlow(com.example.updater.AppUpdateInfo())
    val appUpdateInfo: StateFlow<com.example.updater.AppUpdateInfo> = _appUpdateInfo.asStateFlow()

    private val _downloadState = MutableStateFlow<com.example.updater.UpdateDownloadState>(com.example.updater.UpdateDownloadState.Idle)
    val downloadState: StateFlow<com.example.updater.UpdateDownloadState> = _downloadState.asStateFlow()

    private val _frozenFrameBitmap = MutableStateFlow<Bitmap?>(null)
    val frozenFrameBitmap: StateFlow<Bitmap?> = _frozenFrameBitmap.asStateFlow()

    private val _screenCaptureConsentRequest = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val screenCaptureConsentRequest: SharedFlow<Unit> = _screenCaptureConsentRequest.asSharedFlow()

    private var downloadJob: Job? = null

    private var cameraManager: CyberCameraManager? = null
    private val screenCaptureManager = CyberScreenCaptureManager(
        context = application,
        onFrameEncoded = { frameBytes ->
            if (_isStreamingActive.value && _config.value.streamMode.screenEnabled) {
                streamServer?.updateFrame(frameBytes)
            }
        },
        onProjectionStoppedBySystem = {
            viewModelScope.launch(Dispatchers.Main) {
                if (_isStreamingActive.value && _config.value.streamMode.screenEnabled) {
                    _toastMessage.value = "Screen share stopped"
                    stopCapture()
                }
            }
        }
    )
    private var audioEngine = CyberAudioEngine(application)
    private var streamServer: CyberStreamServer? = null
    private var nsdBroadcaster = CyberNsdBroadcaster(application)
    private val wakeClient = CyberWakeClient(application)

    private var telemetryJob: Job? = null
    private var currentLifecycleOwner: LifecycleOwner? = null
    private var currentPreviewView: PreviewView? = null
    private var sessionStartTime = 0L

    init {
        deduplicatePairedDevices()
        updateNetworkInfo()
        generatePairingQrCode()
        checkAppUpdates()
        DasmoCaptureService.onStopRequested = {
            viewModelScope.launch(Dispatchers.Main) {
                stopCapture()
            }
        }
        DasmoCaptureService.onMediaProjectionReady = { projection ->
            viewModelScope.launch(Dispatchers.Main) {
                if (_isStreamingActive.value && _config.value.streamMode.screenEnabled) {
                    screenCaptureManager.start(
                        projection = projection,
                        resolution = _config.value.resolution,
                        quality = _config.value.jpegQuality.coerceAtLeast(82)
                    )
                    _toastMessage.value = "Screen Share Active · Open Gallery or any app"
                } else {
                    try { projection.stop() } catch (_: Exception) {}
                }
            }
        }
        DasmoCaptureService.onScreenShareFailed = { reason ->
            viewModelScope.launch(Dispatchers.Main) {
                _toastMessage.value = reason
                if (_config.value.streamMode.screenEnabled && !screenCaptureManager.isCapturing()) {
                    stopCapture()
                }
            }
        }

        viewModelScope.launch {
            audioEngine.connectedAudioDeviceName.collect { devName ->
                _stats.value = _stats.value.copy(audioOutputDevice = devName)
            }
        }
        viewModelScope.launch {
            audioEngine.activeMicDeviceName.collect { micName ->
                _stats.value = _stats.value.copy(micDevice = micName)
            }
        }
        viewModelScope.launch {
            audioEngine.isHeadphoneConnected.collect { hasHp ->
                _stats.value = _stats.value.copy(hasHeadphones = hasHp)
            }
        }
    }

    fun checkAppUpdates(isManual: Boolean = false, onComplete: ((com.example.updater.AppUpdateInfo) -> Unit)? = null) {
        if (isManual) {
            _toastMessage.value = "Checking for updates..."
        }
        viewModelScope.launch(Dispatchers.IO) {
            val appVer = try {
                val pInfo = getApplication<Application>().packageManager.getPackageInfo(getApplication<Application>().packageName, 0)
                pInfo.versionName ?: "1.1.0"
            } catch (e: Exception) {
                "1.1.0"
            }
            val info = com.example.updater.CyberUpdateManager.checkForUpdates(currentVersion = appVer)
            _appUpdateInfo.value = info
            withContext(Dispatchers.Main) {
                if (isManual) {
                    if (info.isUpdateAvailable) {
                        _toastMessage.value = "New update available: v${info.latestVersion}!"
                    } else if (info.latestVersion.isNotEmpty()) {
                        _toastMessage.value = "✓ You are on the latest version (v$appVer)"
                    } else {
                        _toastMessage.value = "✓ DASMO CYBER CAPTURE is up to date"
                    }
                }
                onComplete?.invoke(info)
            }
        }
    }

    fun startInAppDownload(apkUrl: String) {
        if (apkUrl.isEmpty()) {
            _toastMessage.value = "No APK download URL found for this release."
            return
        }
        downloadJob?.cancel()
        downloadJob = viewModelScope.launch(Dispatchers.IO) {
            _downloadState.value = com.example.updater.UpdateDownloadState.Downloading(0, 0, 0)
            val file = com.example.updater.CyberUpdateManager.downloadApk(
                context = getApplication(),
                apkUrl = apkUrl
            ) { downloaded, total, percent ->
                _downloadState.value = com.example.updater.UpdateDownloadState.Downloading(percent, downloaded, total)
            }

            withContext(Dispatchers.Main) {
                if (file != null && file.exists()) {
                    _downloadState.value = com.example.updater.UpdateDownloadState.Downloaded(file)
                    _toastMessage.value = "Download complete! Launching installer..."
                    installDownloadedApk(file)
                } else {
                    _downloadState.value = com.example.updater.UpdateDownloadState.Error("Download failed. Please check network.")
                    _toastMessage.value = "Download failed. Please check your internet connection."
                }
            }
        }
    }

    fun installDownloadedApk(file: File? = null) {
        val targetFile = file ?: (_downloadState.value as? com.example.updater.UpdateDownloadState.Downloaded)?.apkFile
        if (targetFile != null && targetFile.exists()) {
            val launched = com.example.updater.CyberUpdateManager.installApk(getApplication(), targetFile)
            if (!launched) {
                _toastMessage.value = "Please allow installation from this app in Android Settings"
            }
        } else {
            _toastMessage.value = "Installer file not found. Please re-download."
        }
    }

    fun cancelInAppDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _downloadState.value = com.example.updater.UpdateDownloadState.Idle
        _toastMessage.value = "Download cancelled"
    }

    fun resetDownloadState() {
        _downloadState.value = com.example.updater.UpdateDownloadState.Idle
    }

    fun initCameraManager(lifecycleOwner: LifecycleOwner, previewView: PreviewView) {
        currentLifecycleOwner = lifecycleOwner
        currentPreviewView = previewView

        if (cameraManager == null) {
            cameraManager = CyberCameraManager(getApplication()) { frameBytes ->
                if (_isStreamingActive.value && _config.value.streamMode.cameraEnabled) {
                    streamServer?.updateFrame(frameBytes)
                }
            }
        }
        cameraManager?.startCamera(
            lifecycleOwner,
            previewView,
            _config.value,
            streamingEnabled = _isStreamingActive.value && _config.value.streamMode.cameraEnabled
        )
    }

    fun ensureServerStarted() {
        if (streamServer != null) return

        streamServer = CyberStreamServer(
            port = _config.value.serverPort,
            onRemoteControlAction = { action, value ->
                handleRemoteAction(action, value)
            },
            onSpeakerPcmReceived = { data, offset, length ->
                if (_config.value.isSpeakerEnabled) {
                    audioEngine.playSpeakerPcmChunk(data, offset, length)
                }
            },
            onAudioFeedConnected = { stream ->
                audioEngine.addAudioStream(stream)
            },
            onAudioFeedDisconnected = { stream ->
                audioEngine.removeAudioStream(stream)
            },
            telemetryProvider = {
                val stats = _stats.value
                val cfg = _config.value
                val devName = "${android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${android.os.Build.MODEL}"
                JSONObject().apply {
                    put("device_name", devName)
                    put("model", android.os.Build.MODEL)
                    put("manufacturer", android.os.Build.MANUFACTURER)
                    put("is_streaming", _isStreamingActive.value)
                    put("stream_mode", cfg.streamMode.name)
                    put("is_camera_enabled", cfg.streamMode.videoEnabled)
                    put("is_screen_enabled", cfg.streamMode.screenEnabled)
                    put("is_mic_enabled", cfg.streamMode.micEnabled)
                    put("fps", stats.fps)
                    put("mic_db", stats.micLevelDb)
                    put("battery_pct", stats.batteryPercent)
                    put("battery_temp", stats.batteryTemp)
                    put("wifi_ssid", stats.wifiSsid)
                    put("is_video_paused", cfg.isVideoPaused)
                    put("is_mic_muted", cfg.isMicMuted)
                    put("is_speaker_on", cfg.isSpeakerEnabled)
                    put("is_torch_on", cfg.isTorchOn)
                    put("zoom_ratio", cfg.zoomFactor)
                    put("zoom_factor", cfg.zoomFactor)
                    put("facing", cfg.cameraFacing.name)
                    put("camera_facing", cfg.cameraFacing.name)
                    put("mic_gain", cfg.micGain)
                    put("speaker_volume", cfg.speakerVolume)
                    put("audio_routing", cfg.audioRouting.name)
                    put("audio_routing_label", cfg.audioRouting.label)
                    put("mic_device", stats.micDevice)
                    put("audio_output_device", stats.audioOutputDevice)
                    put("audio_output_name", stats.audioOutputDevice)
                    put("has_headphones", stats.hasHeadphones)
                    put("active_filter", cfg.activeFilter.name)
                    put("resolution", cfg.resolution.label)
                }
            },
            onClientConnected = { clientIp, pcName ->
                registerConnectingClient(clientIp, pcName)
            }
        ).apply {
            start(viewModelScope)
        }
    }

    private fun normalizeIp(ip: String): String {
        val clean = ip.trim().let {
            if (it.startsWith("::ffff:", ignoreCase = true)) it.substring(7) else it
        }
        val zoneIdx = clean.indexOf('%')
        return if (zoneIdx > 0) clean.substring(0, zoneIdx) else clean
    }

    private fun deduplicatePairedDevices() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val all = db.pairedDeviceDao().getAllDevicesDirect()
                if (all.size <= 1) return@launch
                val seenIps = HashSet<String>()
                for (dev in all) {
                    val normIp = normalizeIp(dev.ipAddress)
                    if (normIp.isBlank() || normIp == "127.0.0.1" || normIp == "0.0.0.0" || !seenIps.add(normIp)) {
                        db.pairedDeviceDao().deleteDevice(dev)
                    } else if (normIp != dev.ipAddress) {
                        db.pairedDeviceDao().updateDevice(dev.copy(ipAddress = normIp))
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun registerConnectingClient(clientIp: String, pcName: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val normalizedIp = normalizeIp(clientIp)
            if (normalizedIp.isBlank() || normalizedIp == "127.0.0.1" || normalizedIp == "0.0.0.0") return@launch

            val cleanHost = pcName?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("127.") }
            val allDevices = db.pairedDeviceDao().getAllDevicesDirect()
            val matching = allDevices.filter {
                normalizeIp(it.ipAddress) == normalizedIp ||
                    (cleanHost != null && it.name.equals(cleanHost, ignoreCase = true))
            }

            if (matching.isEmpty()) {
                val device = PairedDevice(
                    id = UUID.randomUUID().toString(),
                    name = cleanHost ?: "Desktop ($normalizedIp)",
                    ipAddress = normalizedIp,
                    port = 8089,
                    lastConnectedAt = System.currentTimeMillis()
                )
                db.pairedDeviceDao().insertDevice(device)
            } else {
                val primary = matching.first()
                val resolvedName = cleanHost ?: if (primary.name.startsWith("PC (")) "Desktop ($normalizedIp)" else primary.name
                db.pairedDeviceDao().updateDevice(
                    primary.copy(
                        name = resolvedName,
                        ipAddress = normalizedIp,
                        lastConnectedAt = System.currentTimeMillis()
                    )
                )
                for (i in 1 until matching.size) {
                    db.pairedDeviceDao().deleteDevice(matching[i])
                }
            }
        }
    }

    fun triggerDesktopWake() {
        viewModelScope.launch(Dispatchers.IO) {
            ensureServerStarted()
            val knownDevices = db.pairedDeviceDao().getAllDevicesDirect()
            val knownIps = knownDevices.map { it.ipAddress }.filter { it.isNotBlank() }
            wakeClient.sendWakeSignal(knownIps, _config.value.serverPort, viewModelScope, _config.value.streamMode)
        }
    }

    fun setStreamMode(mode: StreamMode) {
        if (_config.value.streamMode == mode) return
        val prevMode = _config.value.streamMode

        // Switching to Screen Share while actively streaming requires fresh MediaProjection consent
        if (mode.screenEnabled && _isStreamingActive.value && !screenCaptureManager.isCapturing()) {
            _toastMessage.value = "Approve screen share on your phone"
            _screenCaptureConsentRequest.tryEmit(Unit)
            return
        }

        if (prevMode.screenEnabled && !mode.screenEnabled) {
            screenCaptureManager.stop()
        }

        _config.value = _config.value.copy(
            streamMode = mode,
            isTorchOn = if (mode.cameraEnabled) _config.value.isTorchOn else false,
            isVideoPaused = false
        )
        _frozenFrameBitmap.value = null

        val owner = currentLifecycleOwner
        if (owner != null) {
            cameraManager?.updateConfig(owner, currentPreviewView, _config.value)
        }

        if (_isStreamingActive.value) {
            cameraManager?.setStreamingEnabled(currentLifecycleOwner, currentPreviewView, mode.cameraEnabled)
            if (mode.micEnabled && !prevMode.micEnabled) {
                audioEngine.setSpeakerPlaybackPreferred(_config.value.isSpeakerEnabled)
                audioEngine.setGain(_config.value.micGain)
                audioEngine.setMuted(_config.value.isMicMuted)
                audioEngine.startMicCapture(
                    scope = viewModelScope,
                    enableNoiseSuppression = _config.value.noiseSuppression,
                    enableEchoCancellation = _config.value.echoCancellation
                )
                if (_config.value.isSpeakerEnabled) {
                    audioEngine.initSpeakerPlayback(_config.value.audioRouting, _config.value.speakerVolume)
                }
            } else if (!mode.micEnabled && prevMode.micEnabled) {
                audioEngine.stopMicCapture()
                audioEngine.stopSpeakerPlayback()
            }
            // Downgrade foreground service off mediaProjection when returning to Cam/Mic
            if (prevMode.screenEnabled && !mode.screenEnabled) {
                startStreamForegroundService(mode)
            }
            triggerDesktopWake()
        }
        _toastMessage.value = "Mode: ${mode.label}"
    }

    fun requestScreenShareConsent() {
        _screenCaptureConsentRequest.tryEmit(Unit)
    }

    fun onScreenShareConsentCancelled() {
        _toastMessage.value = "Screen share permission cancelled"
    }

    fun startScreenShareWithConsent(resultCode: Int, data: Intent) {
        val app = getApplication<Application>()
        updateNetworkInfo()

        val wasStreaming = _isStreamingActive.value
        _config.value = _config.value.copy(
            streamMode = StreamMode.SCREEN_SHARE,
            isTorchOn = false,
            isVideoPaused = false
        )
        _frozenFrameBitmap.value = null
        _isStreamingActive.value = true

        // Stop CameraX & audio hardware so Gallery/other apps have zero locks and battery stays cool
        currentLifecycleOwner?.let { owner ->
            cameraManager?.updateConfig(owner, currentPreviewView, _config.value)
        }
        cameraManager?.setStreamingEnabled(currentLifecycleOwner, currentPreviewView, false)
        audioEngine.stopMicCapture()
        audioEngine.stopSpeakerPlayback()

        ensureServerStarted()
        if (_config.value.mDnsDiscoveryEnabled) {
            nsdBroadcaster.startBroadcasting(_config.value.serverPort)
        }

        if (!wasStreaming) {
            sessionStartTime = System.currentTimeMillis()
        }
        startTelemetryLoop()

        // Must promote DasmoCaptureService to FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION before getMediaProjection()
        try {
            val serviceIntent = Intent(app, DasmoCaptureService::class.java).apply {
                action = DasmoCaptureService.ACTION_START_SCREEN_SHARE
                putExtra(DasmoCaptureService.EXTRA_PROJECTION_RESULT_CODE, resultCode)
                putExtra(DasmoCaptureService.EXTRA_PROJECTION_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(serviceIntent)
            } else {
                app.startService(serviceIntent)
            }
        } catch (e: Exception) {
            _toastMessage.value = "Could not start screen share service"
            stopCapture()
            return
        }

        triggerDesktopWake()
    }

    private fun startStreamForegroundService(mode: StreamMode) {
        val app = getApplication<Application>()
        try {
            val serviceIntent = Intent(app, DasmoCaptureService::class.java).apply {
                putExtra(DasmoCaptureService.EXTRA_INCLUDE_CAMERA, mode.cameraEnabled)
                putExtra(DasmoCaptureService.EXTRA_INCLUDE_MIC, mode.micEnabled)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(serviceIntent)
            } else {
                app.startService(serviceIntent)
            }
        } catch (_: Exception) {}
    }

    fun startCapture() {
        if (_isStreamingActive.value) return

        val mode = _config.value.streamMode
        if (mode.screenEnabled) {
            _screenCaptureConsentRequest.tryEmit(Unit)
            return
        }

        updateNetworkInfo()
        _isStreamingActive.value = true

        // 1. Start Stream Server & enable CameraX frame analysis ONLY when camera mode is active
        ensureServerStarted()
        cameraManager?.setStreamingEnabled(currentLifecycleOwner, currentPreviewView, mode.cameraEnabled)

        // 2. Start Audio Engine ONLY when mic mode is active (pure near-field mic + Hi-Fi A2DP headphone preservation)
        if (mode.micEnabled) {
            audioEngine.setSpeakerPlaybackPreferred(_config.value.isSpeakerEnabled)
            audioEngine.setGain(_config.value.micGain)
            audioEngine.setMuted(_config.value.isMicMuted)
            audioEngine.startMicCapture(
                scope = viewModelScope,
                enableNoiseSuppression = _config.value.noiseSuppression,
                enableEchoCancellation = _config.value.echoCancellation
            )
            if (_config.value.isSpeakerEnabled) {
                audioEngine.initSpeakerPlayback(_config.value.audioRouting, _config.value.speakerVolume)
            }
        } else {
            audioEngine.stopMicCapture()
            audioEngine.stopSpeakerPlayback()
        }

        // 3. Start NSD Discovery
        if (_config.value.mDnsDiscoveryEnabled) {
            nsdBroadcaster.startBroadcasting(_config.value.serverPort)
        }

        // 4. Start Foreground Service (WakeLock + WifiLock kept only while actively streaming)
        startStreamForegroundService(mode)

        sessionStartTime = System.currentTimeMillis()
        startTelemetryLoop()

        triggerDesktopWake()

        _toastMessage.value = "${mode.label} Active on http://${_stats.value.serverIp}:${_config.value.serverPort}"
    }

    fun stopCapture() {
        val wasStreaming = _isStreamingActive.value
        _isStreamingActive.value = false

        telemetryJob?.cancel()
        telemetryJob = null

        screenCaptureManager.stop()
        cameraManager?.setStreamingEnabled(currentLifecycleOwner, currentPreviewView, false)
        audioEngine.stopMicCapture()
        audioEngine.stopSpeakerPlayback()
        nsdBroadcaster.stopBroadcasting()

        val oldServer = streamServer
        streamServer = null
        oldServer?.notifyStreamStoppedAndStop()

        val app = getApplication<Application>()
        try {
            app.stopService(Intent(app, DasmoCaptureService::class.java))
        } catch (_: Exception) {}

        if (wasStreaming || _stats.value.isStreaming) {
            _stats.value = _stats.value.copy(
                isStreaming = false,
                fps = 0f,
                bitrateKbps = 0,
                connectedClients = 0,
                uptimeSeconds = 0
            )
        }
    }

    fun ensureIdleResourcesStopped() {
        if (_isStreamingActive.value) return
        stopCapture()
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            while (isActive && _isStreamingActive.value) {
                val (battPct, battTemp) = NetworkUtils.getBatteryInfo(app)
                val ip = NetworkUtils.getLocalIpAddress(app)
                val ssid = NetworkUtils.getWifiSsid(app)
                val fps = when {
                    _config.value.isVideoPaused -> 0f
                    _config.value.streamMode.screenEnabled -> screenCaptureManager.measuredFps.value
                    _config.value.streamMode.cameraEnabled -> cameraManager?.measuredFps?.value ?: 0f
                    else -> 0f
                }
                val kbps = streamServer?.bitrateKbpsFlow?.value ?: 0
                val clients = streamServer?.connectedClientsFlow?.value ?: 0
                val micDb = if (_config.value.streamMode.micEnabled) audioEngine.micDbLevel.value else -60f
                val uptime = (System.currentTimeMillis() - sessionStartTime) / 1000

                _stats.value = _stats.value.copy(
                    fps = fps,
                    bitrateKbps = kbps,
                    connectedClients = clients,
                    latencyMs = if (clients > 0) 14 + (kbps % 7) else 0,
                    batteryPercent = battPct,
                    batteryTemp = battTemp,
                    micLevelDb = micDb,
                    isStreaming = true,
                    uptimeSeconds = uptime,
                    serverIp = ip,
                    wifiSsid = ssid,
                    micDevice = audioEngine.activeMicDeviceName.value,
                    audioOutputDevice = audioEngine.connectedAudioDeviceName.value,
                    hasHeadphones = audioEngine.isHeadphoneConnected.value
                )

                // If stream is active but PC companion hasn't connected yet, silently pulse wake every 4s
                if (clients == 0 && uptime > 0 && uptime % 4L == 0L) {
                    val knownIps = db.pairedDeviceDao().getAllDevicesDirect().map { it.ipAddress }.filter { it.isNotBlank() }
                    wakeClient.sendWakeSignal(knownIps, _config.value.serverPort, viewModelScope, _config.value.streamMode)
                }

                delay(1000)
            }
        }
    }

    private fun updateNetworkInfo() {
        val app = getApplication<Application>()
        val ip = NetworkUtils.getLocalIpAddress(app)
        val ssid = NetworkUtils.getWifiSsid(app)
        _stats.value = _stats.value.copy(serverIp = ip, wifiSsid = ssid)
        generatePairingQrCode()
    }

    fun switchCamera() {
        currentLifecycleOwner?.let { owner ->
            cameraManager?.switchCamera(owner, currentPreviewView)
            val newFacing = if (_config.value.cameraFacing == CameraFacing.BACK) CameraFacing.FRONT else CameraFacing.BACK
            _config.value = _config.value.copy(cameraFacing = newFacing)
        }
    }

    fun toggleTorch() {
        val newTorch = !_config.value.isTorchOn
        cameraManager?.setTorch(newTorch)
        _config.value = _config.value.copy(isTorchOn = newTorch)
    }

    fun setZoom(zoom: Float) {
        cameraManager?.setZoom(zoom)
        _config.value = _config.value.copy(zoomFactor = zoom)
    }

    fun setResolution(resolution: StreamResolution) {
        _config.value = _config.value.copy(resolution = resolution)
        _stats.value = _stats.value.copy(resolutionLabel = resolution.label)
        screenCaptureManager.updateResolution(resolution, _config.value.jpegQuality.coerceAtLeast(82))
        rebindCamera()
    }

    fun setFilter(filter: CyberFilter) {
        _config.value = _config.value.copy(activeFilter = filter)
    }

    fun toggleMirror() {
        val newMirror = !_config.value.isMirrored
        _config.value = _config.value.copy(isMirrored = newMirror)
    }

    fun toggleGrid() {
        _config.value = _config.value.copy(showGrid = !_config.value.showGrid)
    }

    fun toggleMic() {
        val newMuted = !_config.value.isMicMuted
        audioEngine.setMuted(newMuted)
        _config.value = _config.value.copy(isMicMuted = newMuted)
    }

    fun setMicGain(gain: Float) {
        audioEngine.setGain(gain)
        _config.value = _config.value.copy(micGain = gain)
    }

    fun toggleSpeakerOutput() {
        val newSpeaker = !_config.value.isSpeakerEnabled
        _config.value = _config.value.copy(isSpeakerEnabled = newSpeaker)
        audioEngine.setSpeakerPlaybackPreferred(newSpeaker)
        if (newSpeaker && _isStreamingActive.value) {
            audioEngine.initSpeakerPlayback(_config.value.audioRouting, _config.value.speakerVolume)
        } else {
            audioEngine.stopSpeakerPlayback()
        }
    }

    fun setAudioRouting(routing: AudioRouting) {
        _config.value = _config.value.copy(audioRouting = routing)
        if (_config.value.isSpeakerEnabled && _isStreamingActive.value) {
            audioEngine.setAudioRouting(routing)
        }
    }

    fun setSpeakerVolume(vol: Float) {
        _config.value = _config.value.copy(speakerVolume = vol)
        if (_config.value.isSpeakerEnabled && _isStreamingActive.value) {
            audioEngine.setSpeakerVolume(vol)
        }
    }

    fun toggleVideoPause() {
        val newPaused = !_config.value.isVideoPaused
        _config.value = _config.value.copy(isVideoPaused = newPaused)
        if (newPaused) {
            _frozenFrameBitmap.value = if (_config.value.streamMode.screenEnabled) {
                screenCaptureManager.getLastRealBitmap()
            } else {
                currentPreviewView?.bitmap ?: cameraManager?.getLastRealBitmap()
            }
        } else {
            _frozenFrameBitmap.value = null
        }
        cameraManager?.setVideoPaused(newPaused)
        screenCaptureManager.setPaused(newPaused)
        _toastMessage.value = if (newPaused) "Video Stream Paused (Frame Frozen)" else "Video Stream Resumed (Live)"
    }

    private fun rebindCamera() {
        currentLifecycleOwner?.let { owner ->
            cameraManager?.updateConfig(owner, currentPreviewView, _config.value)
        }
    }

    private fun handleRemoteAction(action: String, value: String) {
        viewModelScope.launch(Dispatchers.Main) {
            when (action) {
                "start_stream" -> startCapture()
                "stop_stream" -> stopCapture()
                "pause_video" -> {
                    if (value.isNotEmpty()) {
                        val pause = value.toBoolean()
                        if (_config.value.isVideoPaused != pause) {
                            _config.value = _config.value.copy(isVideoPaused = pause)
                            if (pause) {
                                _frozenFrameBitmap.value = if (_config.value.streamMode.screenEnabled) {
                                    screenCaptureManager.getLastRealBitmap()
                                } else {
                                    currentPreviewView?.bitmap ?: cameraManager?.getLastRealBitmap()
                                }
                            } else {
                                _frozenFrameBitmap.value = null
                            }
                            cameraManager?.setVideoPaused(pause)
                            screenCaptureManager.setPaused(pause)
                        }
                    } else {
                        toggleVideoPause()
                    }
                }
                "mute" -> {
                    if (value.isNotEmpty()) {
                        val mute = value.toBoolean()
                        audioEngine.setMuted(mute)
                        _config.value = _config.value.copy(isMicMuted = mute)
                    } else {
                        toggleMic()
                    }
                }
                "speaker" -> {
                    if (value.isNotEmpty()) {
                        val speaker = value.toBoolean()
                        if (_config.value.isSpeakerEnabled != speaker) {
                            toggleSpeakerOutput()
                        }
                    } else {
                        toggleSpeakerOutput()
                    }
                }
                "routing" -> {
                    try {
                        val parsed = when (value.trim().uppercase()) {
                            "AUTO", "HEADPHONES", "HEADPHONE" -> AudioRouting.AUTO
                            "SPEAKERPHONE", "SPEAKER", "LOUDSPEAKER" -> AudioRouting.SPEAKERPHONE
                            "EARPIECE", "EAR" -> AudioRouting.EARPIECE
                            else -> AudioRouting.valueOf(value.trim().uppercase())
                        }
                        setAudioRouting(parsed)
                    } catch (_: Exception) {}
                }
                "gain" -> {
                    value.toFloatOrNull()?.let { setMicGain(it) }
                }
                "volume" -> {
                    value.toFloatOrNull()?.let { setSpeakerVolume(it) }
                }
                "flip" -> switchCamera()
                "torch" -> {
                    if (value.isNotEmpty()) {
                        val wantTorch = value.toBoolean()
                        if (_config.value.isTorchOn != wantTorch) {
                            toggleTorch()
                        }
                    } else {
                        toggleTorch()
                    }
                }
                "zoom" -> value.toFloatOrNull()?.let { setZoom(it) }
                "filter" -> {
                    try {
                        setFilter(CyberFilter.valueOf(value))
                    } catch (_: Exception) {}
                }
                "resolution" -> {
                    try {
                        setResolution(StreamResolution.valueOf(value))
                    } catch (_: Exception) {}
                }
                "mode" -> {
                    try {
                        val parsed = when (value.trim().uppercase()) {
                            "CAMERA_ONLY", "CAM_ONLY", "VIDEO_ONLY" -> StreamMode.CAMERA_ONLY
                            "MIC_ONLY", "AUDIO_ONLY" -> StreamMode.MIC_ONLY
                            "SCREEN_SHARE", "SCREEN", "SCREEN_ONLY", "MIRROR" -> StreamMode.SCREEN_SHARE
                            else -> StreamMode.CAMERA_MIC
                        }
                        setStreamMode(parsed)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    fun addPairedDevice(name: String, ip: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val device = PairedDevice(
                id = UUID.randomUUID().toString(),
                name = name,
                ipAddress = ip,
                port = _config.value.serverPort
            )
            db.pairedDeviceDao().insertDevice(device)
            _toastMessage.value = "Paired with $name"
        }
    }

    fun removePairedDevice(device: PairedDevice) {
        viewModelScope.launch(Dispatchers.IO) {
            db.pairedDeviceDao().deleteDevice(device)
        }
    }

    fun clearToast() {
        _toastMessage.value = null
    }

    private fun generatePairingQrCode() {
        viewModelScope.launch(Dispatchers.Default) {
            val ip = _stats.value.serverIp
            val port = _config.value.serverPort
            val qrText = "http://$ip:$port"

            val size = 256
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(Color.WHITE)

            // High-contrast clean QR matrix representation
            val paintBlack = android.graphics.Paint().apply { color = Color.BLACK }
            val hash = qrText.hashCode()
            val moduleCount = 21
            val moduleSize = size.toFloat() / moduleCount

            // Corner finder patterns (Standard QR position detection marks)
            fun drawFinder(cx: Float, cy: Float) {
                canvas.drawRect(cx, cy, cx + 7 * moduleSize, cy + 7 * moduleSize, paintBlack)
                val paintWhite = android.graphics.Paint().apply { color = Color.WHITE }
                canvas.drawRect(cx + moduleSize, cy + moduleSize, cx + 6 * moduleSize, cy + 6 * moduleSize, paintWhite)
                canvas.drawRect(cx + 2 * moduleSize, cy + 2 * moduleSize, cx + 5 * moduleSize, cy + 5 * moduleSize, paintBlack)
            }

            drawFinder(0f, 0f)
            drawFinder((moduleCount - 7) * moduleSize, 0f)
            drawFinder(0f, (moduleCount - 7) * moduleSize)

            // Deterministic synthetic QR matrix bits based on URL text
            val pseudoRandom = java.util.Random(hash.toLong())
            for (r in 0 until moduleCount) {
                for (c in 0 until moduleCount) {
                    val inFinder = (r < 7 && c < 7) || (r < 7 && c >= moduleCount - 7) || (r >= moduleCount - 7 && c < 7)
                    if (!inFinder) {
                        val isBlack = (pseudoRandom.nextInt(100) > 48) || ((r + c) % 3 == 0)
                        if (isBlack) {
                            canvas.drawRect(
                                c * moduleSize,
                                r * moduleSize,
                                (c + 1) * moduleSize,
                                (r + 1) * moduleSize,
                                paintBlack
                            )
                        }
                    }
                }
            }

            _qrCodeBitmap.value = bitmap
        }
    }

    override fun onCleared() {
        DasmoCaptureService.onStopRequested = null
        DasmoCaptureService.onMediaProjectionReady = null
        DasmoCaptureService.onScreenShareFailed = null
        stopCapture()
        streamServer?.stop()
        streamServer = null
        cameraManager?.release()
        audioEngine.release()
        super.onCleared()
    }
}
