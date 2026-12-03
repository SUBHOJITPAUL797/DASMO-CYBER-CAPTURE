package com.example.ui.screens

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.CyberConfig
import com.example.model.PairedDevice
import com.example.model.StreamResolution
import com.example.ui.theme.SuperBorder
import com.example.ui.theme.SuperBorderSoft
import com.example.ui.theme.SuperCanvas
import com.example.ui.theme.SuperCard
import com.example.ui.theme.SuperCardElevated
import com.example.ui.theme.SuperRail
import com.example.ui.theme.SuperTextMuted
import com.example.ui.theme.SuperTextPrimary
import com.example.ui.theme.SuperTextSecondary
import com.example.ui.theme.SwiggyOrange
import com.example.ui.theme.SwiggyOrangeDim
import com.example.ui.theme.UberBlue
import com.example.ui.theme.UberBlueDim
import com.example.ui.theme.UberCrimson
import com.example.ui.theme.UberCrimsonDim
import com.example.ui.theme.UberEmerald
import com.example.ui.theme.UberEmeraldDim
import com.example.updater.AppUpdateInfo
import com.example.updater.CyberUpdateManager
import com.example.updater.UpdateDownloadState
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CyberSettingsScreen(
    config: CyberConfig,
    pairedDevices: List<PairedDevice>,
    updateInfo: AppUpdateInfo = AppUpdateInfo(),
    downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    onResolutionChanged: (StreamResolution) -> Unit,
    onToggleMirror: () -> Unit,
    onToggleGrid: () -> Unit,
    onAddDevice: (String, String) -> Unit,
    onRemoveDevice: (PairedDevice) -> Unit,
    onCheckUpdatesClick: (() -> Unit)? = null,
    onStartDownload: ((String) -> Unit)? = null,
    onInstallApk: ((File?) -> Unit)? = null,
    onCancelDownload: (() -> Unit)? = null,
    onBackClick: () -> Unit
) {
    var showAddDeviceDialog by remember { mutableStateOf(false) }
    var showUpdateModal by remember { mutableStateOf(false) }
    var newDeviceName by remember { mutableStateOf("") }
    var newDeviceIp by remember { mutableStateOf("") }
    val context = LocalContext.current

    LaunchedEffect(updateInfo.isUpdateAvailable) {
        if (updateInfo.isUpdateAvailable) {
            showUpdateModal = true
        }
    }

    Scaffold(
        containerColor = SuperCanvas,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = SuperRail,
                    titleContentColor = SuperTextPrimary
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBackClick,
                        modifier = Modifier.testTag("btn_back_settings")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = SuperTextPrimary
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = "Studio Settings",
                            fontFamily = FontFamily.Default,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            color = SuperTextPrimary
                        )
                        Text(
                            text = "Stream quality, devices & updates",
                            fontFamily = FontFamily.Default,
                            fontSize = 11.sp,
                            color = SuperTextSecondary
                        )
                    }
                },
                modifier = Modifier.statusBarsPadding()
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(SuperCanvas)
                .padding(innerPadding)
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Video Stream Resolution
            item {
                CyberSettingsCard(
                    title = "Video Stream Quality",
                    icon = Icons.Filled.Videocam,
                    iconTint = UberBlue
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        StreamResolution.values().forEach { res ->
                            val isSelected = res == config.resolution
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (isSelected) UberBlueDim else SuperCardElevated)
                                    .border(
                                        1.dp,
                                        if (isSelected) UberBlue else SuperBorderSoft,
                                        RoundedCornerShape(14.dp)
                                    )
                                    .clickable { onResolutionChanged(res) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp)
                                    .testTag("res_option_${res.name}"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = res.label,
                                        color = if (isSelected) SuperTextPrimary else SuperTextPrimary,
                                        fontSize = 14.sp,
                                        fontFamily = FontFamily.Default,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = res.desc,
                                        color = SuperTextSecondary,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Default
                                    )
                                }
                                if (isSelected) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .background(UberBlue)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = "Selected",
                                            tint = Color.White,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Viewfinder & Composition
            item {
                CyberSettingsCard(
                    title = "Camera Viewfinder",
                    icon = Icons.Filled.Settings,
                    iconTint = SwiggyOrange
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Rule of Thirds Grid",
                                    color = SuperTextPrimary,
                                    fontSize = 14.sp,
                                    fontFamily = FontFamily.Default,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Subtle framing lines on camera preview",
                                    color = SuperTextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = config.showGrid,
                                onCheckedChange = { onToggleGrid() },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = UberBlue,
                                    uncheckedThumbColor = SuperTextSecondary,
                                    uncheckedTrackColor = SuperCardElevated
                                ),
                                modifier = Modifier.testTag("switch_grid")
                            )
                        }

                        HorizontalDivider(color = SuperBorderSoft)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Mirror Horizontal Feed",
                                    color = SuperTextPrimary,
                                    fontSize = 14.sp,
                                    fontFamily = FontFamily.Default,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Flip selfie preview horizontally",
                                    color = SuperTextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = config.isMirrored,
                                onCheckedChange = { onToggleMirror() },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = UberBlue,
                                    uncheckedThumbColor = SuperTextSecondary,
                                    uncheckedTrackColor = SuperCardElevated
                                ),
                                modifier = Modifier.testTag("switch_mirror")
                            )
                        }
                    }
                }
            }

            // 3. Paired Desktop Workstations (Deduplicated by IP)
            item {
                CyberSettingsCard(
                    title = "Paired Desktop PCs",
                    icon = Icons.Filled.Computer,
                    iconTint = UberEmerald
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (pairedDevices.isEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = SuperCardElevated,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "No paired PCs saved yet. Tap Start Stream on the dashboard and open DASMO Desktop on your Wi-Fi to auto-pair.",
                                    color = SuperTextSecondary,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Default,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        } else {
                            pairedDevices.forEach { device ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = SuperCardElevated,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(1.dp, SuperBorderSoft, RoundedCornerShape(14.dp))
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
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
                                                    .background(UberEmeraldDim)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Wifi,
                                                    contentDescription = null,
                                                    tint = UberEmerald,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                            Column {
                                                Text(
                                                    text = device.name,
                                                    color = SuperTextPrimary,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Text(
                                                    text = "${device.ipAddress}:${device.port}",
                                                    color = SuperTextSecondary,
                                                    fontSize = 11.sp,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { onRemoveDevice(device) },
                                            modifier = Modifier
                                                .size(34.dp)
                                                .clip(CircleShape)
                                                .background(UberCrimsonDim)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Delete,
                                                contentDescription = "Remove PC",
                                                tint = UberCrimson,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        OutlinedButton(
                            onClick = { showAddDeviceDialog = true },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .testTag("btn_add_paired_device")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.NetworkCheck,
                                contentDescription = null,
                                tint = UberBlue,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Add Desktop PC Manually",
                                color = UberBlue,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }

            // 4. Desktop Driver & Audio Pipeline
            item {
                CyberSettingsCard(
                    title = "Desktop Virtual Drivers",
                    icon = Icons.Filled.Info,
                    iconTint = UberBlue
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = SuperCardElevated,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "Camera Device: DASMO CAMERA (Virtual DirectShow)",
                                    fontSize = 12.sp,
                                    color = UberEmerald,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Mic Device: DASMO Virtual Microphone (48kHz PCM)",
                                    fontSize = 12.sp,
                                    color = UberBlue,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Background Wake: Port 8089 silent launch enabled when you tap Start Camera Stream.",
                                    fontSize = 11.sp,
                                    color = SuperTextSecondary
                                )
                            }
                        }
                    }
                }
            }

            // 5. Software Updates & Releases
            item {
                CyberSettingsCard(
                    title = "App Updates",
                    icon = Icons.Filled.SystemUpdate,
                    iconTint = SwiggyOrange
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Installed: v${updateInfo.currentVersion}",
                                    fontSize = 13.sp,
                                    color = SuperTextPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (updateInfo.isUpdateAvailable) {
                                        "New v${updateInfo.latestVersion} ready to install"
                                    } else {
                                        "You are on the latest checked build"
                                    },
                                    fontSize = 11.sp,
                                    color = if (updateInfo.isUpdateAvailable) UberEmerald else SuperTextSecondary
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(100.dp),
                                color = if (updateInfo.isUpdateAvailable) UberEmeraldDim else UberBlueDim
                            ) {
                                Text(
                                    text = if (updateInfo.isUpdateAvailable) "v${updateInfo.latestVersion}" else "Synced",
                                    color = if (updateInfo.isUpdateAvailable) UberEmerald else UberBlue,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }

                        if (updateInfo.isUpdateAvailable) {
                            Button(
                                onClick = { showUpdateModal = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                                    .testTag("btn_view_update_details"),
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = UberEmerald,
                                    contentColor = Color.Black
                                )
                            ) {
                                Text(
                                    text = "View Update & Changelog (v${updateInfo.latestVersion})",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }

                        Button(
                            onClick = {
                                onCheckUpdatesClick?.invoke()
                                showUpdateModal = true
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .testTag("btn_check_updates_settings"),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = UberBlue,
                                contentColor = Color.White
                            )
                        ) {
                            Text(
                                text = "Check for Updates Now",
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                CyberUpdateManager.openUpdateLink(
                                    context,
                                    "https://github.com/SUBHOJITPAUL797/DASMO-CYBER-CAPTURE/releases"
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .testTag("btn_view_releases_github"),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                text = "View Releases on GitHub",
                                color = SuperTextPrimary,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }

    if (showUpdateModal && (updateInfo.isUpdateAvailable || updateInfo.latestVersion.isNotEmpty())) {
        CyberUpdateModal(
            updateInfo = updateInfo,
            downloadState = downloadState,
            onStartDownload = { onStartDownload?.invoke(it) },
            onInstallApk = { onInstallApk?.invoke(it) },
            onCancelDownload = { onCancelDownload?.invoke() },
            onDismiss = { showUpdateModal = false }
        )
    }

    if (showAddDeviceDialog) {
        AlertDialog(
            onDismissRequest = { showAddDeviceDialog = false },
            containerColor = SuperCard,
            titleContentColor = SuperTextPrimary,
            title = {
                Text(
                    text = "Add Desktop PC",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    color = SuperTextPrimary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = newDeviceName,
                        onValueChange = { newDeviceName = it },
                        label = { Text("PC Name (e.g. Studio PC)") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = UberBlue,
                            unfocusedBorderColor = SuperBorder,
                            focusedTextColor = SuperTextPrimary,
                            unfocusedTextColor = SuperTextPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("input_device_name")
                    )
                    OutlinedTextField(
                        value = newDeviceIp,
                        onValueChange = { newDeviceIp = it },
                        label = { Text("Local IP (e.g. 192.168.1.100)") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = UberBlue,
                            unfocusedBorderColor = SuperBorder,
                            focusedTextColor = SuperTextPrimary,
                            unfocusedTextColor = SuperTextPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("input_device_ip")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newDeviceName.isNotBlank() && newDeviceIp.isNotBlank()) {
                            onAddDevice(newDeviceName.trim(), newDeviceIp.trim())
                            newDeviceName = ""
                            newDeviceIp = ""
                            showAddDeviceDialog = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = UberBlue),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.testTag("btn_confirm_add_device")
                ) {
                    Text("Save PC", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDeviceDialog = false }) {
                    Text("Cancel", color = SuperTextSecondary)
                }
            }
        )
    }
}

@Composable
fun CyberSettingsCard(
    title: String,
    icon: ImageVector,
    iconTint: Color = UberBlue,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = SuperCard,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, SuperBorderSoft, RoundedCornerShape(20.dp))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(iconTint.copy(alpha = 0.16f))
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Text(
                    text = title,
                    fontFamily = FontFamily.Default,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    color = SuperTextPrimary
                )
            }
            content()
        }
    }
}
