// DASMO CYBER CAPTURE // AirLink Studio Desktop Controller (v1.7.7)
let activeDevice = null;
let isVideoPaused = false;
let isMicMuted = false;
let isSpeakerOn = true;
let isCameraEnabled = true;
let isMicEnabled = true;
let currentStreamMode = 'CAMERA_MIC';
let lastSyncedBridgeMode = null;
let isDriverRunning = false;
let isAudioRelayRunning = false;
let statusPollInterval = null;
let streamViewer = null;
let lastStreamLogAt = 0;

function logRenderer(level, source, message, details = null) {
    try {
        window.dasmoAPI?.logRendererEvent?.(level, source, message, details);
    } catch (_) {}
}

window.addEventListener('error', (event) => {
    const errText = event?.error?.stack || event?.message || 'Unknown window error';
    logRenderer('error', 'WindowError', errText, `${event?.filename || ''}:${event?.lineno || 0}`);
});

window.addEventListener('unhandledrejection', (event) => {
    const reason = event?.reason;
    const msg = reason?.stack || reason?.message || String(reason || 'Unhandled promise rejection');
    logRenderer('error', 'UnhandledRejection', msg);
});

let currentCamBgMode = 'raw';
let currentFitMode = 'auto';
let studioCropMode = 'auto';
let studioSelectedBgColor = '#ffffff';
let isVirtualCamFrozen = false;
let studioTransparentFg = null;

const domCache = {};

function setTextIfChanged(el, text) {
    if (el && el.innerText !== text) {
        el.innerText = text;
    }
}

function cacheDomElements() {
    const ids = [
        'livePill', 'pulseDot', 'txtLiveStatus', 'activePhoneName', 'activePhoneIp',
        'activeAudioDevice', 'driverStatusBadge', 'liveClock', 'telFps', 'telBitrate',
        'telLatency', 'telClients', 'telBattery', 'hudLatency', 'hudFpsLabel',
        'hudResolution', 'hudZoomLabel', 'sliderZoom', 'valZoom', 'btnTorch',
        'vuMeterBar', 'txtMicLevel', 'btnPauseVideo', 'lblPauseVideo',
        'btnMuteMic', 'lblMuteMic', 'btnSpeaker', 'lblSpeaker',
        'sliderGain', 'valGain', 'sliderSpeakerVol', 'valSpeakerVol',
        'txtAudioOutputDevice', 'btnAutoAudio', 'btnLoudspeaker', 'btnEarpiece',
        'btnStartDriver', 'lblDriverBtn', 'btnStartAudioRelay', 'lblAudioRelayBtn',
        'btnModeCamMic', 'btnModeCamOnly', 'btnModeMicOnly', 'btnModeScreen',
        'btnFitAuto', 'btnFitSquare', 'btnFitPassport', 'btnFitWide', 'btnFitFull'
    ];
    for (const id of ids) {
        domCache[id] = document.getElementById(id);
    }
}

function updatePortalFitUI(modeStr) {
    const valid = ['auto', 'square', 'passport', 'wide', 'fit'];
    const mode = valid.includes(String(modeStr || '').toLowerCase()) ? String(modeStr).toLowerCase() : 'auto';
    currentFitMode = mode;
    const map = [
        [domCache.btnFitAuto, mode === 'auto'],
        [domCache.btnFitSquare, mode === 'square'],
        [domCache.btnFitPassport, mode === 'passport'],
        [domCache.btnFitWide, mode === 'wide'],
        [domCache.btnFitFull, mode === 'fit']
    ];
    for (const [el, active] of map) {
        if (el) el.classList.toggle('hud-btn-primary', active);
    }
}

function setPortalFitMode(modeStr) {
    updatePortalFitUI(modeStr);
    window.dasmoAPI?.setVirtualCamFit?.(currentFitMode);
    if (studioCropMode === 'auto' && currentFitMode === 'square') {
        renderStudioCanvas();
    }
}

function updateStreamModeUI(modeStr) {
    const mode = (modeStr || 'CAMERA_MIC').toUpperCase();
    currentStreamMode = mode;
    isCameraEnabled = mode !== 'MIC_ONLY';
    isMicEnabled = mode === 'CAMERA_MIC' || mode === 'MIC_ONLY';

    const map = [
        [domCache.btnModeCamMic, mode === 'CAMERA_MIC'],
        [domCache.btnModeCamOnly, mode === 'CAMERA_ONLY'],
        [domCache.btnModeMicOnly, mode === 'MIC_ONLY'],
        [domCache.btnModeScreen, mode === 'SCREEN_SHARE']
    ];
    for (const [el, active] of map) {
        if (!el) continue;
        el.classList.toggle('hud-btn-primary', active);
    }
    if (domCache.hudResolution) {
        if (mode === 'SCREEN_SHARE') {
            setTextIfChanged(domCache.hudResolution, 'Phone Screen · Live Mirror');
        } else if (!isCameraEnabled) {
            setTextIfChanged(domCache.hudResolution, 'Mic-Only · 48kHz Audio');
        }
    }
}

function setTargetBgColor(hex, label) {
    studioSelectedBgColor = hex;

    const badge = document.getElementById('badgeWebcamBg');
    if (badge) {
        setTextIfChanged(badge, label || hex.toUpperCase());
        badge.style.color = 'var(--uber-green)';
    }

    document.querySelectorAll('.portal-bg-toolbar-actions .bg-mode-btn').forEach(b => {
        if (!b.classList.contains('btn-capture-studio')) {
            b.classList.remove('active');
        }
    });

    const cleanHex = hex.toLowerCase();
    if (cleanHex === '#ffffff') {
        document.getElementById('btnBgWhite')?.classList.add('active');
    } else if (cleanHex === '#1e88e5' || cleanHex === '#2196f3') {
        document.getElementById('btnBgBlue')?.classList.add('active');
    } else if (cleanHex === '#e53935') {
        document.getElementById('btnBgRed')?.classList.add('active');
    }

    document.querySelectorAll('.studio-color-pill').forEach(pill => {
        if ((pill.getAttribute('data-color') || '').toLowerCase() === cleanHex) {
            pill.classList.add('active');
        } else {
            pill.classList.remove('active');
        }
    });

    if (studioTransparentFg) {
        renderStudioCanvas();
        syncVirtualCamFreeze();
    }
}

function initWebcamBgControls() {
    document.getElementById('btnBgWhite')?.addEventListener('click', () => {
        setTargetBgColor('#ffffff', 'White (SSC/Govt)');
    });

    document.getElementById('btnBgBlue')?.addEventListener('click', () => {
        setTargetBgColor('#1e88e5', 'Passport Blue');
    });

    document.getElementById('btnBgRed')?.addEventListener('click', () => {
        setTargetBgColor('#e53935', 'Visa Red');
    });

    const picker = document.getElementById('inputCustomBgColor');
    const hexLbl = document.getElementById('lblCustomColorHex');
    picker?.addEventListener('input', (e) => {
        if (hexLbl) setTextIfChanged(hexLbl, e.target.value.toUpperCase());
    });

    document.getElementById('btnApplyCustomBg')?.addEventListener('click', () => {
        const hex = picker ? picker.value : '#276EF1';
        setTargetBgColor(hex, hex.toUpperCase());
    });
}

// ==============================================================================
// STUDIO AI PHOTO CAPTURE & MATTING CONTROLLER (v1.7.7)
// ==============================================================================

function renderStudioCanvas() {
    const resultCanvas = document.getElementById('studioResultCanvas');
    if (!studioTransparentFg || !resultCanvas) return;
    const ctx = resultCanvas.getContext('2d');
    if (!ctx) return;

    const srcW = studioTransparentFg.naturalWidth || studioTransparentFg.width;
    const srcH = studioTransparentFg.naturalHeight || studioTransparentFg.height;

    const effectiveCrop = studioCropMode === 'auto'
        ? (srcH > srcW * 1.12 ? 'square' : 'original')
        : studioCropMode;

    let sx = 0;
    let sy = 0;
    let sw = srcW;
    let sh = srcH;
    let outW = srcW;
    let outH = srcH;

    if (effectiveCrop === 'square') {
        const side = Math.min(srcW, srcH);
        sx = Math.round((srcW - side) / 2);
        // Bias toward upper-center so portrait head & shoulders stay comfortably inside the square
        sy = srcH > srcW ? Math.round((srcH - side) * 0.28) : Math.round((srcH - side) / 2);
        sw = side;
        sh = side;
        outW = Math.min(1080, side);
        outH = outW;
    } else if (effectiveCrop === 'passport') {
        const targetAspect = 3 / 4;
        const srcAspect = srcW / srcH;
        if (srcAspect > targetAspect) {
            sw = Math.round(srcH * targetAspect);
            sh = srcH;
            sx = Math.round((srcW - sw) / 2);
            sy = 0;
        } else {
            sw = srcW;
            sh = Math.round(srcW / targetAspect);
            sx = 0;
            sy = Math.round((srcH - sh) * 0.25);
        }
        outW = 720;
        outH = 960;
    }

    resultCanvas.width = outW;
    resultCanvas.height = outH;
    ctx.clearRect(0, 0, outW, outH);

    if (studioSelectedBgColor !== 'transparent') {
        ctx.fillStyle = studioSelectedBgColor;
        ctx.fillRect(0, 0, outW, outH);
    }

    ctx.drawImage(studioTransparentFg, sx, sy, sw, sh, 0, 0, outW, outH);
}

function syncVirtualCamFreeze() {
    const resultCanvas = document.getElementById('studioResultCanvas');
    if (!resultCanvas || !studioTransparentFg) return;
    try {
        let exportCanvas = resultCanvas;
        if (studioSelectedBgColor === 'transparent') {
            exportCanvas = document.createElement('canvas');
            exportCanvas.width = resultCanvas.width;
            exportCanvas.height = resultCanvas.height;
            const eCtx = exportCanvas.getContext('2d');
            eCtx.fillStyle = '#ffffff';
            eCtx.fillRect(0, 0, exportCanvas.width, exportCanvas.height);
            eCtx.drawImage(resultCanvas, 0, 0);
        }
        const dataUrl = exportCanvas.toDataURL('image/jpeg', 0.95);
        window.dasmoAPI?.freezeVirtualCamera(dataUrl);
        isVirtualCamFrozen = true;

        const banner = document.getElementById('studioVirtualCamBanner');
        const resumeBtn = document.getElementById('btnResumeLiveCam');
        if (banner) {
            banner.style.display = 'flex';
            const label = banner.querySelector('span');
            if (label) setTextIfChanged(label, 'Streaming Photo to Virtual Cam');
        }
        if (resumeBtn) {
            setTextIfChanged(resumeBtn, 'Unfreeze');
        }
    } catch (e) {
        console.warn('[Studio] Virtual camera freeze error:', e);
    }
}

function unfreezeVirtualCam() {
    window.dasmoAPI?.unfreezeVirtualCamera();
    isVirtualCamFrozen = false;
    const banner = document.getElementById('studioVirtualCamBanner');
    const resumeBtn = document.getElementById('btnResumeLiveCam');
    if (banner) {
        const label = banner.querySelector('span');
        if (label) setTextIfChanged(label, 'Live Feed Resumed');
    }
    if (resumeBtn) {
        setTextIfChanged(resumeBtn, 'Freeze');
    }
}

function initStudioCapture() {
    const btnStudioCapture = document.getElementById('btnStudioCapture');
    const btnSnapshot = document.getElementById('btnSnapshot');
    const modal = document.getElementById('studioCaptureModal');
    const btnClose = document.getElementById('btnCloseStudioModal');
    const loadingOverlay = document.getElementById('studioLoadingOverlay');
    const resultCanvas = document.getElementById('studioResultCanvas');
    const modelSelect = document.getElementById('selectStudioModel');
    const cropSelect = document.getElementById('selectStudioCrop');
    const statusEl = document.getElementById('studioModalStatus');

    const colorPills = document.querySelectorAll('.studio-color-pill');
    const customColorInput = document.getElementById('studioCustomColorInput');
    const customHexLabel = document.getElementById('studioCustomHex');
    const btnApplyCustomColor = document.getElementById('btnApplyStudioCustomColor');
    const btnResumeLiveCam = document.getElementById('btnResumeLiveCam');

    const btnCopy = document.getElementById('btnCopyStudioImage');
    const btnSaveJpg = document.getElementById('btnSaveStudioJpg');
    const btnSavePng = document.getElementById('btnSaveStudioPng');
    const btnRetake = document.getElementById('btnRetakeStudioPhoto');

    async function triggerCapture() {
        const frameDataUrl = streamViewer ? streamViewer.getLatestFrameDataUrl() : null;
        if (!frameDataUrl) {
            alert('No camera feed active yet. Please tap Start Camera Stream on your phone first.');
            return;
        }

        if (modal) modal.style.display = 'flex';
        if (loadingOverlay) loadingOverlay.style.display = 'flex';
        if (statusEl) {
            setTextIfChanged(statusEl, 'Removing background with Studio AI...');
            statusEl.style.color = 'var(--swiggy-orange)';
        }

        const model = modelSelect ? modelSelect.value : 'u2netp';

        try {
            const res = await window.dasmoAPI.removeBackground({
                image: frameDataUrl,
                model: model
            });

            if (res && res.success && res.image) {
                const img = new Image();
                img.onload = () => {
                    studioTransparentFg = img;
                    if (loadingOverlay) loadingOverlay.style.display = 'none';
                    if (statusEl) {
                        setTextIfChanged(statusEl, `Ready in ${res.time_sec}s · ${res.width}×${res.height}`);
                        statusEl.style.color = 'var(--uber-green)';
                    }
                    renderStudioCanvas();
                    syncVirtualCamFreeze();
                };
                img.src = res.image;
            } else {
                if (loadingOverlay) loadingOverlay.style.display = 'none';
                if (statusEl) {
                    setTextIfChanged(statusEl, 'Processing Error');
                    statusEl.style.color = 'var(--red)';
                }
                alert('Background removal failed: ' + (res?.error || 'Unknown error'));
            }
        } catch (err) {
            if (loadingOverlay) loadingOverlay.style.display = 'none';
            if (statusEl) {
                setTextIfChanged(statusEl, 'Processing Error');
                statusEl.style.color = 'var(--red)';
            }
            alert('Error running AI background removal: ' + err.message);
        }
    }

    btnStudioCapture?.addEventListener('click', triggerCapture);
    btnSnapshot?.addEventListener('click', triggerCapture);

    btnResumeLiveCam?.addEventListener('click', () => {
        if (isVirtualCamFrozen) {
            unfreezeVirtualCam();
        } else {
            syncVirtualCamFreeze();
        }
    });

    btnClose?.addEventListener('click', () => {
        unfreezeVirtualCam();
        if (modal) modal.style.display = 'none';
    });

    btnRetake?.addEventListener('click', triggerCapture);

    window.addEventListener('keydown', (e) => {
        if (e.key === 'Escape' && modal && modal.style.display !== 'none') {
            unfreezeVirtualCam();
            modal.style.display = 'none';
        }
    });

    colorPills.forEach(pill => {
        pill.addEventListener('click', () => {
            colorPills.forEach(p => p.classList.remove('active'));
            pill.classList.add('active');
            studioSelectedBgColor = pill.getAttribute('data-color') || '#ffffff';
            renderStudioCanvas();
            syncVirtualCamFreeze();
        });
    });

    customColorInput?.addEventListener('input', (e) => {
        if (customHexLabel) setTextIfChanged(customHexLabel, e.target.value.toUpperCase());
    });

    btnApplyCustomColor?.addEventListener('click', () => {
        colorPills.forEach(p => p.classList.remove('active'));
        studioSelectedBgColor = customColorInput ? customColorInput.value : '#276ef1';
        renderStudioCanvas();
        syncVirtualCamFreeze();
    });

    modelSelect?.addEventListener('change', () => {
        if (modal && modal.style.display !== 'none' && studioTransparentFg) {
            triggerCapture();
        }
    });

    cropSelect?.addEventListener('change', () => {
        studioCropMode = cropSelect.value || 'auto';
        if (studioTransparentFg) {
            renderStudioCanvas();
            syncVirtualCamFreeze();
        }
    });

    btnCopy?.addEventListener('click', async () => {
        if (!resultCanvas) return;
        const dataUrl = resultCanvas.toDataURL('image/png');
        try {
            const res = await window.dasmoAPI.copyImageToClipboard(dataUrl);
            if (res && res.success) {
                const origText = btnCopy.innerText;
                setTextIfChanged(btnCopy, '✓ Copied! Paste with Ctrl+V');
                setTimeout(() => { setTextIfChanged(btnCopy, origText); }, 2500);
            } else {
                alert('Could not copy image: ' + (res?.error || 'Unknown'));
            }
        } catch (e) {
            alert('Copy error: ' + e.message);
        }
    });

    btnSaveJpg?.addEventListener('click', async () => {
        if (!resultCanvas) return;
        let dataUrl;
        if (studioSelectedBgColor === 'transparent') {
            const off = document.createElement('canvas');
            off.width = resultCanvas.width;
            off.height = resultCanvas.height;
            const offCtx = off.getContext('2d');
            offCtx.fillStyle = '#ffffff';
            offCtx.fillRect(0, 0, off.width, off.height);
            offCtx.drawImage(resultCanvas, 0, 0);
            dataUrl = off.toDataURL('image/jpeg', 0.95);
        } else {
            dataUrl = resultCanvas.toDataURL('image/jpeg', 0.95);
        }

        const res = await window.dasmoAPI.saveImageToFile({
            dataUrl,
            defaultName: `DASMO_STUDIO_PHOTO_${Date.now()}.jpg`
        });
        if (res && res.success) {
            const orig = btnSaveJpg.innerText;
            setTextIfChanged(btnSaveJpg, '✓ Saved JPG');
            setTimeout(() => { setTextIfChanged(btnSaveJpg, orig); }, 2000);
        }
    });

    btnSavePng?.addEventListener('click', async () => {
        if (!resultCanvas) return;
        const dataUrl = resultCanvas.toDataURL('image/png');
        const res = await window.dasmoAPI.saveImageToFile({
            dataUrl,
            defaultName: `DASMO_STUDIO_PHOTO_${Date.now()}.png`
        });
        if (res && res.success) {
            const orig = btnSavePng.innerText;
            setTextIfChanged(btnSavePng, '✓ Saved PNG');
            setTimeout(() => { setTextIfChanged(btnSavePng, orig); }, 2000);
        }
    });
}

function updateAudioRelayUI(running) {
    isAudioRelayRunning = running;
    const btn = domCache.btnStartAudioRelay || document.getElementById('btnStartAudioRelay');
    const lbl = domCache.lblAudioRelayBtn || document.getElementById('lblAudioRelayBtn');
    if (!btn || !lbl) return;
    if (running) {
        btn.style.background = 'var(--uber-green)';
        btn.style.borderColor = 'var(--uber-green)';
        btn.style.color = '#041d10';
        setTextIfChanged(lbl, 'Stop PC ➔ Phone Audio Relay');
    } else {
        btn.style.background = '';
        btn.style.borderColor = '';
        btn.style.color = '';
        setTextIfChanged(lbl, 'Start PC ➔ Phone Speaker Relay');
    }
}

function updateVirtualCamUI(running) {
    isDriverRunning = !!running;
    const badge = domCache.driverStatusBadge || document.getElementById('driverStatusBadge');
    const lbl = domCache.lblDriverBtn || document.getElementById('lblDriverBtn');
    const btn = domCache.btnStartDriver || document.getElementById('btnStartDriver');
    if (running) {
        if (badge) {
            setTextIfChanged(badge, 'Virtual Cam: Active');
            badge.style.color = 'var(--uber-green)';
        }
        if (lbl) setTextIfChanged(lbl, 'Stop Virtual Cam');
        btn?.classList.add('active');
    } else {
        if (badge) {
            setTextIfChanged(badge, 'Virtual Cam: Standby');
            badge.style.color = 'var(--text-secondary)';
        }
        if (lbl) setTextIfChanged(lbl, 'Start Virtual Cam');
        btn?.classList.remove('active');
    }
}

// Initialize on DOM load
document.addEventListener('DOMContentLoaded', async () => {
    cacheDomElements();

    const canvas = document.getElementById('videoCanvas');
    const img = document.getElementById('videoFeedImg');
    if (canvas && img) {
        streamViewer = new UltraLowLatencyStreamViewer(canvas, img);
    }

    initNavigation();
    initWindowControls();
    initDeviceDiscovery();
    initHardwareControls();
    initWebcamBgControls();
    initStudioCapture();
    initSettings();
    checkDriverEnv();

    // Sync state if Main process already silently connected & started bridges before window was opened
    if (window.dasmoAPI) {
        try {
            const existingDev = await window.dasmoAPI.getActiveDevice();
            if (existingDev && !activeDevice) {
                connectToDevice(existingDev, { skipBridgeRestart: true });
            }
            const drvStatus = await window.dasmoAPI.getDriverStatus();
            if (drvStatus) {
                updateVirtualCamUI(drvStatus.isActive);
                updateAudioRelayUI(drvStatus.isAudioActive);
            }
        } catch (_) {}
    }

    document.addEventListener('visibilitychange', () => {
        if (!document.hidden && activeDevice && streamViewer) {
            if (streamViewer.pendingBuffer && !streamViewer.isRendering) {
                streamViewer._scheduleRender();
            } else if (streamViewer.mode === 'idle' || streamViewer.mode === 'img') {
                streamViewer.start(activeDevice);
            }
        }
    });

    setInterval(updateClock, 1000);
    updateClock();
});

function updateClock() {
    const el = domCache.liveClock;
    if (el) setTextIfChanged(el, new Date().toLocaleTimeString());
}

function initNavigation() {
    const navItems = document.querySelectorAll('.nav-item');
    navItems.forEach(item => {
        item.addEventListener('click', () => {
            navItems.forEach(n => n.classList.remove('active'));
            item.classList.add('active');

            const view = item.getAttribute('data-view');
            document.querySelectorAll('.view-panel').forEach(p => p.style.display = 'none');

            if (view === 'dashboard') document.getElementById('viewDashboard').style.display = 'flex';
            if (view === 'drivers') document.getElementById('viewDrivers').style.display = 'flex';
            if (view === 'settings') {
                document.getElementById('viewSettings').style.display = 'flex';
                refreshDiagnosticLogsView();
            }
        });
    });
}

function initWindowControls() {
    document.getElementById('btnMin')?.addEventListener('click', () => window.dasmoAPI?.minimizeWindow());
    document.getElementById('btnMax')?.addEventListener('click', () => window.dasmoAPI?.maximizeWindow());
    document.getElementById('btnClose')?.addEventListener('click', () => window.dasmoAPI?.closeWindow());

    document.getElementById('btnPopout')?.addEventListener('click', () => {
        if (activeDevice) {
            window.dasmoAPI?.popoutPreview(activeDevice.streamUrl);
        } else {
            alert('Please connect to a phone stream first.');
        }
    });
}

// Auto-Discovery & Device Management
function initDeviceDiscovery() {
    const deviceListEl = document.getElementById('deviceList');

    if (window.dasmoAPI) {
        window.dasmoAPI.onDeviceFound((device) => {
            renderDiscoveredDevices();
            if ((!activeDevice || (isReconnecting && activeDevice.ip !== device.ip)) && device?.status?.is_streaming === true) {
                connectToDevice(device);
            }
        });

        window.dasmoAPI.onDeviceLost(() => {
            renderDiscoveredDevices();
        });

        window.dasmoAPI.onConnectionChanged?.((device) => {
            if (device) {
                if (!activeDevice || activeDevice.ip !== device.ip) {
                    connectToDevice(device, { skipBridgeRestart: true });
                }
            } else {
                activeDevice = null;
                streamViewer?.stop();
                updateVirtualCamUI(false);
                updateAudioRelayUI(false);
                renderDiscoveredDevices();
            }
        });

        window.dasmoAPI.onDriverStatusChange((data) => {
            updateVirtualCamUI(data && (data.status === 'running' || data.status === 'launching'));
        });

        window.dasmoAPI.onAudioStatusChange?.((data) => {
            updateAudioRelayUI(data && data.isAudioActive);
            const micBanner = document.getElementById('micMissingBanner');
            if (micBanner && data && typeof data.micMissing === 'boolean') {
                micBanner.style.display = data.micMissing ? 'flex' : 'none';
            }
        });

        window.dasmoAPI.onPhoneWake?.((wakeInfo) => {
            const ip = wakeInfo.phoneIp;
            const port = wakeInfo.port || 8080;
            if (ip) {
                const dev = {
                    id: `${ip}:${port}`,
                    ip: ip,
                    port: port,
                    name: wakeInfo.phoneName || `DASMO Phone (${ip})`,
                    status: {
                        is_streaming: true,
                        stream_mode: wakeInfo.streamMode || 'CAMERA_MIC',
                        is_camera_enabled: wakeInfo.isCameraEnabled !== undefined ? !!wakeInfo.isCameraEnabled : true,
                        is_mic_enabled: wakeInfo.isMicEnabled !== undefined ? !!wakeInfo.isMicEnabled : true
                    },
                    streamUrl: `http://${ip}:${port}/video_feed`,
                    snapshotUrl: `http://${ip}:${port}/snapshot.jpg`,
                    audioUrl: `http://${ip}:${port}/audio_feed`,
                    speakerUrl: `http://${ip}:${port}/speaker_feed`,
                    controlUrl: `http://${ip}:${port}/api/control`
                };
                saveManualDevice(dev);
                renderDiscoveredDevices();
                connectToDevice(dev, { skipBridgeRestart: true });
            }
        });

        renderDiscoveredDevices();
    }

    document.getElementById('btnScanNow')?.addEventListener('click', async () => {
        if (window.dasmoAPI) {
            deviceListEl.innerHTML = '<div style="font-size: 12px; color: var(--uber-blue); padding: 10px 8px;">Scanning Wi-Fi...</div>';
            await window.dasmoAPI.scanNetworkNow();
            setTimeout(renderDiscoveredDevices, 1200);
        }
    });

    // Manual Modal
    const modal = document.getElementById('manualConnectModal');
    const statusEl = document.getElementById('manualStatusText');

    document.getElementById('btnManualConnect')?.addEventListener('click', () => {
        if (statusEl) statusEl.innerText = '';
        modal.classList.add('open');
    });
    document.getElementById('btnCloseModal')?.addEventListener('click', () => modal.classList.remove('open'));
    document.getElementById('btnCancelManual')?.addEventListener('click', () => modal.classList.remove('open'));

    document.getElementById('btnSubmitManual')?.addEventListener('click', async () => {
        const rawIp = document.getElementById('inputManualIp').value.trim();
        const rawPort = document.getElementById('inputManualPort')?.value.trim() || '8080';
        const submitBtn = document.getElementById('btnSubmitManual');

        if (!rawIp) {
            if (statusEl) statusEl.innerHTML = '<span style="color: var(--red);">Please enter an IP address.</span>';
            return;
        }

        const { ip, port } = parseManualInput(rawIp, rawPort);
        if (!ip) {
            if (statusEl) statusEl.innerHTML = '<span style="color: var(--red);">Invalid IP address format.</span>';
            return;
        }

        if (statusEl) statusEl.innerHTML = `<span style="color: var(--uber-blue);">Connecting to http://${ip}:${port}...</span>`;
        if (submitBtn) submitBtn.disabled = true;

        try {
            const controller = new AbortController();
            const timeoutId = setTimeout(() => controller.abort(), 3000);

            const res = await fetch(`http://${ip}:${port}/status.json?_t=${Date.now()}`, {
                signal: controller.signal
            });
            clearTimeout(timeoutId);

            if (res.ok) {
                const data = await res.json();
                const dev = {
                    id: `${ip}:${port}`,
                    ip: ip,
                    port: port,
                    name: data.device_name || data.model || data.app || `DASMO Phone (${ip})`,
                    streamUrl: `http://${ip}:${port}/video_feed`,
                    snapshotUrl: `http://${ip}:${port}/snapshot.jpg`,
                    audioUrl: `http://${ip}:${port}/audio_feed`,
                    speakerUrl: `http://${ip}:${port}/speaker_feed`,
                    controlUrl: `http://${ip}:${port}/api/control`
                };
                saveManualDevice(dev);
                modal.classList.remove('open');
                if (statusEl) statusEl.innerText = '';
                connectToDevice(dev);
            } else {
                throw new Error(`HTTP ${res.status}`);
            }
        } catch (err) {
            const dev = {
                id: `${ip}:${port}`,
                ip: ip,
                port: port,
                name: `DASMO Phone (${ip})`,
                streamUrl: `http://${ip}:${port}/video_feed`,
                snapshotUrl: `http://${ip}:${port}/snapshot.jpg`,
                audioUrl: `http://${ip}:${port}/audio_feed`,
                speakerUrl: `http://${ip}:${port}/speaker_feed`,
                controlUrl: `http://${ip}:${port}/api/control`
            };
            saveManualDevice(dev);
            modal.classList.remove('open');
            if (statusEl) statusEl.innerText = '';
            connectToDevice(dev);
        } finally {
            if (submitBtn) submitBtn.disabled = false;
        }
    });
}

function parseManualInput(rawIp, rawPort) {
    let clean = (rawIp || '').trim();
    clean = clean.replace(/^https?:\/\//i, '');
    clean = clean.replace(/\/.*$/, '');

    let port = parseInt(rawPort, 10) || 8080;

    if (clean.includes(':')) {
        const parts = clean.split(':');
        clean = parts[0].trim();
        const p = parseInt(parts[1], 10);
        if (p > 0 && p <= 65535) port = p;
    }

    return { ip: clean, port: port };
}

function getSavedManualDevices() {
    try {
        const raw = localStorage.getItem('dasmo_manual_devices');
        return raw ? JSON.parse(raw) : [];
    } catch (_) {
        return [];
    }
}

function saveManualDevice(dev) {
    try {
        const normName = (dev.name || '').trim().toLowerCase();
        const isGeneric = !normName || normName.startsWith('dasmo phone (');
        const list = getSavedManualDevices().filter(d => {
            if (d.ip === dev.ip) return false;
            if (!isGeneric && (d.name || '').trim().toLowerCase() === normName) return false;
            return true;
        });
        list.unshift(dev);
        localStorage.setItem('dasmo_manual_devices', JSON.stringify(list.slice(0, 4)));
    } catch (_) {}
}

function removeManualDevice(ip) {
    try {
        const list = getSavedManualDevices().filter(d => d.ip !== ip);
        localStorage.setItem('dasmo_manual_devices', JSON.stringify(list));
        renderDiscoveredDevices();
    } catch (_) {}
}

async function renderDiscoveredDevices() {
    const listEl = document.getElementById('deviceList');
    if (!listEl) return;

    const mdnsDevices = window.dasmoAPI ? await window.dasmoAPI.getDiscoveredDevices() : [];
    const manualDevices = getSavedManualDevices();

    const onlineNames = new Set(
        mdnsDevices
            .map(d => (d.name || '').trim().toLowerCase())
            .filter(n => n && !n.startsWith('dasmo phone ('))
    );

    const seenSavedNames = new Set();
    const allDevices = [...mdnsDevices];
    manualDevices.forEach(m => {
        const nameKey = (m.name || '').trim().toLowerCase();
        const isGeneric = !nameKey || nameKey.startsWith('dasmo phone (');
        const alreadyOnlineByIp = allDevices.some(d => d.ip === m.ip);
        const alreadyOnlineByName = !isGeneric && onlineNames.has(nameKey);
        const duplicateSavedName = !isGeneric && seenSavedNames.has(nameKey);

        if (!alreadyOnlineByIp && !alreadyOnlineByName && !duplicateSavedName) {
            if (!isGeneric) seenSavedNames.add(nameKey);
            allDevices.push(m);
        }
    });

    if (allDevices.length === 0) {
        listEl.innerHTML = '<div style="font-size: 12px; color: var(--text-muted); padding: 10px 8px;">No phone detected yet. Open DASMO on Android &amp; tap Start.</div>';
        return;
    }

    listEl.innerHTML = '';
    allDevices.forEach(dev => {
        const isCurrent = activeDevice && activeDevice.ip === dev.ip;
        const isManual = !mdnsDevices.some(d => d.ip === dev.ip);
        const badgeText = isCurrent ? (isReconnecting ? 'Reconnecting' : 'Connected') : (isManual ? 'Saved' : 'Online');
        const badgeCls = isCurrent && !isReconnecting ? 'badge-connected' : 'badge-available';
        const card = document.createElement('div');
        card.className = `device-card ${isCurrent ? 'active' : ''}`;
        card.innerHTML = `
            <div class="device-card-header">
                <span class="device-name">${dev.name}</span>
                <div style="display:flex;align-items:center;gap:4px;">
                    <span class="device-badge ${badgeCls}">${badgeText}</span>
                    ${isManual && !isCurrent ? `<button class="btn-remove-saved" title="Remove saved device" style="background:transparent;border:none;color:var(--text-muted);cursor:pointer;font-size:13px;line-height:1;padding:0 2px;">×</button>` : ''}
                </div>
            </div>
            <div class="device-meta">
                <span>${dev.ip}:${dev.port}</span>
                <span>${isCurrent ? (isReconnecting ? '● Retrying' : '● Active') : 'Tap to Link'}</span>
            </div>
        `;
        card.addEventListener('click', (e) => {
            if (e.target && e.target.classList?.contains('btn-remove-saved')) {
                e.stopPropagation();
                removeManualDevice(dev.ip);
                return;
            }
            connectToDevice(dev);
        });
        listEl.appendChild(card);
    });
}

function handlePhoneStreamStopped() {
    if (!activeDevice) return;
    activeDevice = null;
    isReconnecting = false;
    consecutiveFailures = 0;
    if (statusPollInterval) {
        clearInterval(statusPollInterval);
        statusPollInterval = null;
    }
    document.getElementById('reconnectOverlay')?.remove();

    streamViewer?.stop();
    window.dasmoAPI?.stopVirtualCamera?.();
    window.dasmoAPI?.stopAudioBridge?.();
    window.dasmoAPI?.setActiveDevice?.(null);

    updateVirtualCamUI(false);
    updateAudioRelayUI(false);
    if (domCache.livePill) domCache.livePill.className = 'live-indicator live-off';
    if (domCache.pulseDot) domCache.pulseDot.style.background = 'var(--text-muted)';
    setTextIfChanged(domCache.txtLiveStatus, 'Ready to Pair');
    setTextIfChanged(domCache.activePhoneName, 'Waiting for phone');
    setTextIfChanged(domCache.activePhoneIp, 'Tap Start in phone app');
    renderDiscoveredDevices();
}

function connectToDevice(device, options = {}) {
    activeDevice = device;
    isReconnecting = false;
    consecutiveFailures = 0;
    document.getElementById('reconnectOverlay')?.remove();
    if (!options.skipBridgeRestart) {
        window.dasmoAPI?.setActiveDevice(device);
    }

    setTextIfChanged(domCache.activePhoneName, device.name);
    setTextIfChanged(domCache.activePhoneIp, `${device.ip}:${device.port}`);

    if (domCache.livePill) domCache.livePill.className = 'live-indicator live-on';
    if (domCache.pulseDot) domCache.pulseDot.style.background = 'var(--uber-green)';
    setTextIfChanged(domCache.txtLiveStatus, 'AirLink Active');

    const wantCam = device.status?.is_camera_enabled !== undefined ? !!device.status.is_camera_enabled : true;
    const wantMic = device.status?.is_mic_enabled !== undefined ? !!device.status.is_mic_enabled : true;
    const resolvedInitMode = device.status?.stream_mode || (!wantCam ? 'MIC_ONLY' : (!wantMic ? 'CAMERA_ONLY' : 'CAMERA_MIC'));
    updateStreamModeUI(resolvedInitMode);
    lastSyncedBridgeMode = resolvedInitMode;

    if (streamViewer) {
        if (wantCam) {
            if (streamViewer.connectedDevice?.ip !== device.ip || streamViewer.mode === 'idle' || streamViewer.mode === 'mic_only') {
                streamViewer.start(device);
            }
        } else {
            streamViewer.showMicOnlyPlaceholder();
        }
    } else if (wantCam) {
        const videoImg = document.getElementById('videoFeedImg');
        if (videoImg) {
            videoImg.src = `${device.streamUrl}?_t=${Date.now()}`;
        }
    }

    if (!options.skipBridgeRestart) {
        const addr = `${device.ip}:${device.port}`;
        if (wantMic && !isAudioRelayRunning) {
            window.dasmoAPI?.startAudioBridge(addr);
            updateAudioRelayUI(true);
        } else if (!wantMic && isAudioRelayRunning) {
            window.dasmoAPI?.stopAudioBridge();
            updateAudioRelayUI(false);
        }
        if (wantCam && !isDriverRunning && window.dasmoAPI) {
            window.dasmoAPI.startVirtualCamera(addr);
            updateVirtualCamUI(true);
        } else if (!wantCam && isDriverRunning && window.dasmoAPI) {
            window.dasmoAPI.stopVirtualCamera();
            updateVirtualCamUI(false);
        }
    }

    renderDiscoveredDevices();
    startStatusPolling();
}

function updatePauseVideoUi(paused) {
    const btn = domCache.btnPauseVideo;
    const lbl = domCache.lblPauseVideo;
    if (paused) {
        btn?.classList.add('danger');
        if (lbl) setTextIfChanged(lbl, 'Resume Video');
    } else {
        btn?.classList.remove('danger');
        if (lbl) setTextIfChanged(lbl, 'Pause Video');
    }
}

function initHardwareControls() {
    domCache.btnPauseVideo?.addEventListener('click', async () => {
        isVideoPaused = !isVideoPaused;
        sendControl('pause_video', isVideoPaused ? 'true' : 'false');
        updatePauseVideoUi(isVideoPaused);

        if (isVideoPaused) {
            const frameDataUrl = streamViewer ? streamViewer.getLatestFrameDataUrl() : null;
            if (frameDataUrl && window.dasmoAPI?.freezeVirtualCamera) {
                try { await window.dasmoAPI.freezeVirtualCamera(frameDataUrl); } catch (_) {}
            }
        } else if (window.dasmoAPI?.unfreezeVirtualCamera) {
            try { await window.dasmoAPI.unfreezeVirtualCamera(); } catch (_) {}
        }
    });

    domCache.btnMuteMic?.addEventListener('click', () => {
        isMicMuted = !isMicMuted;
        sendControl('mute', isMicMuted ? 'true' : 'false');
        if (isMicMuted) {
            domCache.btnMuteMic?.classList.add('danger');
            setTextIfChanged(domCache.lblMuteMic, 'Unmute Mic');
        } else {
            domCache.btnMuteMic?.classList.remove('danger');
            setTextIfChanged(domCache.lblMuteMic, 'Mute Mic');
        }
    });

    domCache.btnSpeaker?.addEventListener('click', () => {
        isSpeakerOn = !isSpeakerOn;
        sendControl('speaker', isSpeakerOn ? 'true' : 'false');
        setTextIfChanged(domCache.lblSpeaker, isSpeakerOn ? 'Speaker: ON' : 'Speaker: OFF');
    });

    domCache.btnFlipCam?.addEventListener('click', () => sendControl('flip', ''));
    domCache.btnTorch?.addEventListener('click', () => sendControl('torch', ''));

    domCache.sliderZoom?.addEventListener('input', (e) => {
        const val = e.target.value;
        setTextIfChanged(domCache.valZoom, `${val}x`);
        setTextIfChanged(domCache.hudZoomLabel, `Zoom ${val}x`);
        sendControlThrottled('zoom', val);
    });

    domCache.sliderGain?.addEventListener('input', (e) => {
        const val = e.target.value;
        setTextIfChanged(domCache.valGain, `${val}x`);
        sendControlThrottled('gain', val);
    });

    domCache.sliderSpeakerVol?.addEventListener('input', (e) => {
        const val = e.target.value;
        setTextIfChanged(domCache.valSpeakerVol, `${Math.round(val * 100)}%`);
        sendControlThrottled('volume', val);
    });

    domCache.btnAutoAudio?.addEventListener('click', () => sendControl('routing', 'AUTO'));
    domCache.btnLoudspeaker?.addEventListener('click', () => sendControl('routing', 'SPEAKERPHONE'));
    domCache.btnEarpiece?.addEventListener('click', () => sendControl('routing', 'EARPIECE'));

    domCache.btnModeCamMic?.addEventListener('click', () => {
        updateStreamModeUI('CAMERA_MIC');
        sendControl('mode', 'CAMERA_MIC');
    });
    domCache.btnModeCamOnly?.addEventListener('click', () => {
        updateStreamModeUI('CAMERA_ONLY');
        sendControl('mode', 'CAMERA_ONLY');
    });
    domCache.btnModeMicOnly?.addEventListener('click', () => {
        updateStreamModeUI('MIC_ONLY');
        sendControl('mode', 'MIC_ONLY');
    });
    domCache.btnModeScreen?.addEventListener('click', () => {
        sendControl('mode', 'SCREEN_SHARE');
        if (domCache.hudResolution) {
            setTextIfChanged(domCache.hudResolution, 'Approve Screen Share on Phone...');
        }
    });

    domCache.btnFitAuto?.addEventListener('click', () => setPortalFitMode('auto'));
    domCache.btnFitSquare?.addEventListener('click', () => setPortalFitMode('square'));
    domCache.btnFitPassport?.addEventListener('click', () => setPortalFitMode('passport'));
    domCache.btnFitWide?.addEventListener('click', () => setPortalFitMode('wide'));
    domCache.btnFitFull?.addEventListener('click', () => setPortalFitMode('fit'));

    domCache.btnStartAudioRelay?.addEventListener('click', () => {
        if (!activeDevice) {
            alert('Please connect to your phone first.');
            return;
        }
        if (!isAudioRelayRunning) {
            window.dasmoAPI?.startAudioBridge(`${activeDevice.ip}:${activeDevice.port}`);
            updateAudioRelayUI(true);
        } else {
            window.dasmoAPI?.stopAudioBridge();
            updateAudioRelayUI(false);
        }
    });

    domCache.btnStartDriver?.addEventListener('click', toggleVirtualCameraDriver);

    // Single clean listener per driver button (shares runAudioDriverInstallUi across Dashboard, Banner & Drivers tab)
    const envText = document.getElementById('envStatusText');
    const audioStatus = document.getElementById('audioDriverStatusText');

    async function runAudioDriverInstallUi(lblEl, resetText) {
        if (lblEl) setTextIfChanged(lblEl, 'Installing Driver (Approve UAC Prompt)...');
        if (audioStatus) setTextIfChanged(audioStatus, 'Installing DASMO Virtual Microphone (Approve UAC prompt)...');
        let res = null;
        try {
            res = await window.dasmoAPI?.installAudioDriver();
            if (res && res.success) {
                if (lblEl) setTextIfChanged(lblEl, '✓ Virtual Mic Ready!');
                if (audioStatus) {
                    setTextIfChanged(audioStatus, `● ${res.message || 'DASMO Virtual Microphone Ready'}`);
                    audioStatus.style.color = 'var(--uber-green)';
                }
            } else {
                const msg = (res && res.message) || 'Setup cancelled or failed.';
                if (lblEl) setTextIfChanged(lblEl, resetText);
                if (audioStatus) {
                    setTextIfChanged(audioStatus, `⚠ ${msg}`);
                    audioStatus.style.color = 'var(--swiggy-orange)';
                }
                const descEl = document.getElementById('micMissingDesc');
                if (descEl) setTextIfChanged(descEl, msg);
            }
        } catch (err) {
            if (lblEl) setTextIfChanged(lblEl, resetText);
            if (audioStatus) setTextIfChanged(audioStatus, `Error: ${err.message}`);
        }
        await checkDriverEnv();
        if (activeDevice && res && res.success) {
            const addr = `${activeDevice.ip}:${activeDevice.port}`;
            window.dasmoAPI?.stopAudioBridge?.();
            setTimeout(() => window.dasmoAPI?.startAudioBridge?.(addr), 350);
        }
    }

    document.getElementById('btnQuickSetupMic')?.addEventListener('click', () => {
        runAudioDriverInstallUi(document.getElementById('lblQuickSetupMic'), 'Install Phone Mic Driver for Win+H (1-Click Setup)');
    });

    document.getElementById('btnBannerSetupMic')?.addEventListener('click', () => {
        runAudioDriverInstallUi(document.getElementById('lblBannerSetupMic'), 'Enable Phone Mic in Windows');
    });

    document.getElementById('btnInstallAudioDriver')?.addEventListener('click', () => {
        runAudioDriverInstallUi(document.getElementById('btnInstallAudioDriver'), '1-Click Setup Mic');
    });

    document.getElementById('btnInstallDeps')?.addEventListener('click', async () => {
        const btn = document.getElementById('btnInstallDeps');
        if (btn) setTextIfChanged(btn, 'Installing...');
        if (envText) setTextIfChanged(envText, 'Installing Python packages (OpenCV, pyvirtualcam, audio)...');
        try {
            await window.dasmoAPI?.installDriverDependencies();
            if (btn) setTextIfChanged(btn, '✓ Installed');
            if (envText) {
                setTextIfChanged(envText, '✓ Dependencies installed and ready!');
                envText.style.color = 'var(--uber-green)';
            }
        } catch (e) {
            if (btn) setTextIfChanged(btn, 'Install Packages');
            if (envText) {
                setTextIfChanged(envText, `Install error: ${e.message}`);
                envText.style.color = 'var(--red)';
            }
        }
    });

    document.getElementById('btnInstallCamDriver')?.addEventListener('click', async () => {
        const btn = document.getElementById('btnInstallCamDriver');
        if (btn) setTextIfChanged(btn, 'Installing...');
        try {
            const res = await window.dasmoAPI?.installCameraDriver();
            if (envText) {
                setTextIfChanged(envText, (res && res.message) || '✓ Camera driver configured!');
                envText.style.color = res && res.success ? 'var(--uber-green)' : 'var(--swiggy-orange)';
            }
        } catch (e) {
            if (envText) setTextIfChanged(envText, `Error: ${e.message}`);
        }
        if (btn) setTextIfChanged(btn, 'Register Camera Driver');
        await checkDriverEnv();
    });

    document.getElementById('btnConfigureDeviceNames')?.addEventListener('click', async () => {
        const btn = document.getElementById('btnConfigureDeviceNames');
        if (btn) setTextIfChanged(btn, 'Configuring...');
        try {
            const res = await window.dasmoAPI?.configureDeviceNames();
            if (audioStatus) setTextIfChanged(audioStatus, (res && res.message) || '✓ Hardware branding applied!');
        } catch (e) {
            if (audioStatus) setTextIfChanged(audioStatus, `Error: ${e.message}`);
        }
        if (btn) setTextIfChanged(btn, 'Brand All Devices');
        await checkDriverEnv();
    });

    document.getElementById('btnUninstallAudioDriver')?.addEventListener('click', async () => {
        if (!confirm('Completely uninstall DASMO Virtual Audio device from Windows?')) return;
        try {
            const res = await window.dasmoAPI?.uninstallAudioDriver();
            if (audioStatus) setTextIfChanged(audioStatus, (res && res.message) || 'Virtual audio removed.');
            await checkDriverEnv();
        } catch (e) {
            if (audioStatus) setTextIfChanged(audioStatus, `Error: ${e.message}`);
        }
    });
}

const throttledControls = new Map();
function sendControlThrottled(action, value = '', delayMs = 50) {
    if (!activeDevice) return;
    if (throttledControls.has(action)) {
        clearTimeout(throttledControls.get(action));
    }
    const timer = setTimeout(() => {
        sendControl(action, value);
        throttledControls.delete(action);
    }, delayMs);
    throttledControls.set(action, timer);
}

function sendControl(action, value = '') {
    if (!activeDevice) return;
    const url = `http://${activeDevice.ip}:${activeDevice.port}/api/control?action=${encodeURIComponent(action)}&value=${encodeURIComponent(value)}`;
    fetch(url).catch(() => {});
}

let consecutiveFailures = 0;
let isReconnecting = false;
let lastScanDuringReconnect = 0;

function parseTelemetrySafe(rawText) {
    try {
        return JSON.parse(rawText);
    } catch (e) {
        // Resilient recovery if an older Android APK sent UTF-16 length in Content-Length (truncating closing chars)
        const trimmed = (rawText || '').trim();
        const cut = trimmed.lastIndexOf(',"');
        if (trimmed.startsWith('{') && cut > 0) {
            return JSON.parse(trimmed.slice(0, cut) + '}');
        }
        throw e;
    }
}

function startStatusPolling() {
    if (statusPollInterval) clearInterval(statusPollInterval);
    consecutiveFailures = 0;
    isReconnecting = false;

    statusPollInterval = setInterval(async () => {
        if (!activeDevice) return;
        const pingStart = performance.now();
        try {
            const controller = new AbortController();
            const timeoutId = setTimeout(() => controller.abort(), 1800);
            const res = await fetch(`http://${activeDevice.ip}:${activeDevice.port}/status.json?_t=${Date.now()}`, {
                cache: 'no-store',
                signal: controller.signal
            });
            clearTimeout(timeoutId);

            if (res.ok) {
                const rtt = Math.round(performance.now() - pingStart);
                const rawText = await res.text();
                const data = parseTelemetrySafe(rawText);
                consecutiveFailures = 0;

                if (data.is_streaming === false) {
                    handlePhoneStreamStopped();
                    return;
                }

                const wantCam = data.is_camera_enabled !== undefined ? !!data.is_camera_enabled : true;
                const wantMic = data.is_mic_enabled !== undefined ? !!data.is_mic_enabled : true;
                const resolvedMode = data.stream_mode || (!wantCam ? 'MIC_ONLY' : (!wantMic ? 'CAMERA_ONLY' : 'CAMERA_MIC'));
                const modeChanged = resolvedMode !== lastSyncedBridgeMode;
                updateStreamModeUI(resolvedMode);

                if (modeChanged || isReconnecting) {
                    lastSyncedBridgeMode = resolvedMode;
                    const addr = `${activeDevice.ip}:${activeDevice.port}`;
                    if (wantCam) {
                        window.dasmoAPI?.startVirtualCamera(addr);
                        updateVirtualCamUI(true);
                    } else {
                        window.dasmoAPI?.stopVirtualCamera();
                        updateVirtualCamUI(false);
                        streamViewer?.showMicOnlyPlaceholder();
                    }

                    if (wantMic) {
                        window.dasmoAPI?.startAudioBridge(addr);
                        updateAudioRelayUI(true);
                    } else {
                        window.dasmoAPI?.stopAudioBridge();
                        updateAudioRelayUI(false);
                    }
                }

                if (isReconnecting) {
                    isReconnecting = false;
                    if (domCache.livePill) domCache.livePill.className = 'live-indicator live-on';
                    if (domCache.pulseDot) domCache.pulseDot.style.background = 'var(--uber-green)';
                    setTextIfChanged(domCache.txtLiveStatus, 'AirLink Active');
                    document.getElementById('reconnectOverlay')?.remove();
                    renderDiscoveredDevices();

                    if (wantCam) {
                        streamViewer?.start(activeDevice);
                    }
                } else if (data.is_streaming && wantCam && streamViewer && !document.hidden) {
                    const noFramesYet = (Date.now() - (streamViewer.lastFrameAt || 0)) > 4000;
                    if (streamViewer.mode === 'idle' || streamViewer.mode === 'mic_only' || (streamViewer.mode === 'img' && noFramesYet)) {
                        streamViewer.start(activeDevice);
                    }
                } else if (!wantCam && streamViewer && streamViewer.mode !== 'mic_only') {
                    streamViewer.showMicOnlyPlaceholder();
                }

                setTextIfChanged(domCache.telLatency, `${rtt}ms`);
                if (domCache.hudLatency) {
                    setTextIfChanged(domCache.hudLatency, `<${Math.max(12, rtt)}ms Real-Time`);
                    domCache.hudLatency.style.color = rtt < 45 ? 'var(--uber-green)' : (rtt < 100 ? 'var(--amber)' : 'var(--red)');
                }

                const fpsVal = typeof data.fps === 'number' ? data.fps.toFixed(1) : (data.fps || '30.0');
                setTextIfChanged(domCache.telFps, `${fpsVal}`);
                setTextIfChanged(domCache.telBitrate, `${data.bitrate_kbps || 0} kbps`);

                const clientCount = typeof data.clients === 'number' ? data.clients : 1;
                setTextIfChanged(domCache.telClients, clientCount === 1 ? '1 PC' : `${clientCount} PCs`);

                if (data.device_name) {
                    setTextIfChanged(domCache.activePhoneName, data.device_name);
                }

                if (data.battery_pct !== undefined) {
                    const temp = (data.battery_temp && data.battery_temp > 0) ? ` (${Math.round(data.battery_temp)}°C)` : '';
                    setTextIfChanged(domCache.telBattery, `${data.battery_pct}%${temp}`);
                }

                if (data.resolution) {
                    setTextIfChanged(domCache.hudResolution, `${data.resolution} · ${fpsVal} FPS`);
                }

                if (data.zoom_ratio !== undefined && document.activeElement !== domCache.sliderZoom) {
                    const zoomVal = Number(data.zoom_ratio).toFixed(1);
                    if (domCache.sliderZoom) domCache.sliderZoom.value = zoomVal;
                    setTextIfChanged(domCache.valZoom, `${zoomVal}x`);
                    setTextIfChanged(domCache.hudZoomLabel, `Zoom ${zoomVal}x`);
                }

                if (data.is_torch_on !== undefined && domCache.btnTorch) {
                    if (data.is_torch_on) {
                        domCache.btnTorch.classList.add('active');
                    } else {
                        domCache.btnTorch.classList.remove('active');
                    }
                }

                const micMuted = data.is_mic_muted !== undefined ? data.is_mic_muted : isMicMuted;
                if (micMuted) {
                    if (domCache.vuMeterBar) domCache.vuMeterBar.style.width = '0%';
                    setTextIfChanged(domCache.txtMicLevel, 'MUTED');
                } else {
                    const db = typeof data.mic_db === 'number' ? data.mic_db : -60.0;
                    const vuPct = Math.max(0, Math.min(100, Math.round(((db + 60) / 60) * 100)));
                    if (domCache.vuMeterBar) domCache.vuMeterBar.style.width = `${vuPct}%`;
                    setTextIfChanged(domCache.txtMicLevel, `${db.toFixed(1)} dB`);
                }

                if (data.is_video_paused !== undefined && data.is_video_paused !== isVideoPaused) {
                    isVideoPaused = data.is_video_paused;
                    updatePauseVideoUi(isVideoPaused);
                    if (isVideoPaused) {
                        const frameDataUrl = streamViewer ? streamViewer.getLatestFrameDataUrl() : null;
                        if (frameDataUrl) window.dasmoAPI?.freezeVirtualCamera(frameDataUrl);
                    } else {
                        window.dasmoAPI?.unfreezeVirtualCamera();
                    }
                }

                if (data.is_mic_muted !== undefined && data.is_mic_muted !== isMicMuted) {
                    isMicMuted = data.is_mic_muted;
                    if (isMicMuted) {
                        domCache.btnMuteMic?.classList.add('danger');
                        setTextIfChanged(domCache.lblMuteMic, 'Unmute Mic');
                    } else {
                        domCache.btnMuteMic?.classList.remove('danger');
                        setTextIfChanged(domCache.lblMuteMic, 'Mute Mic');
                    }
                }

                if (data.is_speaker_on !== undefined && data.is_speaker_on !== isSpeakerOn) {
                    isSpeakerOn = data.is_speaker_on;
                    setTextIfChanged(domCache.lblSpeaker, isSpeakerOn ? 'Speaker: ON' : 'Speaker: OFF');
                }

                if (data.mic_gain !== undefined && document.activeElement !== domCache.sliderGain) {
                    const gainVal = Number(data.mic_gain).toFixed(1);
                    if (domCache.sliderGain) domCache.sliderGain.value = gainVal;
                    setTextIfChanged(domCache.valGain, `${gainVal}x`);
                }
                if (data.speaker_volume !== undefined && document.activeElement !== domCache.sliderSpeakerVol) {
                    const volVal = Number(data.speaker_volume);
                    if (domCache.sliderSpeakerVol) domCache.sliderSpeakerVol.value = volVal;
                    setTextIfChanged(domCache.valSpeakerVol, `${Math.round(volVal * 100)}%`);
                }

                const audioDevName = data.audio_output_name || data.audio_output_device || 'Phone Speaker';
                const hasHp = data.has_headphones === true;
                if (domCache.activeAudioDevice) {
                    setTextIfChanged(domCache.activeAudioDevice, audioDevName);
                    domCache.activeAudioDevice.style.color = hasHp ? 'var(--uber-green)' : 'var(--text-primary)';
                }
                if (domCache.txtAudioOutputDevice) {
                    setTextIfChanged(domCache.txtAudioOutputDevice, audioDevName);
                    domCache.txtAudioOutputDevice.style.color = hasHp ? 'var(--uber-green)' : 'var(--text-primary)';
                }

                const curRouting = (data.audio_routing || 'AUTO').toUpperCase();
                if (domCache.btnAutoAudio && domCache.btnLoudspeaker && domCache.btnEarpiece) {
                    domCache.btnAutoAudio.style.background = curRouting === 'AUTO' ? 'var(--uber-blue)' : '';
                    domCache.btnAutoAudio.style.color = curRouting === 'AUTO' ? '#fff' : '';
                    domCache.btnLoudspeaker.style.background = curRouting === 'SPEAKERPHONE' ? 'var(--uber-blue)' : '';
                    domCache.btnLoudspeaker.style.color = curRouting === 'SPEAKERPHONE' ? '#fff' : '';
                    domCache.btnEarpiece.style.background = curRouting === 'EARPIECE' ? 'var(--uber-blue)' : '';
                    domCache.btnEarpiece.style.color = curRouting === 'EARPIECE' ? '#fff' : '';
                }
            } else {
                throw new Error('HTTP ' + res.status);
            }
        } catch (err) {
            consecutiveFailures++;
            if (consecutiveFailures >= 3 && !isReconnecting) {
                isReconnecting = true;
                if (domCache.livePill) domCache.livePill.className = 'live-indicator live-standby';
                if (domCache.pulseDot) domCache.pulseDot.style.background = 'var(--amber)';
                setTextIfChanged(domCache.txtLiveStatus, 'Reconnecting...');
                renderDiscoveredDevices();

                const viewfinder = document.querySelector('.viewfinder-wrapper');
                if (viewfinder && !document.getElementById('reconnectOverlay')) {
                    const overlay = document.createElement('div');
                    overlay.id = 'reconnectOverlay';
                    overlay.style.cssText = 'position:absolute;inset:0;background:rgba(11,11,15,0.84);backdrop-filter:blur(6px);display:flex;flex-direction:column;align-items:center;justify-content:center;color:#fff;z-index:20;';
                    overlay.innerHTML = `
                        <div style="font-size:15px;font-weight:700;margin-bottom:6px;color:var(--amber);">Reconnecting AirLink...</div>
                        <div style="font-size:12px;color:var(--text-secondary);">Waiting for ${activeDevice.name} (${activeDevice.ip})</div>
                    `;
                    viewfinder.appendChild(overlay);
                }
            }
            if (isReconnecting && (Date.now() - lastScanDuringReconnect > 6000)) {
                lastScanDuringReconnect = Date.now();
                window.dasmoAPI?.scanNetworkNow?.();
            }
        }
    }, 1000);
}

async function checkDriverEnv() {
    const envText = document.getElementById('envStatusText');
    const audioStatus = document.getElementById('audioDriverStatusText');
    const quickMicBtn = document.getElementById('btnQuickSetupMic');
    const quickMicLbl = document.getElementById('lblQuickSetupMic');
    if (!window.dasmoAPI) return;

    const env = await window.dasmoAPI.checkDriverEnvironment();
    if (envText) {
        if (env.hasPython && env.hasPackages && env.hasCamDriver && env.hasMicDriver) {
            setTextIfChanged(envText, '✓ Python, Virtual Camera & Virtual Microphone Ready');
            envText.style.color = 'var(--uber-green)';
        } else if (env.hasPython && env.hasPackages) {
            setTextIfChanged(envText, env.message || 'Windows Virtual Driver Setup Needed');
            envText.style.color = 'var(--swiggy-orange)';
        } else if (env.hasPython) {
            setTextIfChanged(envText, 'Python found — click Install Packages to finish setup');
            envText.style.color = 'var(--swiggy-orange)';
        } else {
            setTextIfChanged(envText, 'Python not found in PATH — install Python 3.10+ from python.org');
            envText.style.color = 'var(--red)';
        }
    }

    if (audioStatus) {
        if (env.hasMicDriver) {
            setTextIfChanged(audioStatus, `● Virtual Mic Active: "${env.micDeviceName || 'DASMO Virtual Microphone'}" (Win+H Ready)`);
            audioStatus.style.color = 'var(--uber-green)';
        } else {
            setTextIfChanged(audioStatus, '⚠ Not Installed Yet — Click "1-Click Setup Mic" so Win+H & apps see your Phone Mic');
            audioStatus.style.color = 'var(--swiggy-orange)';
        }
    }

    if (quickMicBtn && quickMicLbl) {
        if (env.hasMicDriver) {
            setTextIfChanged(quickMicLbl, '✓ Phone Mic Active in Windows (Re-configure)');
            quickMicBtn.style.borderColor = 'rgba(6, 193, 103, 0.35)';
            quickMicBtn.style.color = 'var(--uber-green)';
        } else {
            setTextIfChanged(quickMicLbl, '⚠ Install Phone Mic Driver for Win+H (1-Click Setup)');
            quickMicBtn.style.borderColor = 'rgba(252, 128, 25, 0.6)';
            quickMicBtn.style.color = 'var(--swiggy-orange)';
        }
    }

    const micBanner = document.getElementById('micMissingBanner');
    if (micBanner) {
        micBanner.style.display = env.hasMicDriver ? 'none' : 'flex';
    }
}

function toggleVirtualCameraDriver() {
    if (!activeDevice) {
        alert('Please connect to your phone first.');
        return;
    }

    const deviceAddress = `${activeDevice.ip}:${activeDevice.port || 8080}`;
    if (!isDriverRunning) {
        window.dasmoAPI?.startVirtualCamera(deviceAddress);
        window.dasmoAPI?.startAudioBridge(deviceAddress);
        updateVirtualCamUI(true);
        updateAudioRelayUI(true);
    } else {
        window.dasmoAPI?.stopVirtualCamera();
        window.dasmoAPI?.stopAudioBridge();
        updateVirtualCamUI(false);
        updateAudioRelayUI(false);
    }
}

async function initSettings() {
    const chkAutoStart = document.getElementById('chkAutoStart');
    if (chkAutoStart && window.dasmoAPI) {
        const autoStart = await window.dasmoAPI.getAutoStart();
        chkAutoStart.checked = autoStart;
        chkAutoStart.addEventListener('change', async (e) => {
            await window.dasmoAPI.setAutoStart(e.target.checked);
        });
    }

    document.getElementById('selResolution')?.addEventListener('change', (e) => {
        sendControl('resolution', e.target.value);
    });

    if (window.dasmoAPI?.getAppVersion) {
        window.dasmoAPI.getAppVersion().then(v => {
            const el = document.getElementById('desktopVersionText');
            if (el) setTextIfChanged(el, `Current: v${v}`);
            const modalCur = document.getElementById('modalCurrentVer');
            if (modalCur) setTextIfChanged(modalCur, `Current: v${v}`);
        }).catch(() => {});
    }

    document.getElementById('btnCheckDesktopUpdates')?.addEventListener('click', () => checkDesktopUpdates(true));
    document.getElementById('btnCloseUpdateModal')?.addEventListener('click', () => {
        document.getElementById('desktopUpdateModal')?.classList.remove('open');
    });
    document.getElementById('btnRemindLater')?.addEventListener('click', () => {
        document.getElementById('desktopUpdateModal')?.classList.remove('open');
    });

    setTimeout(() => checkDesktopUpdates(false), 3000);
    initDiagnosticLogs();
}

async function refreshDiagnosticLogsView() {
    const pathEl = document.getElementById('logsFolderPath');
    const preEl = document.getElementById('diagnosticLogsPreview');
    if (!window.dasmoAPI?.getLogsInfo) return;
    try {
        const info = await window.dasmoAPI.getLogsInfo();
        if (pathEl && info?.logsDir) {
            setTextIfChanged(pathEl, `Folder: ${info.logsDir}`);
        }
        if (preEl) {
            setTextIfChanged(preEl, info?.preview || 'No log entries recorded yet.');
            preEl.scrollTop = preEl.scrollHeight;
        }
    } catch (err) {
        if (preEl) setTextIfChanged(preEl, `Failed to load logs: ${err?.message || err}`);
    }
}

function initDiagnosticLogs() {
    document.getElementById('btnRefreshLogs')?.addEventListener('click', () => {
        refreshDiagnosticLogsView();
    });

    document.getElementById('btnOpenLogsFolder')?.addEventListener('click', async () => {
        await window.dasmoAPI?.openLogsFolder?.();
    });

    const copyBtn = document.getElementById('btnCopyDiagnosticLogs');
    copyBtn?.addEventListener('click', async () => {
        const res = await window.dasmoAPI?.copyDiagnosticLogs?.();
        if (res?.success && copyBtn) {
            const orig = copyBtn.innerText;
            copyBtn.innerText = 'Copied!';
            setTimeout(() => { copyBtn.innerText = orig; }, 1600);
        }
    });

    refreshDiagnosticLogsView();
}

async function checkDesktopUpdates(isManual = false) {
    const versionText = document.getElementById('desktopVersionText');
    if (isManual && versionText) {
        setTextIfChanged(versionText, 'Checking GitHub Releases...');
    }

    if (!window.dasmoAPI) return;

    try {
        const updateInfo = await window.dasmoAPI.checkForUpdates();
        const currentVer = (updateInfo && updateInfo.currentVersion) || (await window.dasmoAPI.getAppVersion?.()) || '1.7.7';
        const modalCur = document.getElementById('modalCurrentVer');
        if (modalCur) setTextIfChanged(modalCur, `Current: v${currentVer}`);

        if (updateInfo && updateInfo.isUpdateAvailable) {
            setTextIfChanged(document.getElementById('modalLatestVer'), `Latest: v${updateInfo.latestVersion}`);
            setTextIfChanged(document.getElementById('modalReleaseTitle'), updateInfo.releaseTitle || 'DASMO Studio Update');
            setTextIfChanged(document.getElementById('modalReleaseNotes'), updateInfo.releaseNotes || 'Bug fixes and improvements.');

            document.getElementById('btnDownloadMsi').onclick = () => {
                const url = updateInfo.msiUrl || updateInfo.exeUrl || updateInfo.releaseUrl;
                window.dasmoAPI.openExternal(url);
                document.getElementById('desktopUpdateModal')?.classList.remove('open');
            };

            if (isManual) {
                document.getElementById('desktopUpdateModal')?.classList.add('open');
            }
            if (versionText) {
                setTextIfChanged(versionText, `Update Available: v${updateInfo.latestVersion}`);
                versionText.style.color = 'var(--uber-green)';
            }
        } else {
            if (versionText) {
                setTextIfChanged(versionText, `Current: v${currentVer} (Up to date)`);
                versionText.style.color = 'var(--text-secondary)';
            }
            if (isManual) {
                alert(`You are already on the latest version of DASMO CYBER CAPTURE (v${currentVer}).`);
            }
        }
    } catch (e) {
        if (isManual) {
            alert('Could not check for updates. Please check your internet connection.');
        }
    }
}

// ==============================================================================
// ULTRA-LOW LATENCY REAL-TIME STREAM VIEWER (GPU-Aware)
// ==============================================================================
class UltraLowLatencyStreamViewer {
    constructor(canvasEl, fallbackImgEl) {
        this.canvas = canvasEl;
        this.ctx = canvasEl.getContext('2d', { alpha: false, desynchronized: true });
        this.img = fallbackImgEl;
        this.ws = null;
        this.fetchAbort = null;
        this.isRendering = false;
        this.pendingBuffer = null;
        this.connectedDevice = null;
        this.mode = 'idle';
        this.renderCount = 0;
        this.lastFpsMeasure = Date.now();
        this.measuredFps = 0;
        this.latestRawCanvas = null;
        this.lastFrameAt = 0;
        this.retryTimer = null;
    }

    setBg() {}

    start(device) {
        this.stop();
        this.connectedDevice = device;
        const wsUrl = `ws://${device.ip}:${device.port}/ws/video`;
        this._tryConnectWebSocket(wsUrl, device);
    }

    _tryConnectWebSocket(wsUrl, device) {
        try {
            this.ws = new WebSocket(wsUrl);
            this.ws.binaryType = 'arraybuffer';

            let wsOpened = false;
            const timeout = setTimeout(() => {
                if (!wsOpened) {
                    if (this.ws) {
                        try { this.ws.close(); } catch (_) {}
                        this.ws = null;
                    }
                    this._startFetchStream(device);
                }
            }, 3000);

            this.ws.onopen = () => {
                wsOpened = true;
                clearTimeout(timeout);
                this.mode = 'ws';
            };

            this.ws.onmessage = (event) => {
                if (typeof event.data === 'string') {
                    try {
                        const msg = JSON.parse(event.data);
                        if (msg && msg.event === 'stream_stopped') {
                            handlePhoneStreamStopped();
                            return;
                        }
                    } catch (_) {}
                } else if (event.data instanceof ArrayBuffer) {
                    this.lastFrameAt = Date.now();
                    this.pendingBuffer = event.data;
                    if (!this.isRendering && !document.hidden) {
                        this._scheduleRender();
                    }
                }
            };

            this.ws.onerror = () => {
                clearTimeout(timeout);
                if (!wsOpened) {
                    const now = Date.now();
                    if (now - lastStreamLogAt > 10000) {
                        lastStreamLogAt = now;
                        logRenderer('warn', 'StreamViewer', `WebSocket connect failed for ${device.ip}:${device.port}, falling back to HTTP stream`);
                    }
                    this._startFetchStream(device);
                }
            };

            this.ws.onclose = () => {
                if (this.mode === 'ws') {
                    if (activeDevice && activeDevice.ip === device.ip) {
                        setTimeout(() => {
                            if (activeDevice && activeDevice.ip === device.ip && this.mode !== 'idle') {
                                this._tryConnectWebSocket(wsUrl, device);
                            }
                        }, 1200);
                    }
                }
            };
        } catch (err) {
            this._startFetchStream(device);
        }
    }

    async _startFetchStream(device) {
        this.mode = 'fetch';
        this.fetchAbort = new AbortController();
        const url = `${device.streamUrl}?_t=${Date.now()}`;

        try {
            const response = await fetch(url, {
                signal: this.fetchAbort.signal,
                cache: 'no-store'
            });
            if (!response.body) throw new Error('ReadableStream unsupported');

            const reader = response.body.getReader();
            let accumulatedChunks = [];
            let totalLength = 0;

            while (this.mode === 'fetch') {
                const { done, value } = await reader.read();
                if (done) break;

                accumulatedChunks.push(value);
                totalLength += value.length;

                if (totalLength > 1000) {
                    const merged = new Uint8Array(totalLength);
                    let offset = 0;
                    for (const chunk of accumulatedChunks) {
                        merged.set(chunk, offset);
                        offset += chunk.length;
                    }

                    let soi = -1;
                    let eoi = -1;
                    for (let i = 0; i < merged.length - 1; i++) {
                        if (merged[i] === 0xFF && merged[i + 1] === 0xD8) {
                            soi = i;
                        } else if (merged[i] === 0xFF && merged[i + 1] === 0xD9 && soi !== -1) {
                            eoi = i + 2;
                        }
                    }

                    if (soi !== -1 && eoi !== -1 && eoi > soi) {
                        const jpegFrame = merged.slice(soi, eoi);
                        this.lastFrameAt = Date.now();
                        this.pendingBuffer = jpegFrame.buffer;
                        if (!this.isRendering && !document.hidden) {
                            this._scheduleRender();
                        }
                        const remainder = merged.slice(eoi);
                        accumulatedChunks = [remainder];
                        totalLength = remainder.length;
                    } else if (totalLength > 500000) {
                        accumulatedChunks = [];
                        totalLength = 0;
                    }
                }
            }
        } catch (e) {
            if (e.name !== 'AbortError') {
                this._fallbackToImg(device);
            }
        }
    }

    _fallbackToImg(device) {
        this.mode = 'img';
        this._showImg();
        if (this.img && device) {
            this.img.onload = () => {
                this.lastFrameAt = Date.now();
            };
            this.img.onerror = () => {
                const now = Date.now();
                if (now - lastStreamLogAt > 10000) {
                    lastStreamLogAt = now;
                    logRenderer('warn', 'StreamViewer', `MJPEG stream frame error for ${device.ip}:${device.port}`);
                }
                if (!this.retryTimer && activeDevice && activeDevice.ip === device.ip && this.mode === 'img') {
                    this.retryTimer = setTimeout(() => {
                        this.retryTimer = null;
                        if (activeDevice && activeDevice.ip === device.ip) {
                            this.start(activeDevice);
                        }
                    }, 2200);
                }
            };
            this.img.src = `${device.streamUrl}?_t=${Date.now()}`;
        }
        // Automatically upgrade back to low-latency WebSocket stream cleanly
        if (!this.retryTimer && activeDevice && activeDevice.ip === device.ip) {
            this.retryTimer = setTimeout(() => {
                this.retryTimer = null;
                if (activeDevice && activeDevice.ip === device.ip && this.mode === 'img') {
                    this.start(activeDevice);
                }
            }, 3500);
        }
    }

    _scheduleRender() {
        if (this.isRendering || !this.pendingBuffer || document.hidden) return;
        this.isRendering = true;

        requestAnimationFrame(async () => {
            const buf = this.pendingBuffer;
            this.pendingBuffer = null;

            if (isVideoPaused || document.hidden) {
                this.isRendering = false;
                return;
            }

            if (buf) {
                try {
                    const blob = new Blob([buf], { type: 'image/jpeg' });
                    const bitmap = await createImageBitmap(blob);

                    if (this.canvas.width !== bitmap.width || this.canvas.height !== bitmap.height) {
                        this.canvas.width = bitmap.width;
                        this.canvas.height = bitmap.height;
                    }

                    this.ctx.drawImage(bitmap, 0, 0);
                    if (this.renderCount === 0) {
                        this._showCanvas();
                    }
                    bitmap.close();

                    this.renderCount++;
                    const now = Date.now();
                    if (now - this.lastFpsMeasure >= 1000) {
                        this.measuredFps = Math.round((this.renderCount * 1000) / (now - this.lastFpsMeasure));
                        this.renderCount = 0;
                        this.lastFpsMeasure = now;
                    }
                } catch (_) {
                    if (this.renderCount === 0 && this.connectedDevice) {
                        this._fallbackToImg(this.connectedDevice);
                    }
                }
            }

            this.isRendering = false;
            if (this.pendingBuffer && !document.hidden) {
                this._scheduleRender();
            }
        });
    }

    _showCanvas() {
        if (this.canvas) this.canvas.style.display = 'block';
        if (this.img) this.img.style.display = 'none';
    }

    _showImg() {
        if (this.canvas) this.canvas.style.display = 'none';
        if (this.img) this.img.style.display = 'block';
    }

    showMicOnlyPlaceholder() {
        this.stop();
        this.mode = 'mic_only';
        if (this.img) {
            this.img.src = "data:image/svg+xml;utf8,<svg xmlns='http://www.w3.org/2000/svg' width='640' height='360' viewBox='0 0 640 360'><rect width='640' height='360' fill='%230b0b0f'/><circle cx='320' cy='140' r='36' fill='%2306c167' fill-opacity='0.16' stroke='%2306c167' stroke-width='2'/><text x='50%25' y='56%25' font-family='sans-serif' font-weight='700' font-size='17' fill='%2306c167' text-anchor='middle' dominant-baseline='middle'>Mic-Only AirLink Active</text><text x='50%25' y='65%25' font-family='sans-serif' font-size='12' fill='%23a6a6b8' text-anchor='middle' dominant-baseline='middle'>48kHz Low-Latency Voice Streaming · Camera Standby</text></svg>";
        }
    }

    stop() {
        this.mode = 'idle';
        if (this.retryTimer) {
            clearTimeout(this.retryTimer);
            this.retryTimer = null;
        }
        if (this.ws) {
            try { this.ws.close(); } catch (_) {}
            this.ws = null;
        }
        if (this.fetchAbort) {
            try { this.fetchAbort.abort(); } catch (_) {}
            this.fetchAbort = null;
        }
        this.pendingBuffer = null;
        this.isRendering = false;
        this._showImg();
        if (this.img) {
            this.img.src = "data:image/svg+xml;utf8,<svg xmlns='http://www.w3.org/2000/svg' width='640' height='360' viewBox='0 0 640 360'><rect width='640' height='360' fill='%230b0b0f'/><text x='50%25' y='47%25' font-family='sans-serif' font-weight='600' font-size='16' fill='%23ffffff' text-anchor='middle' dominant-baseline='middle'>Waiting for Phone Stream</text><text x='50%25' y='56%25' font-family='sans-serif' font-size='12' fill='%236e6e80' text-anchor='middle' dominant-baseline='middle'>Open DASMO on Android and tap Start Camera Stream</text></svg>";
        }
    }

    getLatestFrameDataUrl() {
        if (this.latestRawCanvas && this.latestRawCanvas.width > 0 && this.latestRawCanvas.height > 0) {
            return this.latestRawCanvas.toDataURL('image/jpeg', 0.95);
        }
        if (this.canvas && this.canvas.width > 0 && this.canvas.height > 0) {
            return this.canvas.toDataURL('image/jpeg', 0.95);
        }
        if (this.img && this.img.complete && this.img.naturalWidth > 0) {
            const off = document.createElement('canvas');
            off.width = this.img.naturalWidth;
            off.height = this.img.naturalHeight;
            const ctx = off.getContext('2d');
            ctx.drawImage(this.img, 0, 0);
            return off.toDataURL('image/jpeg', 0.95);
        }
        return null;
    }
}
