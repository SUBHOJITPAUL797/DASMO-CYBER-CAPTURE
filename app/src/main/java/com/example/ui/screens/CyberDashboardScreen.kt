package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.components.CyberControlDock
import com.example.ui.components.CyberTelemetryBar
import com.example.ui.components.CyberViewfinder
import com.example.ui.theme.SuperBorderSoft
import com.example.ui.theme.SuperCanvas
import com.example.ui.theme.SuperCard
import com.example.ui.theme.SuperTextPrimary
import com.example.ui.theme.SuperTextSecondary
import com.example.ui.theme.SwiggyOrange
import com.example.ui.theme.SwiggyOrangeDim
import com.example.ui.theme.UberBlue
import com.example.ui.theme.UberBlueDim
import com.example.viewmodel.CyberCaptureViewModel
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun CyberDashboardScreen(
    viewModel: CyberCaptureViewModel,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    val config by viewModel.config.collectAsState()
    val stats by viewModel.stats.collectAsState()
    val isStreaming by viewModel.isStreamingActive.collectAsState()
    val qrBitmap by viewModel.qrCodeBitmap.collectAsState()
    val toastMsg by viewModel.toastMessage.collectAsState()
    val updateInfo by viewModel.appUpdateInfo.collectAsState()
    val downloadState by viewModel.downloadState.collectAsState()

    var showWebPortalModal by remember { mutableStateOf(false) }
    var showFiltersModal by remember { mutableStateOf(false) }
    var showAudioModal by remember { mutableStateOf(false) }
    var showUpdateModal by remember { mutableStateOf(false) }
    var dismissedUpdateVersion by remember { mutableStateOf("") }

    LaunchedEffect(updateInfo.isUpdateAvailable, updateInfo.latestVersion) {
        if (
            updateInfo.isUpdateAvailable &&
            updateInfo.latestVersion.isNotEmpty() &&
            updateInfo.latestVersion != dismissedUpdateVersion
        ) {
            showUpdateModal = true
        }
    }

    val permissionsState = rememberMultiplePermissionsState(
        permissions = listOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
    )

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            viewModel.startScreenShareWithConsent(result.resultCode, data)
        } else {
            viewModel.onScreenShareConsentCancelled()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.screenCaptureConsentRequest.collect {
            try {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
            } catch (_: Exception) {
                Toast.makeText(context, "Screen capture is unavailable on this device", Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(toastMsg) {
        toastMsg?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearToast()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(SuperCanvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("cyber_dashboard_screen")
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // OTA Update Banner (Swiggy/Uber pill alert)
            AnimatedVisibility(visible = updateInfo.isUpdateAvailable) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = SuperCard,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, SwiggyOrange.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                        .clickable { showUpdateModal = true }
                        .testTag("banner_update_available")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(SwiggyOrangeDim)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.SystemUpdate,
                                    contentDescription = "Update Available",
                                    tint = SwiggyOrange,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "Update v${updateInfo.latestVersion} ready",
                                    color = SuperTextPrimary,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Default,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "Tap to view release notes & install",
                                    color = SuperTextSecondary,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Default
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(100.dp),
                            color = SwiggyOrange
                        ) {
                            Text(
                                text = "Update",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Default,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }

            if (!permissionsState.allPermissionsGranted) {
                // Onboarding Permission Card
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = SuperCard,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .border(1.dp, SuperBorderSoft, RoundedCornerShape(24.dp))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(UberBlueDim)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Videocam,
                                    contentDescription = "Camera Permission",
                                    tint = UberBlue,
                                    modifier = Modifier.size(30.dp)
                                )
                            }

                            Text(
                                text = "Allow Camera & Microphone",
                                fontSize = 20.sp,
                                fontFamily = FontFamily.Default,
                                fontWeight = FontWeight.Bold,
                                color = SuperTextPrimary,
                                textAlign = TextAlign.Center
                            )

                            Text(
                                text = "Grant hardware access so your phone can stream HD video and low-latency audio directly to your desktop companion over Wi-Fi.",
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Default,
                                color = SuperTextSecondary,
                                textAlign = TextAlign.Center
                            )

                            Spacer(modifier = Modifier.height(4.dp))

                            Button(
                                onClick = { permissionsState.launchMultiplePermissionRequest() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = UberBlue,
                                    contentColor = Color.White
                                ),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .testTag("btn_grant_permissions")
                            ) {
                                Text(
                                    text = "Grant Hardware Access",
                                    fontFamily = FontFamily.Default,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp
                                )
                            }
                        }
                    }
                }
            } else {
                // Live Super-App Telemetry Card
                CyberTelemetryBar(stats = stats, config = config)

                // Expanded Viewfinder Canvas
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    CyberViewfinder(
                        viewModel = viewModel,
                        config = config,
                        stats = stats,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Uber-Style Control Sheet
                CyberControlDock(
                    config = config,
                    isStreaming = isStreaming,
                    onStartStopClick = {
                        if (isStreaming) {
                            viewModel.stopCapture()
                        } else {
                            viewModel.startCapture()
                        }
                    },
                    onSwitchCameraClick = { viewModel.switchCamera() },
                    onToggleTorchClick = { viewModel.toggleTorch() },
                    onTogglePauseVideoClick = { viewModel.toggleVideoPause() },
                    onToggleMicClick = { viewModel.toggleMic() },
                    onToggleSpeakerClick = { viewModel.toggleSpeakerOutput() },
                    onOpenFiltersClick = { showFiltersModal = true },
                    onOpenAudioStudioClick = { showAudioModal = true },
                    onOpenQrPortalClick = { showWebPortalModal = true },
                    onOpenSettingsClick = onNavigateToSettings,
                    onSelectStreamMode = { mode -> viewModel.setStreamMode(mode) }
                )
            }
        }

        // Modals
        if (showWebPortalModal) {
            CyberWebPortalModal(
                stats = stats,
                qrBitmap = qrBitmap,
                onDismiss = { showWebPortalModal = false }
            )
        }

        if (showFiltersModal) {
            CyberFiltersDrawer(
                activeFilter = config.activeFilter,
                onFilterSelected = { filter ->
                    viewModel.setFilter(filter)
                    showFiltersModal = false
                },
                onDismiss = { showFiltersModal = false }
            )
        }

        if (showAudioModal) {
            CyberAudioStudioModal(
                config = config,
                stats = stats,
                onMicGainChanged = { viewModel.setMicGain(it) },
                onSpeakerVolumeChanged = { viewModel.setSpeakerVolume(it) },
                onAudioRoutingChanged = { viewModel.setAudioRouting(it) },
                onDismiss = { showAudioModal = false }
            )
        }

        if (showUpdateModal) {
            CyberUpdateModal(
                updateInfo = updateInfo,
                downloadState = downloadState,
                onStartDownload = { url -> viewModel.startInAppDownload(url) },
                onInstallApk = { file -> viewModel.installDownloadedApk(file) },
                onCancelDownload = { viewModel.cancelInAppDownload() },
                onDismiss = {
                    showUpdateModal = false
                    dismissedUpdateVersion = updateInfo.latestVersion
                }
            )
        }
    }
}
