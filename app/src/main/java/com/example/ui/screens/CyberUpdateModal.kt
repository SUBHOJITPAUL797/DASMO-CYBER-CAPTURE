package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.ui.theme.SuperBorder
import com.example.ui.theme.SuperCard
import com.example.ui.theme.SuperCardElevated
import com.example.ui.theme.SuperTextPrimary
import com.example.ui.theme.SuperTextSecondary
import com.example.ui.theme.SwiggyOrange
import com.example.ui.theme.SwiggyOrangeDim
import com.example.ui.theme.UberBlue
import com.example.ui.theme.UberCrimson
import com.example.ui.theme.UberEmerald
import com.example.updater.AppUpdateInfo
import com.example.updater.CyberUpdateManager
import com.example.updater.UpdateDownloadState
import java.io.File

@Composable
fun CyberUpdateModal(
    updateInfo: AppUpdateInfo,
    downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    onStartDownload: (String) -> Unit = {},
    onInstallApk: (File?) -> Unit = {},
    onCancelDownload: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current

    Dialog(onDismissRequest = {
        if (downloadState !is UpdateDownloadState.Downloading) {
            onDismiss()
        }
    }) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = SuperCard,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SuperBorder, RoundedCornerShape(24.dp))
                .testTag("cyber_update_modal")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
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
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(SwiggyOrangeDim)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.SystemUpdate,
                                contentDescription = null,
                                tint = SwiggyOrange,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column {
                            Text(
                                text = if (updateInfo.isUpdateAvailable) {
                                    "Update v${updateInfo.latestVersion} Ready"
                                } else {
                                    "Up to Date"
                                },
                                fontFamily = FontFamily.Default,
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp,
                                color = SuperTextPrimary
                            )
                            Text(
                                text = "Installed v${updateInfo.currentVersion} -> Latest v${updateInfo.latestVersion.ifEmpty { updateInfo.currentVersion }}",
                                fontSize = 11.sp,
                                color = SuperTextSecondary
                            )
                        }
                    }

                    if (downloadState !is UpdateDownloadState.Downloading) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(SuperCardElevated)
                                .testTag("btn_close_update_modal")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Close",
                                tint = SuperTextSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                if (updateInfo.releaseTitle.isNotEmpty()) {
                    Text(
                        text = updateInfo.releaseTitle,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = SwiggyOrange
                    )
                }

                // Release notes
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = SuperCardElevated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 72.dp, max = 210.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                    ) {
                        Text(
                            text = updateInfo.releaseNotes.ifEmpty {
                                "Includes UI enhancements, auto-connect stability upgrades, and virtual camera performance optimizations."
                            },
                            fontSize = 12.sp,
                            color = SuperTextPrimary,
                            lineHeight = 18.sp
                        )
                    }
                }

                when (downloadState) {
                    is UpdateDownloadState.Downloading -> {
                        val mbDone = downloadState.bytesDownloaded / (1024f * 1024f)
                        val mbTotal = downloadState.totalBytes / (1024f * 1024f)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Downloading update...",
                                    fontSize = 12.sp,
                                    color = UberBlue,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "${downloadState.progressPercent}% (${String.format("%.1f", mbDone)} / ${String.format("%.1f", mbTotal)} MB)",
                                    fontSize = 11.sp,
                                    color = SuperTextSecondary
                                )
                            }
                            LinearProgressIndicator(
                                progress = { downloadState.progressPercent / 100f },
                                color = UberBlue,
                                trackColor = SuperCardElevated,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(100.dp))
                            )
                            OutlinedButton(
                                onClick = onCancelDownload,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Cancel Download", color = SuperTextSecondary, fontSize = 12.sp)
                            }
                        }
                    }

                    is UpdateDownloadState.Downloaded -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = null,
                                    tint = UberEmerald,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Package verified & ready to install",
                                    fontSize = 12.sp,
                                    color = UberEmerald,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            Button(
                                onClick = { onInstallApk(downloadState.apkFile) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = UberEmerald,
                                    contentColor = Color.Black
                                ),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("btn_install_downloaded_apk")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.SystemUpdate,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Install Update Now", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            }

                            if (!CyberUpdateManager.canRequestPackageInstalls(context)) {
                                OutlinedButton(
                                    onClick = { CyberUpdateManager.openInstallPermissionSettings(context) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Settings,
                                        contentDescription = null,
                                        tint = UberBlue,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Enable 'Install Unknown Apps' Permission",
                                        fontSize = 11.sp,
                                        color = UberBlue
                                    )
                                }
                            }
                        }
                    }

                    is UpdateDownloadState.Error -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ErrorOutline,
                                    contentDescription = null,
                                    tint = UberCrimson,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Download Failed",
                                    fontSize = 12.sp,
                                    color = UberCrimson,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Text(
                                text = downloadState.message,
                                fontSize = 11.sp,
                                color = SuperTextSecondary
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        val url = updateInfo.apkDownloadUrl.ifEmpty { updateInfo.releaseUrl }
                                        onStartDownload(url)
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = UberBlue,
                                        contentColor = Color.White
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Retry", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                                OutlinedButton(
                                    onClick = {
                                        val url = updateInfo.apkDownloadUrl.ifEmpty { updateInfo.releaseUrl }
                                        CyberUpdateManager.openUpdateLink(context, url)
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.OpenInBrowser,
                                        contentDescription = null,
                                        tint = UberBlue,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Browser", fontSize = 12.sp, color = UberBlue)
                                }
                            }
                        }
                    }

                    UpdateDownloadState.Idle -> {
                        Button(
                            onClick = {
                                val apkUrl = updateInfo.apkDownloadUrl
                                val fallbackUrl = updateInfo.releaseUrl
                                val url = if (apkUrl.isNotEmpty()) apkUrl else fallbackUrl
                                if (apkUrl.isNotEmpty() || url.lowercase().contains(".apk")) {
                                    onStartDownload(url)
                                } else {
                                    CyberUpdateManager.openUpdateLink(context, url)
                                    onDismiss()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (updateInfo.isUpdateAvailable) SwiggyOrange else UberBlue,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("btn_download_apk_update")
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (updateInfo.isUpdateAvailable) {
                                    "Download & Install v${updateInfo.latestVersion}"
                                } else {
                                    "Re-install Android APK"
                                },
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
