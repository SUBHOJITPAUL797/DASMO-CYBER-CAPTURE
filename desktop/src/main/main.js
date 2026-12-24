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
const { logger } = require('./logger');

const APP_RUN_KEY = 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run';
const APP_RUN_VALUE = 'DASMO CYBER CAPTURE';

function getUserDataDirSafe() {
    try {
        return app.getPath('userData');
    } catch (_) {
        return path.join(process.env.APPDATA || os.homedir(), 'dasmo-cyber-capture-desktop');
    }
}

const USER_DATA_DIR = getUserDataDirSafe();
const CONTROL_FILE = path.join(USER_DATA_DIR, 'control.json');
const SETTINGS_FILE = path.join(USER_DATA_DIR, 'app_settings.json');

logger.init(USER_DATA_DIR);
logger.hookConsole();

function logLaunch(message, extra = null) {
    logger.info('Lifecycle', message, extra);
}

process.on('uncaughtException', (err) => {
    logger.error('Main:uncaughtException', err?.stack || err?.message || String(err));
});

process.on('unhandledRejection', (reason) => {
    logger.error('Main:unhandledRejection', reason?.stack || reason?.message || String(reason));
});

function readAppSettings() {
    try {
        if (fs.existsSync(SETTINGS_FILE)) {
            return JSON.parse(fs.readFileSync(SETTINGS_FILE, 'utf-8')) || {};
        }
    } catch (_) {}
    return {};
}

function writeAppSettings(patch) {
    try {
        const next = { ...readAppSettings(), ...patch };
        fs.mkdirSync(path.dirname(SETTINGS_FILE), { recursive: true });
        fs.writeFileSync(SETTINGS_FILE, JSON.stringify(next, null, 2));
        return next;
    } catch (_) {
        return {};
    }
}

function isPidAlive(pid) {
    const n = Number(pid);
    if (!Number.isInteger(n) || n <= 0) return false;
    try {
        process.kill(n, 0);
        return true;
    } catch (e) {
        return e && e.code === 'EPERM';
    }
}

function readControlInfo() {
    try {
        if (!fs.existsSync(CONTROL_FILE)) return null;
        const data = JSON.parse(fs.readFileSync(CONTROL_FILE, 'utf-8'));
        if (data && typeof data === 'object') return data;
    } catch (_) {}
    return null;
}

function isSilentArgv(argvList) {
    const args = argvList || [];
    return args.some(a =>
        a === '--hidden' ||
        a === '--minimized' ||
        a === '--background' ||
        a.startsWith('--wake-ip=')
    );
}

function sendHttpLoopback(port, pathname, timeoutMs = 600) {
    return new Promise((resolve) => {
        if (!port || port <= 0 || port > 65535) {
            resolve(false);
            return;
        }
        let settled = false;
        const finish = (ok) => {
            if (!settled) {
                settled = true;
                resolve(ok);
            }
        };
        try {
            const req = http.get({
                host: '127.0.0.1',
                port,
                path: pathname,
                timeout: timeoutMs
            }, (res) => {
                res.resume();
                finish(res.statusCode >= 200 && res.statusCode < 300);
            });
            req.on('error', () => finish(false));
            req.on('timeout', () => {
                try { req.destroy(); } catch (_) {}
                finish(false);
            });
        } catch (_) {
            finish(false);
        }
    });
}

async function sendLocalControlRequest(pathname, timeoutMs = 700) {
    const ports = [];
    const ctrl = readControlInfo();
    if (ctrl?.controlPort && ctrl.pid !== process.pid && (!ctrl.pid || isPidAlive(ctrl.pid))) {
        ports.push(Number(ctrl.controlPort));
    }
    if (!ports.includes(8089)) {
        ports.push(8089);
    }
    for (const p of ports) {
        if (await sendHttpLoopback(p, pathname, timeoutMs)) {
            return true;
        }
    }
    return false;
}

let gotTheLock = app.requestSingleInstanceLock();
let wantMainWindowVisible = !isSilentArgv(process.argv);
let hasStartedLifecycle = false;
let queuedWakeArgv = null;
let queuedWakePayload = null;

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
logLaunch('process_start', { packaged: app.isPackaged, gotTheLock, wantMainWindowVisible, argv: process.argv.slice(1) });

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
    if (mainWindow && !mainWindow.isDestroyed()) {
        if (wantMainWindowVisible) {
            openAndFocusMainWindow();
        }
        return;
    }
    const shouldShow = forceVisible || wantMainWindowVisible;
    isRendererReady = false;
    logLaunch('createMainWindow', { shouldShow });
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

    const rendererHtml = path.join(__dirname, '../renderer/index.html');
    mainWindow.loadFile(rendererHtml);

    let loadRetryCount = 0;
    mainWindow.webContents.on('did-fail-load', (event, errorCode, errorDescription) => {
        logLaunch('did-fail-load', { errorCode, errorDescription });
        if (loadRetryCount < 2 && mainWindow && !mainWindow.isDestroyed()) {
            loadRetryCount++;
            setTimeout(() => {
                if (mainWindow && !mainWindow.isDestroyed()) {
                    mainWindow.loadFile(rendererHtml);
                }
            }, 350);
        }
    });

    mainWindow.webContents.on('console-message', (event, level, message, line, sourceId) => {
        if (level >= 2) {
            const lvl = level >= 3 ? 'ERROR' : 'WARN';
            logger.write(lvl, 'RendererConsole', message, sourceId ? `${path.basename(sourceId)}:${line}` : `line:${line}`);
        }
    });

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

    mainWindow.webContents.on('render-process-gone', (event, details) => {
        logLaunch('render-process-gone', details);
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
        if (!bounds || bounds.width < 400 || bounds.height < 300) {
            win.setSize(1120, 760);
            win.center();
            return;
        }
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
        logLaunch('openAndFocusMainWindow_error', e.message);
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
            label: 'Open Logs Folder',
            click: () => {
                if (logger.logsDir) {
                    shell.openPath(logger.logsDir);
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

        // Only update HKCU Run registration from the installed packaged executable
        if (app.isPackaged) {
            execFile('reg.exe', [
                'add', APP_RUN_KEY,
                '/v', 'DasmoCyberWakeWatchdog',
                '/t', 'REG_SZ',
                '/d', `"${launcherExe}" "${watchdogScript}"`,
                '/f'
            ], { windowsHide: true }, () => {});
        }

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

function getAutostartEnabled() {
    const prefs = readAppSettings();
    if (typeof prefs.autoStart === 'boolean') {
        return prefs.autoStart;
    }
    return true;
}

function syncWindowsAutostart(enable) {
    if (!app.isPackaged || process.platform !== 'win32') return;
    try {
        // Remove legacy unquoted electron.app.Electron Run value if present
        try {
            app.setLoginItemSettings({ openAtLogin: false, path: process.execPath, args: ['--hidden'] });
        } catch (_) {}
        execFile('reg.exe', ['delete', APP_RUN_KEY, '/v', 'electron.app.Electron', '/f'], { windowsHide: true }, () => {});

        if (enable) {
            execFile('reg.exe', [
                'add', APP_RUN_KEY,
                '/v', APP_RUN_VALUE,
                '/t', 'REG_SZ',
                '/d', `"${process.execPath}" --hidden`,
                '/f'
            ], { windowsHide: true }, () => {});
        } else {
            execFile('reg.exe', ['delete', APP_RUN_KEY, '/v', APP_RUN_VALUE, '/f'], { windowsHide: true }, () => {});
        }
    } catch (e) {
        console.warn('[Main] Autostart sync warning:', e.message);
    }
}

function handleWakeArgsOrPendingFile(argvList) {
    try {
        let wakeIp = '';
        let wakePort = 8080;
        let wakeName = '';
        let wakeMode = 'CAMERA_MIC';

        for (const arg of (argvList || [])) {
            if (arg.startsWith('--wake-ip=')) wakeIp = arg.slice('--wake-ip='.length).trim();
            if (arg.startsWith('--wake-port=')) wakePort = parseInt(arg.slice('--wake-port='.length), 10) || 8080;
            if (arg.startsWith('--wake-name=')) wakeName = arg.slice('--wake-name='.length).trim();
            if (arg.startsWith('--wake-mode=')) wakeMode = arg.slice('--wake-mode='.length).trim().toUpperCase() || 'CAMERA_MIC';
        }

        if (!wakeIp && fs.existsSync(PENDING_WAKE_FILE)) {
            const raw = fs.readFileSync(PENDING_WAKE_FILE, 'utf-8');
            const parsed = JSON.parse(raw);
            if (parsed && parsed.phoneIp && (Date.now() / 1000 - (parsed.timestamp || 0)) < 25) {
                wakeIp = parsed.phoneIp;
                wakePort = parsed.port || 8080;
                wakeName = parsed.phoneName || '';
                if (parsed.streamMode) wakeMode = String(parsed.streamMode).toUpperCase();
            }
            try { fs.unlinkSync(PENDING_WAKE_FILE); } catch (_) {}
        }

        if (wakeIp) {
            console.log(`[Main] Processing cold-start wake target: ${wakeIp}:${wakePort} [${wakeMode}]`);
            connectAndStartBridgesInMain(wakeIp, wakePort, wakeName || `DASMO Phone (${wakeIp})`, true, {
                streamMode: wakeMode,
                isCameraEnabled: wakeMode !== 'MIC_ONLY',
                isMicEnabled: wakeMode !== 'CAMERA_ONLY'
            });
        }
    } catch (_) {}
}

function ensureWakeServerCreated() {
    if (wakeServer) return wakeServer;
    wakeServer = new WakeServer(8089, { controlFilePath: CONTROL_FILE });
    wakeServer.on('wake', (payload) => {
        if (!app.isReady() || !discoveryEngine || !driverBridge) {
            queuedWakePayload = payload;
            return;
        }
        const { phoneIp, port, phoneName, protocol, streamMode, isCameraEnabled, isMicEnabled } = payload;
        console.log(`[Main] Silent background auto-connect triggered by ${phoneName} (${phoneIp}) via ${protocol} [${streamMode}]`);
        if (phoneIp) {
            connectAndStartBridgesInMain(phoneIp, port || 8080, phoneName, true, { streamMode, isCameraEnabled, isMicEnabled });
        }
    });
    wakeServer.on('show', () => {
        logLaunch('control_show_received', { isReady: app.isReady() });
        wantMainWindowVisible = true;
        if (app.isReady()) {
            openAndFocusMainWindow();
        }
    });
    return wakeServer;
}

function startMainLifecycle() {
    if (hasStartedLifecycle) return;
    hasStartedLifecycle = true;
    logLaunch('startMainLifecycle', { wantMainWindowVisible });

    // Start local loopback /show IPC immediately even BEFORE app.whenReady() resolves
    // so rapid double-clicks during cold boot reach us instead of killing a booting primary.
    try {
        ensureWakeServerCreated().startControlServer();
    } catch (e) {
        logLaunch('early_control_server_error', e.message);
    }

    app.on('second-instance', (event, commandLine) => {
        logLaunch('second-instance', commandLine);
        if (app.isReady() && discoveryEngine && driverBridge) {
            handleWakeArgsOrPendingFile(commandLine);
        } else {
            queuedWakeArgv = commandLine;
        }
        if (isSilentArgv(commandLine)) {
            return;
        }
        wantMainWindowVisible = true;
        if (app.isReady()) {
            openAndFocusMainWindow();
        }
    });

    app.on('child-process-gone', (event, details) => {
        logLaunch('child-process-gone', details);
        if (details?.type === 'GPU' && wantMainWindowVisible && mainWindow && !mainWindow.isDestroyed()) {
            setTimeout(() => {
                if (mainWindow && !mainWindow.isDestroyed()) {
                    try { mainWindow.webContents.invalidate?.(); } catch (_) {}
                }
            }, 250);
        }
    });

    app.whenReady().then(() => {
        logLaunch('whenReady', { wantMainWindowVisible });

        try {
            discoveryEngine = new NetworkDiscoveryEngine(USER_DATA_DIR);
            driverBridge = new HardwareDriverBridge();
            bgManager = new BackgroundRemovalManager();
        } catch (e) {
            logLaunch('subsystem_init_error', e.stack || e.message);
        }

        // Always create the UI window & tray first so nothing downstream can suppress UI creation
        try {
            createMainWindow();
        } catch (e) {
            logLaunch('createMainWindow_error', e.stack || e.message);
        }
        try {
            createTray();
        } catch (e) {
            logLaunch('createTray_error', e.stack || e.message);
        }

        // Guarantee window visibility if user requested visible launch and ready-to-show was delayed
        if (wantMainWindowVisible) {
            setTimeout(() => {
                if (wantMainWindowVisible && !app.isQuitting && (!mainWindow || mainWindow.isDestroyed() || !mainWindow.isVisible())) {
                    logLaunch('visibility_watchdog_show');
                    openAndFocusMainWindow();
                }
            }, 900);
        }

        // Warm up AI background removal worker in background
        setTimeout(() => {
            try { bgManager?.startWorker(); } catch (_) {}
        }, 2000);

        // Start full UDP + HTTP 8089 WakeServer listeners
        try {
            ensureWakeServerCreated().start();
        } catch (e) {
            logLaunch('wakeServer_start_error', e.message);
        }

        // Sync quoted HKCU Run autostart & lightweight pythonw wake watchdog
        syncWindowsAutostart(getAutostartEnabled());

        setTimeout(() => {
            ensureWakeWatchdogRegisteredAndRunning();
            if (queuedWakePayload) {
                const p = queuedWakePayload;
                queuedWakePayload = null;
                if (p.phoneIp) {
                    connectAndStartBridgesInMain(p.phoneIp, p.port || 8080, p.phoneName, true, p);
                }
            }
            if (queuedWakeArgv) {
                const argv = queuedWakeArgv;
                queuedWakeArgv = null;
                handleWakeArgsOrPendingFile(argv);
            }
            handleWakeArgsOrPendingFile(process.argv);
        }, 800);

        if (discoveryEngine && driverBridge) {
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

            try {
                discoveryEngine.startDiscovery();
            } catch (e) {
                logLaunch('discovery_start_error', e.message);
            }
        }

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

function sleepMs(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

function listOtherDesktopMainProcesses() {
    return new Promise((resolve) => {
        if (process.platform !== 'win32') {
            resolve([]);
            return;
        }
        if (!app.isPackaged) {
            const ctrl = readControlInfo();
            resolve(ctrl?.pid && ctrl.pid !== process.pid && isPidAlive(ctrl.pid) ? [Number(ctrl.pid)] : []);
            return;
        }
        execFile('tasklist.exe', ['/FI', 'IMAGENAME eq DASMO CYBER CAPTURE.exe', '/FO', 'CSV', '/NH'], { windowsHide: true }, (err, stdout) => {
            if (err || !stdout) {
                resolve([]);
                return;
            }
            const pids = [];
            for (const line of stdout.split(/\r?\n/)) {
                const match = line.match(/"DASMO CYBER CAPTURE\.exe","(\d+)"/i);
                if (match) {
                    const p = Number(match[1]);
                    if (p > 0 && p !== process.pid) pids.push(p);
                }
            }
            resolve(pids);
        });
    });
}

function killOtherDesktopInstancesTree() {
    return new Promise((resolve) => {
        if (process.platform !== 'win32') {
            resolve();
            return;
        }
        const ctrl = readControlInfo();
        if (!app.isPackaged) {
            if (ctrl?.pid && ctrl.pid !== process.pid && isPidAlive(ctrl.pid)) {
                execFile('taskkill.exe', ['/F', '/T', '/PID', String(ctrl.pid)], { windowsHide: true }, () => resolve());
            } else {
                resolve();
            }
            return;
        }
        execFile('taskkill.exe', ['/F', '/T', '/FI', `PID ne ${process.pid}`, '/IM', 'DASMO CYBER CAPTURE.exe'], { windowsHide: true }, () => {
            if (ctrl?.pid && ctrl.pid !== process.pid && isPidAlive(ctrl.pid)) {
                execFile('taskkill.exe', ['/F', '/T', '/PID', String(ctrl.pid)], { windowsHide: true }, () => resolve());
            } else {
                resolve();
            }
        });
    });
}

function cleanupStaleSingleInstanceLocks() {
    for (const fileName of ['SingletonLock', 'SingletonSocket', 'SingletonCookie']) {
        try {
            const p = path.join(USER_DATA_DIR, fileName);
            if (fs.existsSync(p)) fs.unlinkSync(p);
        } catch (_) {}
    }
    try {
        if (fs.existsSync(CONTROL_FILE)) fs.unlinkSync(CONTROL_FILE);
    } catch (_) {}
}

async function resolveSecondaryLaunch() {
    logLaunch('resolveSecondaryLaunch_begin', { argv: process.argv.slice(1) });
    if (isSilentArgv(process.argv)) {
        const wakeIpArg = (process.argv || []).find(a => a.startsWith('--wake-ip='));
        if (wakeIpArg) {
            const wakeIp = wakeIpArg.slice('--wake-ip='.length).trim();
            const portArg = (process.argv || []).find(a => a.startsWith('--wake-port='));
            const nameArg = (process.argv || []).find(a => a.startsWith('--wake-name='));
            const modeArg = (process.argv || []).find(a => a.startsWith('--wake-mode='));
            const port = portArg ? parseInt(portArg.slice('--wake-port='.length), 10) || 8080 : 8080;
            const phoneName = nameArg ? nameArg.slice('--wake-name='.length).trim() : '';
            const streamMode = (modeArg ? modeArg.slice('--wake-mode='.length).trim().toUpperCase() : '') || 'CAMERA_MIC';
            const ok = await sendLocalControlRequest(
                `/wake?phone_ip=${encodeURIComponent(wakeIp)}&port=${port}&phone_name=${encodeURIComponent(phoneName)}&stream_mode=${encodeURIComponent(streamMode)}`,
                800
            );
            if (!ok) {
                try {
                    fs.writeFileSync(PENDING_WAKE_FILE, JSON.stringify({
                        phoneIp: wakeIp,
                        port,
                        phoneName,
                        streamMode,
                        timestamp: Date.now() / 1000
                    }));
                } catch (_) {}
            }
        }
        app.exit(0);
        return;
    }

    // Explicit user click to open UI:
    // Give an initializing primary instance up to ~3.5s to bring up control IPC (without prematurely killing it).
    let deadControlTicks = 0;
    for (let attempt = 0; attempt < 14; attempt++) {
        if (await sendLocalControlRequest('/show', 550)) {
            logLaunch('resolveSecondaryLaunch_shown_primary', { attempt });
            app.exit(0);
            return;
        }
        if (app.requestSingleInstanceLock()) {
            logLaunch('resolveSecondaryLaunch_acquired_after_wait', { attempt });
            gotTheLock = true;
            wantMainWindowVisible = true;
            startMainLifecycle();
            return;
        }
        const ctrl = readControlInfo();
        if (ctrl?.pid && ctrl.pid !== process.pid && !isPidAlive(ctrl.pid)) {
            deadControlTicks++;
            if (deadControlTicks >= 2) break;
        }
        await sleepMs(250);
    }

    // Fallback: existing lock owner is deadlocked/unresponsive with no working UI or IPC server
    logLaunch('resolveSecondaryLaunch_killing_unresponsive_primary');
    await killOtherDesktopInstancesTree();

    for (let retry = 0; retry < 12; retry++) {
        await sleepMs(250);
        if (app.requestSingleInstanceLock()) {
            logLaunch('resolveSecondaryLaunch_acquired_after_kill', { retry });
            gotTheLock = true;
            wantMainWindowVisible = true;
            startMainLifecycle();
            return;
        }
    }

    // If zero other app processes remain yet SingletonLock is still orphaned, purge stale lock files and retry
    const remaining = await listOtherDesktopMainProcesses();
    if (remaining.length === 0) {
        logLaunch('resolveSecondaryLaunch_purging_orphaned_singleton_locks');
        cleanupStaleSingleInstanceLocks();
        await sleepMs(150);
        if (app.requestSingleInstanceLock()) {
            gotTheLock = true;
            wantMainWindowVisible = true;
            startMainLifecycle();
            return;
        }
    }

    if (!process.argv.includes('--relaunch-recovery')) {
        logLaunch('resolveSecondaryLaunch_relaunching');
        const cleanArgs = process.argv.slice(1).filter(a => !a.startsWith('--hidden') && !a.startsWith('--minimized'));
        cleanArgs.push('--relaunch-recovery');
        app.relaunch({ args: cleanArgs });
    } else {
        logLaunch('resolveSecondaryLaunch_failed_after_recovery');
    }
    app.exit(0);
}

app.on('window-all-closed', () => {
    // Keep app running in system tray on Windows
});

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

ipcMain.handle('driver:set-cam-fit', (event, mode) => {
    return driverBridge?.setVirtualCamFit(mode);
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
    return getAutostartEnabled();
});

ipcMain.handle('autostart:set', (event, enable) => {
    writeAppSettings({ autoStart: !!enable });
    syncWindowsAutostart(!!enable);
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

// Diagnostic Logs & Troubleshooting Handlers
ipcMain.handle('logs:get-info', () => {
    return logger.getDiagnostics(100);
});

ipcMain.handle('logs:open-folder', async () => {
    try {
        if (!logger.logsDir) return { success: false, error: 'Logs directory not initialized' };
        fs.mkdirSync(logger.logsDir, { recursive: true });
        const err = await shell.openPath(logger.logsDir);
        return { success: !err, logsDir: logger.logsDir, error: err || null };
    } catch (e) {
        logger.error('Logs', 'Failed to open logs folder', e.message);
        return { success: false, error: e.message };
    }
});

ipcMain.handle('logs:copy-diagnostics', () => {
    try {
        const diag = logger.getDiagnostics(120);
        const ctrl = readControlInfo();
        const header = [
            `DASMO CYBER CAPTURE Diagnostic Bundle`,
            `Generated: ${new Date().toISOString()}`,
            `App Version: ${app.getVersion()} | Packaged: ${app.isPackaged}`,
            `OS: ${os.platform()} ${os.release()} (${os.arch()})`,
            `Logs Dir: ${diag.logsDir}`,
            `Control Info: ${ctrl ? JSON.stringify(ctrl) : 'none'}`,
            `Active Device: ${activeConnectedDevice ? JSON.stringify({ name: activeConnectedDevice.name, ip: activeConnectedDevice.ip, port: activeConnectedDevice.port }) : 'none'}`,
            ''
        ].join('\n');
        clipboard.writeText(`${header}\n${diag.preview}`);
        return { success: true, logsDir: diag.logsDir };
    } catch (e) {
        logger.error('Logs', 'Failed to copy diagnostic bundle', e.message);
        return { success: false, error: e.message };
    }
});

ipcMain.on('logs:renderer-event', (event, payload) => {
    try {
        const { level = 'INFO', source = 'Renderer', message = '', details = null } = payload || {};
        logger.write(String(level).toUpperCase(), `Renderer:${source}`, String(message), details);
    } catch (_) {}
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
