package com.example.ui.components

import android.content.Intent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.model.CameraFacing
import com.example.model.CyberConfig
import com.example.model.CyberFilter
import com.example.model.CyberStreamStats
import com.example.ui.theme.SuperBorderSoft
import com.example.ui.theme.SuperCanvas
import com.example.ui.theme.SuperTextPrimary
import com.example.ui.theme.SuperTextSecondary
import com.example.ui.theme.SwiggyOrange
import com.example.ui.theme.UberBlue
import com.example.ui.theme.UberEmerald
import com.example.viewmodel.CyberCaptureViewModel
import java.util.Locale

@Composable
fun CyberViewfinder(
    viewModel: CyberCaptureViewModel,
    config: CyberConfig,
    stats: CyberStreamStats,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val frozenBitmap by viewModel.frozenFrameBitmap.collectAsState()
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    val stageBorder = when {
        config.isVideoPaused -> SwiggyOrange.copy(alpha = 0.65f)
        stats.isStreaming && stats.connectedClients > 0 -> UberEmerald.copy(alpha = 0.5f)
        stats.isStreaming -> UberBlue.copy(alpha = 0.55f)
        else -> SuperBorderSoft
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(24.dp))
            .background(SuperCanvas)
            .border(1.dp, stageBorder, RoundedCornerShape(24.dp))
            .testTag("cyber_viewfinder_container")
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ ->
                    val newZoom = (config.zoomFactor * zoom).coerceIn(1.0f, 8.0f)
                    viewModel.setZoom(newZoom)
                }
            }
    ) {
        // Real Hardware CameraX Feed (only rendered when Camera is enabled; unbounds cleanly in Screen-Share & Mic-Only modes)
        if (config.streamMode.cameraEnabled) {
            AndroidView(
                factory = {
                    viewModel.initCameraManager(lifecycleOwner, previewView)
                    previewView
                },
                update = { view ->
                    view.visibility = if (config.isVideoPaused) android.view.View.INVISIBLE else android.view.View.VISIBLE
                },
                modifier = Modifier.fillMaxSize()
            )
        } else if (config.streamMode.screenEnabled) {
            val screenAccent = Color(0xFF9C6BFF)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(SuperCanvas)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(if (stats.isStreaming) screenAccent.copy(alpha = 0.2f) else UberBlue.copy(alpha = 0.14f))
                            .border(
                                1.dp,
                                if (stats.isStreaming) screenAccent.copy(alpha = 0.55f) else UberBlue.copy(alpha = 0.4f),
                                CircleShape
                            )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ScreenShare,
                            contentDescription = "Phone Screen Mirror",
                            tint = if (stats.isStreaming) screenAccent else UberBlue,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    Text(
                        text = if (stats.isStreaming) "Phone Screen Mirror Active" else "Phone Screen Mirror Ready",
                        color = SuperTextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (stats.isStreaming) {
                            "Open Gallery, Photos, or any app — whatever is on your screen streams to your PC as the camera."
                        } else {
                            "Tap Start Screen Share below, allow capture, then open Gallery to show any photo to your PC."
                        },
                        color = SuperTextSecondary,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = {
                            try {
                                val galleryIntent = Intent(Intent.ACTION_MAIN).apply {
                                    addCategory(Intent.CATEGORY_APP_GALLERY)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(galleryIntent)
                            } catch (_: Exception) {
                                try {
                                    val fallback = Intent(Intent.ACTION_VIEW).apply {
                                        type = "image/*"
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(fallback)
                                } catch (_: Exception) {}
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = screenAccent,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.testTag("btn_open_gallery_mirror")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PhotoLibrary,
                            contentDescription = "Open Gallery",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Open Gallery / Photos",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        } else {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(SuperCanvas)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(if (stats.isStreaming) UberEmerald.copy(alpha = 0.16f) else UberBlue.copy(alpha = 0.14f))
                            .border(
                                1.dp,
                                if (stats.isStreaming) UberEmerald.copy(alpha = 0.45f) else UberBlue.copy(alpha = 0.4f),
                                CircleShape
                            )
                    ) {
                        Icon(
                            imageVector = if (config.isMicMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
                            contentDescription = "Microphone Mode",
                            tint = if (config.isMicMuted) SwiggyOrange else if (stats.isStreaming) UberEmerald else UberBlue,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    Text(
                        text = if (stats.isStreaming) "Mic-Only AirLink Active" else "Mic-Only Mode Ready",
                        color = SuperTextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${stats.micDevice} · 48kHz Low-Latency (Camera Off)",
                        color = SuperTextSecondary,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // Real Camera Frame Freeze (True Video Pause)
        if (config.isVideoPaused) {
            val bmp = frozenBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Frozen Camera Frame",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            }
        }

        // Minimal Photography Grid & Optional Tactical HUD Overlay (camera feed only)
        if (config.streamMode.cameraEnabled) Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            if (config.showGrid) {
                val gridColor = Color.White.copy(alpha = 0.14f)
                val stroke = 0.75.dp.toPx()
                drawLine(gridColor, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = stroke)
                drawLine(gridColor, Offset(2 * w / 3f, 0f), Offset(2 * w / 3f, h), strokeWidth = stroke)
                drawLine(gridColor, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = stroke)
                drawLine(gridColor, Offset(0f, 2 * h / 3f), Offset(w, 2 * h / 3f), strokeWidth = stroke)
            }

            if (config.showTargetReticle || config.activeFilter == CyberFilter.CYBER_HUD) {
                val cx = w / 2f
                val cy = h / 2f
                val reticleRadius = 40.dp.toPx()
                val reticleColor = if (stats.isStreaming) UberEmerald.copy(alpha = 0.65f) else UberBlue.copy(alpha = 0.45f)

                drawCircle(
                    color = reticleColor,
                    radius = reticleRadius,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.25.dp.toPx())
                )
                drawCircle(
                    color = reticleColor,
                    radius = 3.dp.toPx(),
                    center = Offset(cx, cy)
                )

                val pad = 16.dp.toPx()
                val bracketLen = 20.dp.toPx()
                val bStroke = 1.75.dp.toPx()
                drawLine(reticleColor, Offset(pad, pad), Offset(pad + bracketLen, pad), strokeWidth = bStroke)
                drawLine(reticleColor, Offset(pad, pad), Offset(pad, pad + bracketLen), strokeWidth = bStroke)
                drawLine(reticleColor, Offset(w - pad, pad), Offset(w - pad - bracketLen, pad), strokeWidth = bStroke)
                drawLine(reticleColor, Offset(w - pad, pad), Offset(w - pad, pad + bracketLen), strokeWidth = bStroke)
                drawLine(reticleColor, Offset(pad, h - pad), Offset(pad + bracketLen, h - pad), strokeWidth = bStroke)
                drawLine(reticleColor, Offset(pad, h - pad), Offset(pad, h - pad - bracketLen), strokeWidth = bStroke)
                drawLine(reticleColor, Offset(w - pad, h - pad), Offset(w - pad - bracketLen, h - pad), strokeWidth = bStroke)
                drawLine(reticleColor, Offset(w - pad, h - pad), Offset(w - pad, h - pad - bracketLen), strokeWidth = bStroke)
            }
        }

        // Frosted Super-App Top-Left Pill: Quality + Filter
        Surface(
            shape = RoundedCornerShape(100.dp),
            color = Color(0xBD121218),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
                .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(100.dp))
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (stats.isStreaming) UberEmerald else UberBlue)
                )
                Text(
                    text = when {
                        config.streamMode.screenEnabled -> "Phone Screen · ${config.resolution.label}"
                        config.streamMode.cameraEnabled -> config.resolution.label
                        else -> "48kHz Audio"
                    },
                    color = SuperTextPrimary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Default,
                    fontWeight = FontWeight.Bold
                )
                if (config.streamMode.cameraEnabled && config.activeFilter != CyberFilter.NONE) {
                    Text(
                        text = "· ${config.activeFilter.displayName}",
                        color = SwiggyOrange,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Default,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Frosted Top-Right Source Pill
        Surface(
            shape = RoundedCornerShape(100.dp),
            color = Color(0xBD121218),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(12.dp)
                .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(100.dp))
        ) {
            Text(
                text = when {
                    config.streamMode.screenEnabled -> "Screen Mirror"
                    !config.streamMode.cameraEnabled -> "Audio Only"
                    else -> buildString {
                        append(if (config.cameraFacing == CameraFacing.FRONT) "Front Cam" else "Rear Cam")
                        if (config.isMirrored) append(" · Mirror")
                    }
                },
                color = SuperTextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        // Frosted Bottom-Left Live Stream Pill
        Surface(
            shape = RoundedCornerShape(100.dp),
            color = Color(0xC7121218),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(12.dp)
                .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(100.dp))
        ) {
            val statusColor = when {
                config.isVideoPaused -> SwiggyOrange
                stats.isStreaming && stats.connectedClients > 0 -> UberEmerald
                stats.isStreaming -> UberBlue
                else -> SuperTextSecondary
            }
            val statusLabel = when {
                config.streamMode.screenEnabled && config.isVideoPaused -> "Screen Paused · Frozen"
                config.streamMode.screenEnabled && stats.isStreaming && stats.connectedClients > 0 -> "Live · Screen Mirroring to PC"
                config.streamMode.screenEnabled && stats.isStreaming -> "Live · Searching PC (Screen)..."
                config.streamMode.screenEnabled -> "Screen Share · Tap Start"
                !config.streamMode.cameraEnabled && stats.isStreaming && stats.connectedClients > 0 -> "Live · Mic Streaming to PC"
                !config.streamMode.cameraEnabled && stats.isStreaming -> "Live · Searching PC (Mic)..."
                !config.streamMode.cameraEnabled -> "Mic Only · Tap Start Stream"
                config.isVideoPaused -> "Video Paused · Frozen"
                stats.isStreaming && stats.connectedClients > 0 -> "Live · Streaming to PC"
                stats.isStreaming -> "Live · Searching PC..."
                else -> "Ready · Tap Start Stream"
            }
            Text(
                text = statusLabel,
                color = statusColor,
                fontSize = 11.sp,
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
            )
        }

        // Frosted Bottom-Right Zoom Pill
        if (config.zoomFactor > 1.05f) {
            Surface(
                shape = RoundedCornerShape(100.dp),
                color = Color(0xC7121218),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
                    .border(1.dp, UberBlue.copy(alpha = 0.5f), RoundedCornerShape(100.dp))
            ) {
                Text(
                    text = String.format(Locale.US, "%.1fx", config.zoomFactor),
                    color = SuperTextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }
    }
}
