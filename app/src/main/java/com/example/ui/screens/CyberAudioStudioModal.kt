package com.example.ui.screens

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.model.AudioRouting
import com.example.model.CyberConfig
import com.example.model.CyberStreamStats
import com.example.ui.theme.SuperBorder
import com.example.ui.theme.SuperBorderSoft
import com.example.ui.theme.SuperCard
import com.example.ui.theme.SuperCardElevated
import com.example.ui.theme.SuperTextPrimary
import com.example.ui.theme.SuperTextSecondary
import com.example.ui.theme.SwiggyOrange
import com.example.ui.theme.UberBlue
import com.example.ui.theme.UberBlueDim
import com.example.ui.theme.UberEmerald
import kotlin.math.roundToInt

@Composable
fun CyberAudioStudioModal(
    config: CyberConfig,
    stats: CyberStreamStats,
    onMicGainChanged: (Float) -> Unit,
    onSpeakerVolumeChanged: (Float) -> Unit,
    onAudioRoutingChanged: (AudioRouting) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = SuperCard,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SuperBorder, RoundedCornerShape(24.dp))
                .testTag("cyber_audio_studio_modal")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(UberBlueDim)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.GraphicEq,
                                contentDescription = null,
                                tint = UberBlue,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Audio Mixer",
                                fontFamily = FontFamily.Default,
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp,
                                color = SuperTextPrimary
                            )
                            Text(
                                text = "48kHz wireless mic & playback",
                                fontSize = 11.sp,
                                color = SuperTextSecondary
                            )
                        }
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(SuperCardElevated)
                            .testTag("btn_close_audio_modal")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close",
                            tint = SuperTextSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                // Section 1: Phone Mic -> PC Virtual Mic
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SuperCardElevated,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Mic,
                                    contentDescription = null,
                                    tint = UberEmerald,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Mic Gain (${stats.micDevice})",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = SuperTextPrimary
                                )
                            }
                            Text(
                                text = "${(config.micGain * 100).roundToInt()}%",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = UberEmerald
                            )
                        }

                        val vuNormalized = ((stats.micLevelDb + 60f) / 60f).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { vuNormalized },
                            color = if (vuNormalized > 0.85f) SwiggyOrange else UberEmerald,
                            trackColor = SuperCard,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(100.dp))
                        )

                        Slider(
                            value = config.micGain,
                            onValueChange = onMicGainChanged,
                            valueRange = 0.2f..3.0f,
                            colors = SliderDefaults.colors(
                                thumbColor = UberEmerald,
                                activeTrackColor = UberEmerald,
                                inactiveTrackColor = SuperBorder
                            ),
                            modifier = Modifier.testTag("slider_mic_gain")
                        )
                    }
                }

                // Section 2: PC Audio -> Phone Speaker
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SuperCardElevated,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = null,
                                    tint = UberBlue,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "PC Audio Playback",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = SuperTextPrimary
                                )
                            }
                            Text(
                                text = "${(config.speakerVolume * 100).roundToInt()}%",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = UberBlue
                            )
                        }

                        Slider(
                            value = config.speakerVolume,
                            onValueChange = onSpeakerVolumeChanged,
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = UberBlue,
                                activeTrackColor = UberBlue,
                                inactiveTrackColor = SuperBorder
                            ),
                            modifier = Modifier.testTag("slider_speaker_volume")
                        )

                        Text(
                            text = "Output Routing (${stats.audioOutputDevice})",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = SuperTextSecondary
                        )

                        Spacer(modifier = Modifier.height(2.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val isAuto = config.audioRouting == AudioRouting.AUTO
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isAuto) UberBlue else SuperCard)
                                    .border(
                                        1.dp,
                                        if (isAuto) UberBlue else SuperBorderSoft,
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onAudioRoutingChanged(AudioRouting.AUTO) }
                                    .padding(vertical = 10.dp)
                                    .testTag("btn_routing_auto"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Auto",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isAuto) Color.White else SuperTextSecondary
                                )
                            }

                            val isSpeaker = config.audioRouting == AudioRouting.SPEAKERPHONE
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isSpeaker) UberBlue else SuperCard)
                                    .border(
                                        1.dp,
                                        if (isSpeaker) UberBlue else SuperBorderSoft,
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onAudioRoutingChanged(AudioRouting.SPEAKERPHONE) }
                                    .padding(vertical = 10.dp)
                                    .testTag("btn_routing_speaker"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Speaker",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSpeaker) Color.White else SuperTextSecondary
                                )
                            }

                            val isEarpiece = config.audioRouting == AudioRouting.EARPIECE
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isEarpiece) UberBlue else SuperCard)
                                    .border(
                                        1.dp,
                                        if (isEarpiece) UberBlue else SuperBorderSoft,
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onAudioRoutingChanged(AudioRouting.EARPIECE) }
                                    .padding(vertical = 10.dp)
                                    .testTag("btn_routing_earpiece"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Earpiece",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isEarpiece) Color.White else SuperTextSecondary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
