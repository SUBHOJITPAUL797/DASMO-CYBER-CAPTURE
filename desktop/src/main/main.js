const { app, BrowserWindow, ipcMain, Tray, Menu, nativeImage, shell, clipboard, dialog, screen } = require('electron');
const { spawn, exec, execFile } = require('child_process');
const path = require('path');
const os = require('os');
const fs = require('fs');
const http = require('http');
const { NetworkDiscoveryEngine } = require('./discovery');
const { HardwareDriverBridge, getDriverScriptPath, resolvePythonExecutable } = require('./bridge');
const { BackgroundRemovalManager } = require('./bg_manager');
const { checkForDesktopUpdates } = require('./updater');
const { WakeServer } = require('./wake_server');

function isSilentArgv(argvList) {
    const args = argvList || [];
    return args.some(a =>
        a === '--hidden' ||
        a === '--minimized' ||
        a === '--background' ||
        a.startsWith('--wake-ip=')
    );
}

function sendLocalControlRequest(pathname, timeoutMs = 800) {
    return new Promise((resolve) => {
        const req = http.get({
            host: '127.0.0.1',
            port: 8089,
            path: pathname,
            timeout: timeoutMs
        }, (res) => {
            res.resume();
            resolve(res.statusCode >= 200 && res.statusCode < 300);
        });
        req.on('error', () => resolve(false));
        req.on('timeout', () => {
            req.destroy();
            resolve(false);
        });
    });
}

let gotTheLock = app.requestSingleInstanceLock();
let wantMainWindowVisible = !isSilentArgv(process.argv);

let mainWindow = null;
let popoutWindow = null;
let tray = null;
let discoveryEngine = null;
let driverBridge = null;
let bgManager = null;
let wakeServer = null;
let activeConnectedDevice = null;
let isRendererReady = false;
const pendingRendererMessages = [];

const PENDING_WAKE_FILE = path.join(os.tmpdir(), 'dasmo_pending_wake.json');

function sendToRenderer(channel, payload) {
    if (mainWindow && !mainWindow.isDestroyed() && isRendererReady) {
        try {
            mainWindow.webContents.send(channel, payload);
        } catch (e) {
            console.warn('[IPC Send Warning]', e.message);
        }
    } else {
        // Keep last message per channel for state sync once renderer finishes loading
        const idx = pendingRendererMessages.findIndex(m => m.channel === channel);
        if (idx >= 0) pendingRendererMessages.splice(idx, 1);
        pendingRendererMessages.push({ channel, payload });
    }
}

function flushPendingRendererMessages() {
    if (!mainWindow || mainWindow.isDestroyed() || !isRendererReady) return;
    while (pendingRendererMessages.length > 0) {
        const msg = pendingRendererMessages.shift();
        try {
            mainWindow.webContents.send(msg.channel, msg.payload);
        } catch (_) {}
    }
    if (activeConnectedDevice) {
        try {
            mainWindow.webContents.send('connection:changed', activeConnectedDevice);
        } catch (_) {}
    }
    if (driverBridge) {
        const st = driverBridge.getStatus();
        try {
            mainWindow.webContents.send('driver:status_change', {
                status: st.status,
                message: st.isActive ? 'DASMO CYBER CAPTURE Virtual Camera active in Windows!' : 'Virtual camera stopped'
            });
            mainWindow.webContents.send('driver:audio_status_change', {
                isAudioActive: st.isAudioActive,
                deviceIp: st.deviceIp
            });
        } catch (_) {}
    }
}

function createMainWindow(forceVisible = false) {
    if (forceVisible) {
        wantMainWindowVisible = true;
    }
    const shouldShow = forceVisible || wantMainWindowVisible;
    isRendererReady = false;
    mainWindow = new BrowserWindow({
        width: 1120,
        height: 760,
        minWidth: 880,
        minHeight: 620,
        backgroundColor: '#0b0b0f',
        title: 'DASMO CYBER CAPTURE',
        show: shouldShow,
        icon: path.join(__dirname, '../renderer/assets/icon.png'),
        frame: false,
        titleBarStyle: 'hidden',
        webPreferences: {
            preload: path.join(__dirname, 'preload.js'),
            nodeIntegration: false,
            contextIsolation: true,
            webSecurity: false,
            backgroundThrottling: false // Keep stream state & IPC responsive while in background tray
        }
    });

    mainWindow.loadFile(path.join(__dirname, '../renderer/index.html'));

    mainWindow.webContents.once('did-finish-load', () => {
        isRendererReady = true;
        flushPendingRendererMessages();
        if (wantMainWindowVisible) {
            openAndFocusMainWindow();
        }
    });

    mainWindow.once('ready-to-show', () => {
        if (wantMainWindowVisible) {
            openAndFocusMainWindow();
        }
    });

    mainWindow.webContents.on('render-process-gone', () => {
        const shouldReopen = wantMainWindowVisible;
        try {
            if (mainWindow && !mainWindow.isDestroyed()) {
                mainWindow.destroy();
            }
        } catch (_) {}
        mainWindow = null;
        isRendererReady = false;
        if (shouldReopen && !app.isQuitting) {
            createMainWindow(true);
        }
    });

    mainWindow.on('closed', () => {
        mainWindow = null;
        isRendererReady = false;
    });

    mainWindow.on('close', (event) => {
        if (!app.isQuitting) {
            event.preventDefault();
            wantMainWindowVisible = false;
            mainWindow.hide();
        }
        return false;
    });
}

function ensureWindowOnVisibleDisplay(win) {
    try {
        const bounds = win.getBounds();
        const displays = screen.getAllDisplays();
        const intersectsAny = displays.some(d => {
            const area = d.workArea;
            return (
                bounds.x < area.x + area.width - 40 &&
                bounds.x + bounds.width > area.x + 40 &&
                bounds.y < area.y + area.height - 40 &&
                bounds.y + bounds.height > area.y + 40
            );
        });
        if (!intersectsAny) {
            win.center();
        }
    } catch (_) {}
}

function openAndFocusMainWindow() {
    wantMainWindowVisible = true;
    if (!mainWindow || mainWindow.isDestroyed()) {
        createMainWindow(true);
        return;
    }

    try {
        if (mainWindow.isMinimized()) {
            mainWindow.restore();
        }
        ensureWindowOnVisibleDisplay(mainWindow);
        mainWindow.setSkipTaskbar(false);
        if (!mainWindow.isVisible()) {
            mainWindow.show();
        }
        mainWindow.moveTop?.();
        mainWindow.setAlwaysOnTop(true);
        app.focus?.({ steal: true });
        mainWindow.focus();
        setTimeout(() => {
            if (mainWindow && !mainWindow.isDestroyed()) {
                try {
                    mainWindow.setAlwaysOnTop(false);
                    mainWindow.focus();
                } catch (_) {}
            }
        }, 120);
    } catch (e) {
        console.warn('[Window Focus Warning]', e.message);
        try {
            mainWindow.destroy();
        } catch (_) {}
        mainWindow = null;
        createMainWindow(true);
    }
}

function createPopoutWindow(streamUrl) {
    if (popoutWindow) {
        popoutWindow.focus();
        return;
    }

    popoutWindow = new BrowserWindow({
        width: 520,
        height: 320,
        minWidth: 320,
        minHeight: 200,
        alwaysOnTop: true,
        backgroundColor: '#0b0b0f',
        title: 'DASMO Live Camera',
        frame: true,
        webPreferences: {
            preload: path.join(__dirname, 'preload.js'),
            contextIsolation: true,
            backgroundThrottling: false
        }
    });

    popoutWindow.loadURL(`data:text/html;charset=utf-8,${encodeURIComponent(`
        <!DOCTYPE html>
        <html>
        <head>
            <title>DASMO Live Camera</title>
            <style>
                body { margin: 0; background: #0b0b0f; overflow: hidden; display: flex; align-items: center; justify-content: center; height: 100vh; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif; }
                canvas, img { width: 100%; height: 100%; object-fit: contain; }
                .hud { position: absolute; top: 12px; left: 12px; color: #fff; font-size: 11px; font-weight: 600; background: rgba(18,18,24,0.8); backdrop-filter: blur(8px); padding: 5px 10px; border-radius: 99px; border: 1px solid rgba(255,255,255,0.12); pointer-events: none; z-index: 10; display: flex; align-items: center; gap: 6px; }
                .dot { width: 7px; height: 7px; border-radius: 50%; background: #06c167; }
            </style>
        </head>
        <body>
            <div class="hud"><span class="dot"></span>DASMO CAMERA · LIVE</div>
            <canvas id="cv" style="display:none;"></canvas>
            <img id="im" src="${streamUrl}" alt="Live Camera Stream" />
            <script>
                const cv = document.getElementById('cv');
                const im = document.getElementById('im');
                const ctx = cv.getContext('2d', { alpha: false, desynchronized: true });
                const wsUrl = '${streamUrl}'.replace(/^http:/, 'ws:').replace(/\\/video_feed.*$/, '/ws/video');
                let pending = null;
                let rendering = false;
                try {
                    const ws = new WebSocket(wsUrl);
                    ws.binaryType = 'arraybuffer';
                    ws.onopen = () => { cv.style.display = 'block'; im.style.display = 'none'; };
                    ws.onmessage = (e) => {
                        if (e.data instanceof ArrayBuffer) {
                            pending = e.data;
                            if (!rendering) render();
                        }
                    };
                    function render() {
                        if (!pending || rendering) return;
                        rendering = true;
                        const buf = pending;
                        pending = null;
                        createImageBitmap(new Blob([buf], { type: 'image/jpeg' })).then(bm => {
                            if (cv.width !== bm.width || cv.height !== bm.height) { cv.width = bm.width; cv.height = bm.height; }
                            ctx.drawImage(bm, 0, 0);
                            bm.close();
                            rendering = false;
                            if (pending) render();
                        }).catch(() => { rendering = false; });
                    }
                } catch(_) {}
            </script>
        </body>
        </html>
    `)}`);

    popoutWindow.on('closed', () => {
        popoutWindow = null;
    });
}

function createTray() {
    const iconPath = path.join(__dirname, '../renderer/assets/icon.png');
    let trayIcon = nativeImage.createFromPath(iconPath);
    if (trayIcon.isEmpty()) {
        trayIcon = nativeImage.createEmpty();
    } else {
        trayIcon = trayIcon.resize({ width: 16, height: 16 });
    }

    tray = new Tray(trayIcon);
    tray.setToolTip('DASMO CYBER CAPTURE // Wireless AirLink');

    updateTrayMenu();

    tray.on('click', () => {
        openAndFocusMainWindow();
    });

    tray.on('double-click', () => {
        openAndFocusMainWindow();
    });
}

function updateTrayMenu() {
    if (!tray) return;
    const isConnected = !!activeConnectedDevice;
    const camRunning = driverBridge ? driverBridge.getStatus().isActive : false;
    const deviceName = isConnected ? activeConnectedDevice.name : 'Standby · Ready for Phone';

    tray.setToolTip(
        isConnected
            ? `DASMO CYBER CAPTURE — Connected: ${deviceName}${camRunning ? ' (Camera Active)' : ''}`
            : 'DASMO CYBER CAPTURE — Standby in Background'
    );

    const contextMenu = Menu.buildFromTemplate([
        { label: `● ${deviceName}${camRunning ? ' · Camera Active' : ''}`, enabled: false },
        { type: 'separator' },
        {
            label: 'Open DASMO Cyber Capture',
            click: () => openAndFocusMainWindow()
        },
        {
            label: 'Quick Controls',
            submenu: [
                {
                    label: 'Pause Camera (Freeze Frame)',
                    type: 'checkbox',
                    click: () => sendPhoneControl('pause_video', 'true')
                },
                {
                    label: 'Mute Microphone',
                    type: 'checkbox',
                    click: () => sendPhoneControl('mute', 'true')
                },
                {
                    label: 'Mute Phone Speaker',
                    type: 'checkbox',
                    click: () => sendPhoneControl('speaker', 'false')
                },
                {
                    label: 'Flip Camera (Front/Rear)',
                    click: () => sendPhoneControl('flip', '')
                }
            ]
        },
        {
            label: 'Virtual Hardware Bridge',
            submenu: [
                {
                    label: 'Start "DASMO CAMERA" & Audio',
                    click: () => {
                        if (activeConnectedDevice) {
                            const addr = `${activeConnectedDevice.ip}:${activeConnectedDevice.port || 8080}`;
                            driverBridge.startVirtualCamera(addr);
                            driverBridge.startAudioBridge(addr);
                        }
                    }
                },
                {
                    label: 'Stop Virtual Hardware',
                    click: () => {
                        driverBridge.stopVirtualCamera();
                        driverBridge.stopAudioBridge();
                    }
                }
            ]
        },
        { type: 'separator' },
        {
            label: isConnected ? 'Disconnect Phone' : 'Scan Wi-Fi for Phone',
            click: () => {
                if (isConnected) {
                    activeConnectedDevice = null;
                    discoveryEngine?.setIsConnected(false);
                    driverBridge.stopVirtualCamera();
                    driverBridge.stopAudioBridge();
                    updateTrayMenu();
                    sendToRenderer('connection:changed', null);
                } else {
                    discoveryEngine?.scanLocalSubnet();
                }
            }
        },
        {
            label: 'Quit DASMO Cyber Capture',
            click: () => {
                app.isQuitting = true;
                driverBridge?.stopVirtualCamera();
                driverBridge?.stopAudioBridge();
                discoveryEngine?.stopDiscovery();
                app.quit();
            }
        }
    ]);

    tray.setContextMenu(contextMenu);
}

function sendPhoneControl(action, value = '') {
    if (!activeConnectedDevice) return;
    const ip = activeConnectedDevice.ip;
    const port = activeConnectedDevice.port || 8080;
    const url = `http://${ip}:${port}/api/control?action=${encodeURIComponent(action)}&value=${encodeURIComponent(value)}`;

    http.get(url, (res) => res.resume()).on('error', (err) => {
        console.warn('[Phone Control Error]', err.message);
    });
}

/**
 * Connects and launches Virtual Camera + Audio Bridge directly from the Node main process.
 * Ensures camera & microphone input work seamlessly even when Desktop UI is completely hidden in tray!
 */
async function connectAndStartBridgesInMain(phoneIp, port = 8080, phoneName = 'DASMO Phone', forceWake = false, wakeMeta = {}) {
    if (!phoneIp || phoneIp === '127.0.0.1' || phoneIp === '0.0.0.0') return null;

    let probed = await discoveryEngine?.probeIp(phoneIp, port);
    if (!probed && forceWake) {
        probed = discoveryEngine?.probeAndRegisterDevice(phoneIp, port, phoneName, {
            is_streaming: true,
            stream_mode: wakeMeta.streamMode || 'CAMERA_MIC',
            is_camera_enabled: wakeMeta.isCameraEnabled !== undefined ? wakeMeta.isCameraEnabled : true,
            is_mic_enabled: wakeMeta.isMicEnabled !== undefined ? wakeMeta.isMicEnabled : true
        });
    }
    if (!probed) return null;

    const isStreaming = forceWake || probed.status?.is_streaming === true;
    if (!isStreaming) {
        return probed;
    }

    const wantCamera = probed.status?.is_camera_enabled !== undefined
        ? !!probed.status.is_camera_enabled
        : (wakeMeta.isCameraEnabled !== undefined ? !!wakeMeta.isCameraEnabled : true);
    const wantMic = probed.status?.is_mic_enabled !== undefined
        ? !!probed.status.is_mic_enabled
        : (wakeMeta.isMicEnabled !== undefined ? !!wakeMeta.isMicEnabled : true);

    const deviceAddr = `${probed.ip}:${probed.port || 8080}`;
    const alreadyConnectedSameIp = activeConnectedDevice && activeConnectedDevice.ip === probed.ip;

    activeConnectedDevice = probed;
    discoveryEngine?.setIsConnected(true);
    discoveryEngine?.saveLastKnownPhone(probed.ip, probed.port || 8080, probed.name);

    // Sync Virtual Camera & Audio Bridge strictly to requested solo/dual stream mode
    if (wantCamera) {
        driverBridge?.startVirtualCamera(deviceAddr);
    } else {
        driverBridge?.stopVirtualCamera();
    }

    if (wantMic) {
        driverBridge?.startAudioBridge(deviceAddr);
    } else {
        driverBridge?.stopAudioBridge();
    }

    updateTrayMenu();

    sendToRenderer('wake:phone_opened', {
        phoneIp: probed.ip,
        port: probed.port || 8080,
        phoneName: probed.name,
        forceConnect: true,
        streamMode: probed.status?.stream_mode || wakeMeta.streamMode || 'CAMERA_MIC',
        isCameraEnabled: wantCamera,
        isMicEnabled: wantMic
    });
    if (!alreadyConnectedSameIp) {
        sendToRenderer('connection:changed', probed);
    }

    return probed;
}

function ensureWakeWatchdogRegisteredAndRunning() {
    try {
        const watchdogScript = getDriverScriptPath('dasmo_wake_listener.pyw');
        if (!fs.existsSync(watchdogScript)) return;

        const pythonExe = resolvePythonExecutable();
        let launcherExe = pythonExe;
        if (pythonExe.toLowerCase().endsWith('python.exe')) {
            const pythonw = pythonExe.slice(0, -'python.exe'.length) + 'pythonw.exe';
            if (fs.existsSync(pythonw)) {
                launcherExe = pythonw;
            }
        }

        // Register in HKCU Run so wake listener starts with Windows even if main app is later exited
        const regCmd = `reg add "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run" /v DasmoCyberWakeWatchdog /t REG_SZ /d "\\"${launcherExe}\\" \\"${watchdogScript}\\"" /f`;
        exec(regCmd, { windowsHide: true }, () => {});

        // Start watchdog silently if not already active (dasmo_wake_listener enforces single-instance lock)
        const child = spawn(launcherExe, [watchdogScript], {
            detached: true,
            stdio: 'ignore',
            windowsHide: true
        });
        child.unref();
    } catch (e) {
        console.warn('[Main] Wake watchdog setup notice:', e.message);
    }
}

function handleWakeArgsOrPendingFile(argvList) {
    try {
        let wakeIp = '';
        let wakePort = 8080;
        let wakeName = '';

        for (const arg of (argvList || [])) {
            if (arg.startsWith('--wake-ip=')) wakeIp = arg.slice('--wake-ip='.length).trim();
            if (arg.startsWith('--wake-port=')) wakePort = parseInt(arg.slice('--wake-port='.length), 10) || 8080;
            if (arg.startsWith('--wake-name=')) wakeName = arg.slice('--wake-name='.length).trim();
        }

        if (!wakeIp && fs.existsSync(PENDING_WAKE_FILE)) {
            const raw = fs.readFileSync(PENDING_WAKE_FILE, 'utf-8');
            const parsed = JSON.parse(raw);
            if (parsed && parsed.phoneIp && (Date.now() / 1000 - (parsed.timestamp || 0)) < 25) {
                wakeIp = parsed.phoneIp;
                wakePort = parsed.port || 8080;
                wakeName = parsed.phoneName || '';
            }
            try { fs.unlinkSync(PENDING_WAKE_FILE); } catch (_) {}
        }

        if (wakeIp) {
            console.log(`[Main] Processing cold-start wake target: ${wakeIp}:${wakePort}`);
            connectAndStartBridgesInMain(wakeIp, wakePort, wakeName || `DASMO Phone (${wakeIp})`, true);
        }
    } catch (_) {}
}

function startMainLifecycle() {
    app.on('second-instance', (event, commandLine) => {
        if (app.isReady()) {
            handleWakeArgsOrPendingFile(commandLine);
        }
        if (isSilentArgv(commandLine)) {
            return;
        }
        wantMainWindowVisible = true;
        if (app.isReady()) {
            openAndFocusMainWindow();
        }
    });

    app.whenReady().then(() => {
        const userDataDir = app.getPath('userData');
        discoveryEngine = new NetworkDiscoveryEngine(userDataDir);
        driverBridge = new HardwareDriverBridge();
        bgManager = new BackgroundRemovalManager();

        // Warm up AI background removal worker in background
        setTimeout(() => {
            bgManager?.startWorker();
        }, 2000);

        createMainWindow();
        createTray();

        // Auto-Wake Server: Listens on UDP 8089 and HTTP 8089 for phone Start Stream pulses & local /show
        wakeServer = new WakeServer();
        wakeServer.on('wake', ({ phoneIp, port, phoneName, protocol, streamMode, isCameraEnabled, isMicEnabled }) => {
            console.log(`[Main] Silent background auto-connect triggered by ${phoneName} (${phoneIp}) via ${protocol} [${streamMode}]`);
            if (phoneIp) {
                connectAndStartBridgesInMain(phoneIp, port || 8080, phoneName, true, { streamMode, isCameraEnabled, isMicEnabled });
            }
        });
        wakeServer.on('show', () => {
            openAndFocusMainWindow();
        });
        wakeServer.start();

        // Register Electron tray autostart (--hidden) and lightweight pythonw wake watchdog
        try {
            const settings = app.getLoginItemSettings({ path: process.execPath, args: ['--hidden'] });
            if (!settings.openAtLogin) {
                app.setLoginItemSettings({
                    openAtLogin: true,
                    path: process.execPath,
                    args: ['--hidden']
                });
            }
        } catch (_) {}

        setTimeout(() => {
            ensureWakeWatchdogRegisteredAndRunning();
            handleWakeArgsOrPendingFile(process.argv);
        }, 800);

        discoveryEngine.on('device_discovered', (device) => {
            sendToRenderer('discovery:device_found', device);

            // Auto-connect & sync active bridges strictly matching phone's stream mode (Cam+Mic, Cam-Only, or Mic-Only)
            if (device?.status?.is_streaming === true) {
                const st = driverBridge.getStatus();
                const wantCam = device.status?.is_camera_enabled !== undefined ? !!device.status.is_camera_enabled : true;
                const wantMic = device.status?.is_mic_enabled !== undefined ? !!device.status.is_mic_enabled : true;
                const needsSync = !activeConnectedDevice ||
                    (activeConnectedDevice.ip === device.ip && ((wantCam !== st.isActive) || (wantMic !== st.isAudioActive)));
                if (needsSync) {
                    connectAndStartBridgesInMain(device.ip, device.port || 8080, device.name, false);
                }
            }
        });

        discoveryEngine.on('device_lost', (deviceId) => {
            sendToRenderer('discovery:device_lost', deviceId);
        });

        driverBridge.on('status_change', (data) => {
            sendToRenderer('driver:status_change', data);
            updateTrayMenu();
        });

        driverBridge.on('audio_status_change', (data) => {
            sendToRenderer('driver:audio_status_change', data);
        });

        discoveryEngine.startDiscovery();

        app.on('activate', () => {
            if (!mainWindow || mainWindow.isDestroyed()) {
                createMainWindow(true);
            } else {
                openAndFocusMainWindow();
            }
        });
    });

    app.on('before-quit', () => {
        app.isQuitting = true;
        try {
            wakeServer?.stop();
            bgManager?.stopWorker();
            driverBridge?.stopVirtualCamera();
            driverBridge?.stopAudioBridge();
            discoveryEngine?.stopDiscovery();
        } catch (_) {}
    });

    app.on('window-all-closed', () => {
        // Keep app running in system tray on Windows
    });
}

async function resolveSecondaryLaunch() {
    if (isSilentArgv(process.argv)) {
        const wakeIpArg = (process.argv || []).find(a => a.startsWith('--wake-ip='));
        if (wakeIpArg) {
            const wakeIp = wakeIpArg.slice('--wake-ip='.length).trim();
            const portArg = (process.argv || []).find(a => a.startsWith('--wake-port='));
            const nameArg = (process.argv || []).find(a => a.startsWith('--wake-name='));
            const port = portArg ? parseInt(portArg.slice('--wake-port='.length), 10) || 8080 : 8080;
            const phoneName = nameArg ? nameArg.slice('--wake-name='.length).trim() : '';
            await sendLocalControlRequest(
                `/wake?phone_ip=${encodeURIComponent(wakeIp)}&port=${port}&phone_name=${encodeURIComponent(phoneName)}`,
                800
            );
        }
        app.exit(0);
        return;
    }

    // Explicit user click to open UI: guarantee existing instance opens even across UIPI / early boot races
    let shown = await sendLocalControlRequest('/show', 700);
    if (!shown) {
        await new Promise(r => setTimeout(r, 450));
        shown = await sendLocalControlRequest('/show', 700);
    }
    if (shown) {
        app.exit(0);
        return;
    }

    // Retry lock briefly in case previous instance just exited
    if (app.requestSingleInstanceLock()) {
        gotTheLock = true;
        wantMainWindowVisible = true;
        startMainLifecycle();
        return;
    }

    // Fallback: existing lock is held by a deadlocked/unresponsive zombie process with no working UI/HTTP server
    execFile('taskkill.exe', ['/F', '/FI', `PID ne ${process.pid}`, '/IM', 'DASMO CYBER CAPTURE.exe'], { windowsHide: true }, () => {
        setTimeout(() => {
            if (app.requestSingleInstanceLock()) {
                gotTheLock = true;
                wantMainWindowVisible = true;
                startMainLifecycle();
            } else {
                app.relaunch({ args: process.argv.slice(1).filter(a => !a.startsWith('--hidden') && !a.startsWith('--minimized')) });
                app.exit(0);
            }
        }, 350);
    });
}

if (gotTheLock) {
    startMainLifecycle();
} else {
    resolveSecondaryLaunch();
}

// --- IPC Handlers ---
ipcMain.handle('discovery:get-devices', () => {
    return discoveryEngine ? discoveryEngine.getDevices() : [];
});

ipcMain.handle('discovery:scan-now', async () => {
    if (discoveryEngine) {
        await discoveryEngine.scanLocalSubnet(true);
    }
    return true;
});

ipcMain.handle('connection:set-active', (event, device) => {
    activeConnectedDevice = device;
    discoveryEngine?.setIsConnected(!!device);
    if (device && device.ip) {
        discoveryEngine?.saveLastKnownPhone(device.ip, device.port || 8080, device.name);
    }
    updateTrayMenu();
    return true;
});

ipcMain.handle('connection:get-active', () => {
    return activeConnectedDevice;
});

ipcMain.handle('driver:check-env', async () => {
    return await driverBridge.checkEnvironment();
});

ipcMain.handle('driver:install-deps', async () => {
    return await driverBridge.installDependencies();
});

function encodePowerShellUtf16(scriptText) {
    return Buffer.from(scriptText, 'utf16le').toString('base64');
}

function escapePsSingle(str) {
    return String(str || '').replace(/'/g, "''");
}

function runElevatedScript(scriptPath, args = [], wait = true) {
    return new Promise((resolve) => {
        if (!scriptPath || !fs.existsSync(scriptPath)) {
            return resolve({ success: false, message: 'Setup script not found' });
        }
        const isPs1 = scriptPath.toLowerCase().endsWith('.ps1');
        const targetExe = isPs1 ? 'powershell.exe' : 'cmd.exe';
        const argItems = isPs1
            ? ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-WindowStyle', 'Hidden', '-File', scriptPath, ...args]
            : ['/c', scriptPath, ...args];
        const argArrayLiteral = `@(${argItems.map(a => `'${escapePsSingle(a)}'`).join(', ')})`;

        const psLauncher = [
            `$exe = '${escapePsSingle(targetExe)}'`,
            `$argList = ${argArrayLiteral}`,
            wait
                ? `$p = Start-Process -FilePath $exe -ArgumentList $argList -Verb RunAs -WindowStyle Hidden -Wait -PassThru; if ($p) { exit $p.ExitCode }`
                : `Start-Process -FilePath $exe -ArgumentList $argList -Verb RunAs`
        ].join('; ');

        const encoded = encodePowerShellUtf16(psLauncher);
        execFile(
            'powershell.exe',
            ['-NoProfile', '-NonInteractive', '-WindowStyle', 'Hidden', '-EncodedCommand', encoded],
            { windowsHide: true },
            (err) => {
                if (err) {
                    console.warn('[Elevated Script Error]', err.message);
                    resolve({ success: false, message: err.message });
                } else {
                    resolve({ success: true });
                }
            }
        );
    });
}

ipcMain.handle('driver:install-audio', async () => {
    const ps1Path = getDriverScriptPath('setup_dasmo_virtual_mic.ps1');
    const batPath = getDriverScriptPath('setup_dasmo_virtual_mic.bat');
    if (fs.existsSync(ps1Path)) {
        const res = await runElevatedScript(ps1Path, ['-Silent'], true);
        if (!res.success) {
            return { success: false, message: 'Administrator permission was declined or setup failed.' };
        }
        driverBridge?.ensureVirtualMicAsDefault?.();
        const env = await driverBridge.checkEnvironment();
        if (env.hasMicDriver) {
            return { success: true, hasMicDriver: true, micDeviceName: env.micDeviceName, message: 'DASMO Virtual Microphone installed & set as default!' };
        }
        return { success: false, hasMicDriver: false, message: 'Driver files staged — please restart Windows or retry if mic does not appear.' };
    }
    if (fs.existsSync(batPath)) {
        return await runElevatedScript(batPath, [], true);
    }
    return { success: false, message: 'Installer script not found' };
});

ipcMain.handle('driver:uninstall-audio', async () => {
    const ps1Path = getDriverScriptPath('setup_dasmo_virtual_mic.ps1');
    if (fs.existsSync(ps1Path)) {
        const res = await runElevatedScript(ps1Path, ['-Uninstall', '-Silent'], true);
        return res.success
            ? { success: true, message: 'DASMO Virtual Hardware cleanly uninstalled.' }
            : { success: false, message: res.message };
    }
    return { success: false, message: 'Installer script not found' };
});

ipcMain.handle('driver:install-cam-driver', async () => {
    const ps1Path = getDriverScriptPath('setup_dasmo_virtual_mic.ps1');
    const batPath = getDriverScriptPath('install_dasmo_camera.bat');
    if (fs.existsSync(ps1Path)) {
        const res = await runElevatedScript(ps1Path, ['-Silent'], true);
        return res.success
            ? { success: true, message: 'Virtual Camera & Microphone drivers configured!' }
            : { success: false, message: res.message };
    }
    if (fs.existsSync(batPath)) {
        runElevatedScript(batPath, [], false);
        return { success: true, message: 'Camera installer launched with Administrator privileges' };
    }
    return { success: false, message: 'Installer script not found' };
});

ipcMain.handle('driver:configure-device-names', async () => {
    const ps1Path = getDriverScriptPath('setup_dasmo_virtual_mic.ps1');
    if (fs.existsSync(ps1Path)) {
        const res = await runElevatedScript(ps1Path, ['-Silent'], true);
        if (res.success) driverBridge?.ensureVirtualMicAsDefault?.();
        return res.success
            ? { success: true, message: 'Device branding & defaults applied!' }
            : { success: false, message: res.message };
    }
    return { success: false, message: 'Setup script not found' };
});

ipcMain.handle('driver:start-cam', (event, phoneIp) => {
    driverBridge.startVirtualCamera(phoneIp);
    return true;
});

ipcMain.handle('driver:stop-cam', () => {
    driverBridge.stopVirtualCamera();
    return true;
});

ipcMain.handle('driver:set-cam-bg', (event, { mode, r, g, b }) => {
    return driverBridge?.setVirtualCamBg(mode, r, g, b);
});

ipcMain.handle('driver:freeze-cam', (event, imageBase64OrPath) => {
    try {
        let filePath = imageBase64OrPath;
        if (typeof imageBase64OrPath === 'string' && imageBase64OrPath.startsWith('data:image')) {
            const base64Data = imageBase64OrPath.replace(/^data:image\/\w+;base64,/, '');
            const tempPath = path.join(app.getPath('temp'), 'dasmo_frozen_photo.jpg');
            fs.writeFileSync(tempPath, Buffer.from(base64Data, 'base64'));
            filePath = tempPath;
        }
        return driverBridge?.freezeVirtualCamera(filePath);
    } catch (e) {
        console.error('[driver:freeze-cam error]', e);
        return false;
    }
});

ipcMain.handle('driver:unfreeze-cam', () => {
    return driverBridge?.unfreezeVirtualCamera();
});

ipcMain.handle('driver:start-audio-bridge', (event, phoneIp) => {
    driverBridge.startAudioBridge(phoneIp);
    return true;
});

ipcMain.handle('driver:stop-audio-bridge', () => {
    driverBridge.stopAudioBridge();
    return true;
});

ipcMain.handle('driver:get-status', () => {
    return driverBridge.getStatus();
});

ipcMain.handle('window:minimize', () => {
    mainWindow?.minimize();
});

ipcMain.handle('window:maximize', () => {
    if (mainWindow?.isMaximized()) {
        mainWindow.unmaximize();
    } else {
        mainWindow?.maximize();
    }
});

ipcMain.handle('window:close', () => {
    mainWindow?.hide();
});

ipcMain.handle('window:popout', (event, streamUrl) => {
    createPopoutWindow(streamUrl);
});

ipcMain.handle('autostart:get', () => {
    const settings = app.getLoginItemSettings({ path: process.execPath, args: ['--hidden'] });
    return settings.openAtLogin;
});

ipcMain.handle('autostart:set', (event, enable) => {
    app.setLoginItemSettings({
        openAtLogin: enable,
        path: process.execPath,
        args: enable ? ['--hidden'] : []
    });
    return true;
});

ipcMain.handle('phone:control', (event, { action, value }) => {
    sendPhoneControl(action, value || '');
    return true;
});

ipcMain.handle('updater:check', async () => {
    return await checkForDesktopUpdates(app.getVersion());
});

ipcMain.handle('app:get-version', () => {
    return app.getVersion();
});

ipcMain.handle('shell:open-external', (event, url) => {
    shell.openExternal(url);
});

// Studio AI Photo Background Removal & Matting Handlers
ipcMain.handle('capture:remove-bg', async (event, { image, model }) => {
    try {
        if (!bgManager) {
            bgManager = new BackgroundRemovalManager();
        }
        return await bgManager.removeBackground(image, model || 'u2netp');
    } catch (err) {
        console.error('[IPC capture:remove-bg error]', err);
        return { success: false, error: err.message };
    }
});

ipcMain.handle('capture:copy-image', (event, dataUrl) => {
    try {
        const img = nativeImage.createFromDataURL(dataUrl);
        clipboard.writeImage(img);
        return { success: true };
    } catch (err) {
        console.error('[IPC capture:copy-image error]', err);
        return { success: false, error: err.message };
    }
});

ipcMain.handle('capture:save-image', async (event, { dataUrl, defaultName }) => {
    try {
        const ext = (defaultName && defaultName.toLowerCase().endsWith('.jpg')) ? 'jpg' : 'png';
        const defaultPath = path.join(app.getPath('desktop'), defaultName || `DASMO_STUDIO_CAPTURE_${Date.now()}.${ext}`);
        const { canceled, filePath } = await dialog.showSaveDialog(mainWindow, {
            title: 'Save Studio Live Photo',
            defaultPath: defaultPath,
            filters: [
                { name: 'PNG Image (*.png)', extensions: ['png'] },
                { name: 'JPEG Image (*.jpg)', extensions: ['jpg', 'jpeg'] }
            ]
        });

        if (canceled || !filePath) return { success: false, canceled: true };

        const base64Data = dataUrl.replace(/^data:image\/\w+;base64,/, '');
        const buffer = Buffer.from(base64Data, 'base64');
        fs.writeFileSync(filePath, buffer);
        return { success: true, filePath };
    } catch (err) {
        console.error('[IPC capture:save-image error]', err);
        return { success: false, error: err.message };
    }
});
