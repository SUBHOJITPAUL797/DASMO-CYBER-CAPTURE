package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.CyberConfig
import com.example.model.CyberStreamStats
import com.example.ui.theme.SuperBorder
import com.example.ui.theme.SuperBorderSoft
import com.example.ui.theme.SuperCard
import com.example.ui.theme.SuperCardElevated
import com.example.ui.theme.SuperTextMuted
import com.example.ui.theme.SuperTextPrimary
import com.example.ui.theme.SuperTextSecondary
import com.example.ui.theme.SwiggyOrange
import com.example.ui.theme.SwiggyOrangeDim
import com.example.ui.theme.UberBlue
import com.example.ui.theme.UberBlueDim
import com.example.ui.theme.UberEmerald
import com.example.ui.theme.UberEmeraldDim

@Composable
fun CyberTelemetryBar(
    stats: CyberStreamStats,
    config: CyberConfig,
    modifier: Modifier = Modifier
) {
    val isLive = stats.isStreaming
    val hasPc = stats.connectedClients > 0
    val infiniteTransition = rememberInfiniteTransition(label = "live_pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = 1.38f,
        animationSpec = infiniteRepeatable(
            animation = tween(950),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )

    val statusAccent by animateColorAsState(
        targetValue = when {
            isLive && hasPc -> UberEmerald
            isLive -> UberBlue
            else -> SuperTextMuted
        },
        animationSpec = tween(250),
        label = "status_accent"
    )

    val cardBorderColor = if (isLive && hasPc) {
        UberEmerald.copy(alpha = 0.36f)
    } else if (isLive) {
        UberBlue.copy(alpha = 0.36f)
    } else {
        SuperBorderSoft
    }

    val pcLabel = "${stats.connectedClients} ${if (stats.connectedClients == 1) "PC" else "PCs"}"
    val headlineText = when {
        isLive && hasPc -> "Connected to Desktop"
        isLive -> "Ready on Wi-Fi · Waiting"
        else -> "DASMO Camera"
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = SuperCard,
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, cardBorderColor, RoundedCornerShape(20.dp))
            .testTag("cyber_telemetry_bar")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Top Status Row: Trip-tracker style state headline + tabular metrics pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .scale(if (isLive) pulseScale else 1.0f)
                            .clip(CircleShape)
                            .background(statusAccent)
                    )
                    Column {
                        Text(
                            text = headlineText,
                            color = SuperTextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Default,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                config.streamMode.screenEnabled -> "Phone Screen · ${stats.resolutionLabel}"
                                config.streamMode.micEnabled -> "${stats.resolutionLabel} · ${if (config.isMicMuted) "Mic Muted" else "Mic Active"}"
                                else -> "${stats.resolutionLabel} · Mic Off"
                            },
                            color = SuperTextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.Default,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Compact live numeric pills
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(100.dp),
                        color = SuperCardElevated,
                        modifier = Modifier.border(1.dp, SuperBorder, RoundedCornerShape(100.dp))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = when {
                                    config.streamMode.screenEnabled -> "SCREEN ${stats.fps.toInt()}"
                                    !config.streamMode.videoEnabled -> "MIC ONLY"
                                    else -> "${stats.fps.toInt()} FPS"
                                },
                                color = if (isLive) UberEmerald else SuperTextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                style = TextStyle(fontFeatureSettings = "tnum")
                            )
                            Text(
                                text = "·",
                                color = SuperTextMuted,
                                fontSize = 11.sp
                            )
                            Text(
                                text = "${stats.bitrateKbps}k",
                                color = SuperTextSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = TextStyle(fontFeatureSettings = "tnum")
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(100.dp),
                        color = SuperCardElevated,
                        modifier = Modifier.border(1.dp, SuperBorder, RoundedCornerShape(100.dp))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.BatteryChargingFull,
                                contentDescription = "Battery",
                                tint = if (stats.batteryPercent > 20) UberEmerald else SwiggyOrange,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = "${stats.batteryPercent}%",
                                color = SuperTextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = TextStyle(fontFeatureSettings = "tnum")
                            )
                        }
                    }
                }
            }

            // Bottom Companion & Audio Output Strip
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = SuperCardElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("banner_airlink_status")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Wifi,
                            contentDescription = "Network",
                            tint = if (isLive) UberBlue else SuperTextMuted,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "${stats.serverIp}:${stats.serverPort}",
                            color = SuperTextPrimary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // Audio Routing Pill
                        Surface(
                            shape = RoundedCornerShape(100.dp),
                            color = when {
                                !config.isSpeakerEnabled -> SuperCard
                                stats.hasHeadphones -> UberEmeraldDim
                                else -> UberBlueDim
                            }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = when {
                                        !config.isSpeakerEnabled -> Icons.AutoMirrored.Filled.VolumeOff
                                        stats.hasHeadphones -> Icons.Filled.Headset
                                        else -> Icons.AutoMirrored.Filled.VolumeUp
                                    },
                                    contentDescription = "Audio Output",
                                    tint = when {
                                        !config.isSpeakerEnabled -> SuperTextMuted
                                        stats.hasHeadphones -> UberEmerald
                                        else -> UberBlue
                                    },
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = if (config.isSpeakerEnabled) stats.audioOutputDevice else "Off",
                                    color = if (config.isSpeakerEnabled) SuperTextPrimary else SuperTextMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }

                        // Unique Connected PC Count Pill
                        Surface(
                            shape = RoundedCornerShape(100.dp),
                            color = when {
                                hasPc -> UberEmeraldDim
                                isLive -> SwiggyOrangeDim
                                else -> SuperCard
                            }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Computer,
                                    contentDescription = "PC Clients",
                                    tint = when {
                                        hasPc -> UberEmerald
                                        isLive -> SwiggyOrange
                                        else -> SuperTextMuted
                                    },
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = pcLabel,
                                    color = when {
                                        hasPc -> UberEmerald
                                        isLive -> SwiggyOrange
                                        else -> SuperTextSecondary
                                    },
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
