package com.example

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.ui.screens.CyberAuthGateScreen
import com.example.ui.screens.CyberDashboardScreen
import com.example.ui.screens.CyberSettingsScreen
import com.example.ui.theme.CyberBlack
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.CyberAuthViewModel
import com.example.viewmodel.CyberCaptureViewModel

class MainActivity : ComponentActivity() {
    private lateinit var captureViewModel: CyberCaptureViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        captureViewModel = androidx.lifecycle.ViewModelProvider(this)[CyberCaptureViewModel::class.java]

        setContent {
            MyApplicationTheme {
                val navController = rememberNavController()
                val viewModel: CyberCaptureViewModel = captureViewModel
                val authViewModel: CyberAuthViewModel = viewModel()
                val config by viewModel.config.collectAsState()
                val isStreaming by viewModel.isStreamingActive.collectAsState()
                val pairedDevices by viewModel.pairedDevices.collectAsState()
                val updateInfo by viewModel.appUpdateInfo.collectAsState()
                val toastMessage by viewModel.toastMessage.collectAsState()
                val downloadState by viewModel.downloadState.collectAsState()
                val context = androidx.compose.ui.platform.LocalContext.current

                androidx.compose.runtime.LaunchedEffect(isStreaming, config.isKeepScreenOn) {
                    if (isStreaming && config.isKeepScreenOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                androidx.compose.runtime.LaunchedEffect(toastMessage) {
                    toastMessage?.let {
                        android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
                        viewModel.clearToast()
                    }
                }

                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding(),
                    containerColor = CyberBlack
                ) { innerPadding ->
                    CyberAuthGateScreen(authViewModel = authViewModel) {
                        NavHost(
                            navController = navController,
                            startDestination = "dashboard",
                            modifier = Modifier.padding(innerPadding)
                        ) {
                            composable("dashboard") {
                                CyberDashboardScreen(
                                    viewModel = viewModel,
                                    onNavigateToSettings = {
                                        navController.navigate("settings")
                                    }
                                )
                            }

                            composable("settings") {
                                CyberSettingsScreen(
                                    config = config,
                                    pairedDevices = pairedDevices,
                                    updateInfo = updateInfo,
                                    downloadState = downloadState,
                                    onResolutionChanged = { viewModel.setResolution(it) },
                                    onToggleMirror = { viewModel.toggleMirror() },
                                    onToggleGrid = { viewModel.toggleGrid() },
                                    onAddDevice = { name, ip -> viewModel.addPairedDevice(name, ip) },
                                    onRemoveDevice = { viewModel.removePairedDevice(it) },
                                    onCheckUpdatesClick = { viewModel.checkAppUpdates(isManual = true) },
                                    onStartDownload = { viewModel.startInAppDownload(it) },
                                    onInstallApk = { viewModel.installDownloadedApk(it) },
                                    onCancelDownload = { viewModel.cancelInAppDownload() },
                                    onBackClick = { navController.popBackStack() }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && ::captureViewModel.isInitialized && !captureViewModel.isStreamingActive.value) {
            captureViewModel.ensureIdleResourcesStopped()
        }
    }
}
