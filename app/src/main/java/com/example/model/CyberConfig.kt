package com.example.model

enum class CyberFilter(val displayName: String, val description: String) {
    NONE("Raw Feed", "Pure uncompressed sensor feed"),
    CYBER_HUD("Cyber HUD", "Sci-fi tactical targeting crosshair & telemetry overlay"),
    MATRIX_RAIN("Matrix Stream", "Cascading cyber digital rain data stream"),
    CHROMA_GREEN("Chroma Green", "Virtual green-screen backdrop for OBS compositing"),
    NIGHT_VISION("Night Thermal", "High-contrast phosphor green cyber night vision"),
    MONOKAI_CYBER("Cyber Neon", "Electric cyan & neon magenta high-pass grading"),
    STUDIO_WARM("Studio Glow", "Soft studio key-light beauty warmth"),
    BLUR_SIM("Privacy Blur", "Gaussian privacy blur background simulation"),
    GLITCH_EFFECT("Cyber Glitch", "Vaporwave digital sync scanline distortion")
}

enum class CameraFacing {
    BACK,
    FRONT
}

enum class StreamResolution(val label: String, val width: Int, val height: Int, val desc: String) {
    SD_480P("480p SD", 640, 480, "Low bandwidth / 60 FPS Ultra Power Saver"),
    HD_720P("720p HD", 1280, 720, "Optimal 60 FPS Ultra-Smooth (Recommended)"),
    FHD_1080P("1080p FHD", 1920, 1080, "Crisp high-definition pro stream (Up to 60 FPS)"),
    UHD_4K("4K UHD", 3840, 2160, "Maximum optical sensor detail (30 FPS)")
}

enum class AudioRouting(val label: String) {
    AUTO("Auto / Headphones"),
    SPEAKERPHONE("Phone Loudspeaker"),
    EARPIECE("Private Earpiece")
}

enum class StreamMode(
    val label: String,
    val cameraEnabled: Boolean,
    val micEnabled: Boolean,
    val screenEnabled: Boolean = false
) {
    CAMERA_MIC("Cam+Mic", true, true, false),
    CAMERA_ONLY("Cam", true, false, false),
    MIC_ONLY("Mic", false, true, false),
    SCREEN_SHARE("Screen", false, false, true);

    val videoEnabled: Boolean
        get() = cameraEnabled || screenEnabled
}

data class CyberStreamStats(
    val fps: Float = 0f,
    val bitrateKbps: Int = 0,
    val connectedClients: Int = 0,
    val bytesSent: Long = 0,
    val latencyMs: Int = 18,
    val resolutionLabel: String = "720p HD",
    val uptimeSeconds: Long = 0,
    val batteryPercent: Int = 100,
    val batteryTemp: Float = 32.0f,
    val micLevelDb: Float = -60f,
    val isStreaming: Boolean = false,
    val wifiSsid: String = "Wi-Fi LAN",
    val serverIp: String = "127.0.0.1",
    val serverPort: Int = 8080,
    val micDevice: String = "Phone Mic",
    val audioOutputDevice: String = "Phone Speaker",
    val hasHeadphones: Boolean = false
)

data class CyberConfig(
    val streamMode: StreamMode = StreamMode.CAMERA_MIC,
    val resolution: StreamResolution = StreamResolution.HD_720P,
    val targetFps: Int = 60,
    val cameraFacing: CameraFacing = CameraFacing.BACK,
    val isTorchOn: Boolean = false,
    val zoomFactor: Float = 1.0f,
    val isMirrored: Boolean = false,
    val isVideoPaused: Boolean = false,
    val activeFilter: CyberFilter = CyberFilter.NONE,
    val showGrid: Boolean = true,
    val showTargetReticle: Boolean = false,
    
    // Audio capture settings (Phone Mic -> PC Input)
    val isMicMuted: Boolean = false,
    val micGain: Float = 1.0f,
    val noiseSuppression: Boolean = false,
    val echoCancellation: Boolean = false,
    
    // Audio receiver (PC Call Audio -> Phone Speaker Output)
    val isSpeakerEnabled: Boolean = true,
    val speakerVolume: Float = 0.85f,
    val audioRouting: AudioRouting = AudioRouting.AUTO,
    
    // Network & Server
    val serverPort: Int = 8080,
    val isKeepScreenOn: Boolean = true,
    val isWakeLockEnabled: Boolean = true,
    val autoStartCapture: Boolean = false,
    val mDnsDiscoveryEnabled: Boolean = true,
    val jpegQuality: Int = 70
)
