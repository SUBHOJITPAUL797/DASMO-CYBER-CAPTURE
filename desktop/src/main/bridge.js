const { spawn, exec } = require('child_process');
const path = require('path');
const fs = require('fs');
const { app } = require('electron');
const EventEmitter = require('events');

function resolvePythonExecutable() {
    const candidates = [
        path.join(process.env.LOCALAPPDATA || '', 'Programs', 'Python', 'Python314', 'python.exe'),
        path.join(process.env.LOCALAPPDATA || '', 'Programs', 'Python', 'Python313', 'python.exe'),
        path.join(process.env.LOCALAPPDATA || '', 'Programs', 'Python', 'Python312', 'python.exe'),
        path.join(process.env.LOCALAPPDATA || '', 'Programs', 'Python', 'Python311', 'python.exe'),
        path.join(process.env.LOCALAPPDATA || '', 'Programs', 'Python', 'Python310', 'python.exe'),
        path.join(process.env.LOCALAPPDATA || '', 'Programs', 'Python', 'Python39', 'python.exe'),
        'C:\\Program Files\\Python314\\python.exe',
        'C:\\Program Files\\Python313\\python.exe',
        'C:\\Program Files\\Python312\\python.exe',
        'C:\\Program Files\\Python311\\python.exe',
        'C:\\Program Files\\Python310\\python.exe',
        'C:\\Python314\\python.exe',
        'C:\\Python313\\python.exe',
        'C:\\Python312\\python.exe',
        'C:\\Python311\\python.exe',
        'C:\\Python310\\python.exe',
        'C:\\WINDOWS\\py.exe'
    ];

    for (const p of candidates) {
        if (fs.existsSync(p)) {
            return p;
        }
    }

    return 'python';
}

function getDriverScriptPath(scriptName) {
    if (app && app.isPackaged) {
        const unpackedPath = path.join(process.resourcesPath, 'app.asar.unpacked', 'drivers', scriptName);
        if (fs.existsSync(unpackedPath)) return unpackedPath;
        const resPath = path.join(process.resourcesPath, 'drivers', scriptName);
        if (fs.existsSync(resPath)) return resPath;
    }
    const devPath = path.join(__dirname, '../../drivers', scriptName);
    if (fs.existsSync(devPath)) return devPath;
    return path.join(process.cwd(), 'drivers', scriptName);
}

function forceKillProcess(proc) {
    if (!proc) return;
    try {
        if (process.platform === 'win32' && proc.pid) {
            exec(`taskkill /pid ${proc.pid} /T /F`, () => {});
        } else {
            proc.kill('SIGKILL');
        }
    } catch (_) {
        try { proc.kill('SIGTERM'); } catch (__) {}
    }
}

class HardwareDriverBridge extends EventEmitter {
    constructor() {
        super();
        this.bridgeProcess = null;
        this.audioProcess = null;
        this.isActive = false;
        this.currentDeviceIp = null;
        this.currentAudioIp = null;
        this.status = 'idle'; // idle | launching | running | error
        this.pythonPath = resolvePythonExecutable();
    }

    checkEnvironment() {
        this.pythonPath = resolvePythonExecutable();
        const pythonCmd = `"${this.pythonPath}"`;

        return new Promise((resolve) => {
            exec(`${pythonCmd} --version`, (err, stdout, stderr) => {
                if (err) {
                    return resolve({
                        hasPython: false,
                        version: null,
                        message: 'Python not detected. Please install Python 3.10+.'
                    });
                }
                const versionStr = (stdout || stderr || '').trim();
                
                // Check opencv, pyvirtualcam, and sounddevice
                exec(`${pythonCmd} -c "import cv2, pyvirtualcam, sounddevice; print('OK')"`, (pkgErr, pkgStdout) => {
                    const hasPackages = !pkgErr && pkgStdout.includes('OK');
                    resolve({
                        hasPython: true,
                        version: versionStr,
                        hasPackages: hasPackages,
                        message: hasPackages ? '✓ Virtual Camera & Audio Drivers Ready' : 'Dependencies ready to install (opencv-python, pyvirtualcam, sounddevice)'
                    });
                });
            });
        });
    }

    installDependencies() {
        this.pythonPath = resolvePythonExecutable();
        const pythonCmd = `"${this.pythonPath}"`;

        return new Promise((resolve, reject) => {
            // Use resolved python path with -m pip
            const child = exec(`${pythonCmd} -m pip install --quiet opencv-python pyvirtualcam sounddevice PyAudioWPatch numpy`, (err, stdout, stderr) => {
                if (err) {
                    return reject(new Error(stderr || err.message));
                }
                resolve(stdout || 'Dependencies installed successfully');
            });
        });
    }

    startVirtualCamera(phoneIp) {
        // Idempotent guard: skip respawning if already active/launching for the exact same phone target
        if (this.bridgeProcess && this.currentDeviceIp === phoneIp && (this.status === 'running' || this.status === 'launching')) {
            this.emit('status_change', { status: this.status, message: 'DASMO CYBER CAPTURE Virtual Camera active in Windows!' });
            return;
        }
        if (this.isActive && this.bridgeProcess) {
            this.stopVirtualCamera();
        }

        this.pythonPath = resolvePythonExecutable();
        this.currentDeviceIp = phoneIp;
        this.status = 'launching';
        this.emit('status_change', { status: this.status, message: 'Launching DASMO Virtual Camera Bridge...' });

        const scriptPath = getDriverScriptPath('dasmo_virtualcam.py');

        if (!fs.existsSync(scriptPath)) {
            this.status = 'error';
            this.emit('status_change', { status: 'error', message: `Driver script not found: ${scriptPath}` });
            return;
        }

        const bgModeArg = this.currentBgMode || 'raw';
        const bgColorArg = `${this.currentBgColor?.r ?? 255},${this.currentBgColor?.g ?? 255},${this.currentBgColor?.b ?? 255}`;

        try {
            this.bridgeProcess = spawn(this.pythonPath, [scriptPath, phoneIp, '60', bgModeArg, bgColorArg], {
                stdio: ['pipe', 'pipe', 'pipe'],
                env: { ...process.env, PYTHONIOENCODING: 'utf-8', PYTHONUTF8: '1', PYTHONUNBUFFERED: '1' }
            });

            this.isActive = true;
            this.status = 'running';

            this.bridgeProcess.stdout.on('data', (data) => {
                const text = data.toString();
                console.log('[VirtualCam Driver]', text);
                if (text.includes('[SUCCESS]') || text.includes('Virtual Camera active')) {
                    this.emit('status_change', { status: 'running', message: 'DASMO CYBER CAPTURE Virtual Camera active in Windows!' });
                }
            });

            this.bridgeProcess.stderr.on('data', (data) => {
                console.warn('[VirtualCam Driver Warning]', data.toString());
            });

            this.bridgeProcess.on('exit', (code) => {
                this.isActive = false;
                this.bridgeProcess = null;
                this.status = 'idle';
                this.emit('status_change', { status: 'idle', message: `Virtual camera bridge stopped (code ${code})` });
            });

            this.bridgeProcess.on('error', (err) => {
                this.isActive = false;
                this.bridgeProcess = null;
                this.status = 'error';
                this.emit('status_change', { status: 'error', message: `Driver execution error: ${err.message}` });
            });
        } catch (e) {
            this.status = 'error';
            this.emit('status_change', { status: 'error', message: e.message });
        }
    }

    stopVirtualCamera() {
        if (this.bridgeProcess) {
            forceKillProcess(this.bridgeProcess);
            this.bridgeProcess = null;
        }
        this.isActive = false;
        this.status = 'idle';
        this.emit('status_change', { status: 'idle', message: 'Virtual camera bridge stopped' });
    }

    setVirtualCamBg(mode, r = 255, g = 255, b = 255) {
        this.currentBgMode = mode;
        this.currentBgColor = { r, g, b };
        if (this.bridgeProcess && this.bridgeProcess.stdin && !this.bridgeProcess.stdin.destroyed) {
            try {
                if (mode === 'raw') {
                    this.bridgeProcess.stdin.write('BG_MODE raw\n');
                } else if (mode === 'color') {
                    this.bridgeProcess.stdin.write(`BG_MODE color ${r} ${g} ${b}\n`);
                }
                return true;
            } catch (e) {
                console.warn('[Bridge] Error writing BG command to virtual cam:', e);
            }
        }
        return false;
    }

    freezeVirtualCamera(imageFilePath) {
        if (this.bridgeProcess && this.bridgeProcess.stdin && !this.bridgeProcess.stdin.destroyed) {
            try {
                this.bridgeProcess.stdin.write(`FREEZE_FILE ${imageFilePath}\n`);
                return true;
            } catch (e) {
                console.warn('[Bridge] Error writing FREEZE_FILE command to virtual cam:', e);
            }
        }
        return false;
    }

    unfreezeVirtualCamera() {
        if (this.bridgeProcess && this.bridgeProcess.stdin && !this.bridgeProcess.stdin.destroyed) {
            try {
                this.bridgeProcess.stdin.write('UNFREEZE\n');
                return true;
            } catch (e) {
                console.warn('[Bridge] Error writing UNFREEZE command to virtual cam:', e);
            }
        }
        return false;
    }

    startAudioBridge(phoneIp) {
        if (this.audioProcess && this.currentAudioIp === phoneIp) {
            return;
        }
        if (this.audioProcess) {
            this.stopAudioBridge();
        }
        this.currentAudioIp = phoneIp;

        this.pythonPath = resolvePythonExecutable();
        const scriptPath = getDriverScriptPath('dasmo_audio_bridge.py');
        if (!fs.existsSync(scriptPath)) return;

        try {
            this.audioProcess = spawn(this.pythonPath, [scriptPath, phoneIp], {
                stdio: ['pipe', 'pipe', 'pipe'],
                env: { ...process.env, PYTHONIOENCODING: 'utf-8', PYTHONUTF8: '1', PYTHONUNBUFFERED: '1' }
            });

            this.audioProcess.stdout.on('data', (d) => {
                console.log('[Audio Bridge]', d.toString());
            });

            this.audioProcess.stderr.on('data', (d) => {
                console.warn('[Audio Bridge Warning/Err]', d.toString());
            });

            this.audioProcess.on('exit', (code) => {
                console.log(`[Audio Bridge] Process exited with code ${code}`);
                this.audioProcess = null;
                this.currentAudioIp = null;
                this.emit('audio_status_change', { isAudioActive: false });
            });

            this.audioProcess.on('error', (err) => {
                console.error('[Audio Bridge Process Error]', err);
                this.audioProcess = null;
                this.currentAudioIp = null;
                this.emit('audio_status_change', { isAudioActive: false });
            });

            this.emit('audio_status_change', { isAudioActive: true, deviceIp: phoneIp });
        } catch (e) {
            console.warn('[Audio Bridge Error]', e.message);
        }
    }

    stopAudioBridge() {
        this.currentAudioIp = null;
        if (this.audioProcess) {
            forceKillProcess(this.audioProcess);
            this.audioProcess = null;
        }
    }

    getStatus() {
        return {
            isActive: this.isActive,
            isAudioActive: !!this.audioProcess,
            status: this.status,
            deviceIp: this.currentDeviceIp
        };
    }
}

module.exports = { HardwareDriverBridge, getDriverScriptPath, resolvePythonExecutable };
