package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.CameraFacing
import com.example.model.CyberConfig
import com.example.model.CyberFilter
import com.example.model.StreamMode
import com.example.ui.theme.SuperBorder
import com.example.ui.theme.SuperBorderSoft
import com.example.ui.theme.SuperCard
import com.example.ui.theme.SuperCardElevated
import com.example.ui.theme.SuperTextPrimary
import com.example.ui.theme.SuperTextSecondary
import com.example.ui.theme.SwiggyOrange
import com.example.ui.theme.UberBlue
import com.example.ui.theme.UberCrimson
import com.example.ui.theme.UberEmerald

@Composable
fun CyberControlDock(
    config: CyberConfig,
    isStreaming: Boolean,
    onStartStopClick: () -> Unit,
    onSwitchCameraClick: () -> Unit,
    onToggleTorchClick: () -> Unit,
    onTogglePauseVideoClick: () -> Unit,
    onToggleMicClick: () -> Unit,
    onToggleSpeakerClick: () -> Unit,
    onOpenFiltersClick: () -> Unit,
    onOpenAudioStudioClick: () -> Unit,
    onOpenQrPortalClick: () -> Unit,
    onOpenSettingsClick: () -> Unit,
    onSelectStreamMode: (StreamMode) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val startButtonBg by animateColorAsState(
        targetValue = if (isStreaming) UberCrimson else UberBlue,
        animationSpec = tween(250),
        label = "btn_bg"
    )

    Surface(
        shape = RoundedCornerShape(26.dp),
        color = SuperCard,
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, SuperBorderSoft, RoundedCornerShape(26.dp))
            .testTag("cyber_control_dock")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Subtle bottom-sheet handle bar (Uber/Swiggy signature)
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(100.dp))
                    .background(SuperBorder)
            )

            // Primary Quick Controls Row (5 hardware tiles)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CyberDockIconButton(
                    icon = if (config.isVideoPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                    label = if (config.isVideoPaused) "Resume" else "Freeze",
                    isActive = config.isVideoPaused,
                    activeColor = SwiggyOrange,
                    testTag = "btn_pause_video",
                    onClick = onTogglePauseVideoClick,
                    modifier = Modifier.weight(1f)
                )

                CyberDockIconButton(
                    icon = if (config.isMicMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
                    label = if (config.isMicMuted) "Muted" else "Mic On",
                    isActive = !config.isMicMuted,
                    activeColor = UberEmerald,
                    inactiveColor = UberCrimson,
                    testTag = "btn_toggle_mic",
                    onClick = onToggleMicClick,
                    modifier = Modifier.weight(1f)
                )

                CyberDockIconButton(
                    icon = if (config.isSpeakerEnabled) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                    label = if (config.isSpeakerEnabled) "Speaker" else "Muted",
                    isActive = config.isSpeakerEnabled,
                    activeColor = UberBlue,
                    testTag = "btn_toggle_speaker",
                    onClick = onToggleSpeakerClick,
                    modifier = Modifier.weight(1f)
                )

                CyberDockIconButton(
                    icon = Icons.Filled.Cameraswitch,
                    label = if (config.cameraFacing == CameraFacing.FRONT) "Front" else "Flip",
                    isActive = config.cameraFacing == CameraFacing.FRONT,
                    activeColor = UberBlue,
                    testTag = "btn_flip_camera",
                    onClick = onSwitchCameraClick,
                    modifier = Modifier.weight(1f)
                )

                CyberDockIconButton(
                    icon = if (config.isTorchOn) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                    label = if (config.isTorchOn) "Light" else "Torch",
                    isActive = config.isTorchOn,
                    activeColor = SwiggyOrange,
                    testTag = "btn_toggle_torch",
                    onClick = onToggleTorchClick,
                    modifier = Modifier.weight(1f)
                )
            }

            // Secondary Tools Strip (4 pill tiles)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SuperSecondaryPill(
                    icon = Icons.Filled.AutoFixHigh,
                    label = "Effects",
                    isActive = config.activeFilter != CyberFilter.NONE,
                    activeColor = SwiggyOrange,
                    onClick = onOpenFiltersClick,
                    modifier = Modifier.weight(1f)
                )

                SuperSecondaryPill(
                    icon = Icons.Filled.GraphicEq,
                    label = "Audio",
                    isActive = false,
                    activeColor = UberEmerald,
                    onClick = onOpenAudioStudioClick,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_open_audio_studio")
                )

                SuperSecondaryPill(
                    icon = Icons.Filled.QrCode,
                    label = "PC Link",
                    isActive = false,
                    activeColor = UberBlue,
                    onClick = onOpenQrPortalClick,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_open_pc_link")
                )

                SuperSecondaryPill(
                    icon = Icons.Filled.Settings,
                    label = "Settings",
                    isActive = false,
                    activeColor = UberBlue,
                    onClick = onOpenSettingsClick,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_open_settings")
                )
            }

            // Stream Mode Segmented Switcher (Cam+Mic | Cam | Mic | Screen)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SuperCardElevated)
                    .border(1.dp, SuperBorderSoft, RoundedCornerShape(14.dp))
                    .padding(4.dp)
                    .testTag("stream_mode_selector"),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                StreamMode.entries.forEach { mode ->
                    val selected = config.streamMode == mode
                    val activeTint = when (mode) {
                        StreamMode.CAMERA_MIC -> UberBlue
                        StreamMode.CAMERA_ONLY -> SwiggyOrange
                        StreamMode.MIC_ONLY -> UberEmerald
                        StreamMode.SCREEN_SHARE -> Color(0xFF9C6BFF)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .weight(if (mode == StreamMode.CAMERA_MIC) 1.25f else 1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) activeTint.copy(alpha = 0.22f) else Color.Transparent)
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) activeTint.copy(alpha = 0.55f) else Color.Transparent,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { onSelectStreamMode(mode) }
                            .padding(vertical = 7.dp, horizontal = 4.dp)
                            .testTag("mode_${mode.name.lowercase()}")
                    ) {
                        Icon(
                            imageVector = when (mode) {
                                StreamMode.CAMERA_MIC -> Icons.Filled.GraphicEq
                                StreamMode.CAMERA_ONLY -> Icons.Filled.Videocam
                                StreamMode.MIC_ONLY -> Icons.Filled.Mic
                                StreamMode.SCREEN_SHARE -> Icons.Filled.ScreenShare
                            },
                            contentDescription = mode.label,
                            tint = if (selected) activeTint else SuperTextSecondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = mode.label,
                            color = if (selected) SuperTextPrimary else SuperTextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Flagship Uber-Style Master Action Button
            Button(
                onClick = onStartStopClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = startButtonBg,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("btn_master_start_stop")
            ) {
                val masterLabel = when {
                    isStreaming && config.streamMode == StreamMode.SCREEN_SHARE -> "Stop Screen Share"
                    isStreaming && config.streamMode == StreamMode.MIC_ONLY -> "Stop Mic Stream"
                    isStreaming && config.streamMode == StreamMode.CAMERA_ONLY -> "Stop Camera Stream"
                    isStreaming -> "Stop Camera + Mic Stream"
                    config.streamMode == StreamMode.SCREEN_SHARE -> "Start Screen Share"
                    config.streamMode == StreamMode.MIC_ONLY -> "Start Mic Stream"
                    else -> "Start Camera Stream"
                }
                Icon(
                    imageVector = when {
                        isStreaming -> Icons.Filled.Stop
                        config.streamMode == StreamMode.SCREEN_SHARE -> Icons.Filled.ScreenShare
                        config.streamMode == StreamMode.MIC_ONLY -> Icons.Filled.Mic
                        else -> Icons.Filled.Videocam
                    },
                    contentDescription = if (isStreaming) "Stop Stream" else "Start Stream",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = masterLabel,
                    fontSize = 15.sp,
                    fontFamily = FontFamily.Default,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }
        }
    }
}

@Composable
fun CyberDockIconButton(
    icon: ImageVector,
    label: String,
    isActive: Boolean = false,
    activeColor: Color = UberBlue,
    inactiveColor: Color = SuperTextSecondary,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tileBg = if (isActive) activeColor.copy(alpha = 0.16f) else SuperCardElevated
    val iconColor = if (isActive) activeColor else inactiveColor
    val tileBorder = if (isActive) activeColor.copy(alpha = 0.42f) else SuperBorderSoft

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(tileBg)
            .border(1.dp, tileBorder, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp)
            .testTag(testTag)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = iconColor,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            color = if (isActive) SuperTextPrimary else SuperTextSecondary,
            fontSize = 10.sp,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SuperSecondaryPill(
    icon: ImageVector,
    label: String,
    isActive: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (isActive) activeColor.copy(alpha = 0.16f) else SuperCardElevated)
            .border(
                1.dp,
                if (isActive) activeColor.copy(alpha = 0.45f) else SuperBorderSoft,
                RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (isActive) activeColor else SuperTextSecondary,
            modifier = Modifier.size(15.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            color = if (isActive) SuperTextPrimary else SuperTextSecondary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
