const { spawn, exec, execFile, execFileSync } = require('child_process');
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

function forceKillProcess(proc, syncWait = false) {
    if (!proc) return;
    try {
        if (process.platform === 'win32' && proc.pid) {
            if (syncWait) {
                try {
                    execFileSync('taskkill.exe', ['/pid', String(proc.pid), '/T', '/F'], {
                        windowsHide: true,
                        stdio: 'ignore',
                        timeout: 1500
                    });
                } catch (_) {
                    exec(`taskkill /pid ${proc.pid} /T /F`, { windowsHide: true }, () => {});
                }
            } else {
                exec(`taskkill /pid ${proc.pid} /T /F`, { windowsHide: true }, () => {});
            }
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
        this.micMissing = false;
        this.currentFitMode = 'auto';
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
                        hasPackages: false,
                        hasCamDriver: false,
                        hasMicDriver: false,
                        version: null,
                        message: 'Python not detected. Please install Python 3.10+.'
                    });
                }
                const versionStr = (stdout || stderr || '').trim();

                const pyScript = [
                    "import json, winreg",
                    "has_pkg = True",
                    "try:",
                    "    import cv2, pyvirtualcam, sounddevice, numpy",
                    "except Exception:",
                    "    has_pkg = False",
                    "has_cam = False",
                    "for p in [r'SOFTWARE\\Classes\\CLSID\\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\\Instance\\{5C2CD55C-92AD-4999-8666-912BD3E70010}', r'SOFTWARE\\WOW6432Node\\Classes\\CLSID\\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\\Instance\\{5C2CD55C-92AD-4999-8666-912BD3E70010}']:",
                    "    try:",
                    "        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, p):",
                    "            has_cam = True",
                    "            break",
                    "    except Exception:",
                    "        pass",
                    "has_mic = False",
                    "mic_name = ''",
                    "try:",
                    "    import sounddevice as sd",
                    "    for d in sd.query_devices():",
                    "        n = d.get('name', '').lower()",
                    "        if any(k in n for k in ['cable', 'dasmo', 'vb-audio']) and d.get('max_input_channels', 0) > 0:",
                    "            has_mic = True",
                    "            if not mic_name:",
                    "                mic_name = d.get('name', '')",
                    "except Exception:",
                    "    pass",
                    "print(json.dumps({'has_pkg': has_pkg, 'has_cam': has_cam, 'has_mic': has_mic, 'mic_name': mic_name}))"
                ].join("\n");

                execFile(this.pythonPath, ['-c', pyScript], { windowsHide: true }, (pkgErr, pkgStdout) => {
                    let parsed = { has_pkg: false, has_cam: false, has_mic: false, mic_name: '' };
                    try {
                        parsed = JSON.parse((pkgStdout || '').trim().split(/\r?\n/).pop() || '{}');
                    } catch (_) {}

                    let statusMsg = '✓ Virtual Camera & Microphone Ready';
                    if (!parsed.has_pkg) {
                        statusMsg = 'Dependencies needed (click Install Packages)';
                    } else if (!parsed.has_mic && !parsed.has_cam) {
                        statusMsg = 'Virtual Camera & Mic drivers not installed — run 1-Click Setup';
                    } else if (!parsed.has_mic) {
                        statusMsg = 'Virtual Mic not installed — click "1-Click Setup Mic" for Win+H';
                    } else if (!parsed.has_cam) {
                        statusMsg = 'Virtual Camera driver not registered — click Register Camera Driver';
                    }

                    resolve({
                        hasPython: true,
                        version: versionStr,
                        hasPackages: !!parsed.has_pkg,
                        hasCamDriver: !!parsed.has_cam,
                        hasMicDriver: !!parsed.has_mic,
                        micDeviceName: parsed.mic_name || '',
                        message: statusMsg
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
        const fitModeArg = this.currentFitMode || 'auto';

        try {
            const spawnedProc = spawn(this.pythonPath, [scriptPath, phoneIp, '60', bgModeArg, bgColorArg, fitModeArg], {
                stdio: ['pipe', 'pipe', 'pipe'],
                env: { ...process.env, PYTHONIOENCODING: 'utf-8', PYTHONUTF8: '1', PYTHONUNBUFFERED: '1' }
            });
            this.bridgeProcess = spawnedProc;
            this.isActive = true;
            this.status = 'running';

            spawnedProc.stdout.on('data', (data) => {
                const text = data.toString();
                console.log('[VirtualCam Driver]', text);
                if (text.includes('[SUCCESS]') || text.includes('Virtual Camera active')) {
                    this.emit('status_change', { status: 'running', message: 'DASMO CYBER CAPTURE Virtual Camera active in Windows!' });
                }
            });

            spawnedProc.stderr.on('data', (data) => {
                console.warn('[VirtualCam Driver Warning]', data.toString());
            });

            spawnedProc.on('exit', (code) => {
                if (this.bridgeProcess !== spawnedProc) return;
                this.isActive = false;
                this.bridgeProcess = null;
                this.status = 'idle';
                this.emit('status_change', { status: 'idle', message: `Virtual camera bridge stopped (code ${code})` });
            });

            spawnedProc.on('error', (err) => {
                if (this.bridgeProcess !== spawnedProc) return;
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
            const old = this.bridgeProcess;
            this.bridgeProcess = null;
            forceKillProcess(old, true);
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

    setVirtualCamFit(mode = 'auto') {
        const clean = ['auto', 'square', 'passport', 'wide', 'fit'].includes(String(mode || '').toLowerCase())
            ? String(mode).toLowerCase()
            : 'auto';
        this.currentFitMode = clean;
        if (this.bridgeProcess && this.bridgeProcess.stdin && !this.bridgeProcess.stdin.destroyed) {
            try {
                this.bridgeProcess.stdin.write(`FIT_MODE ${clean}\n`);
                return true;
            } catch (e) {
                console.warn('[Bridge] Error writing FIT_MODE command to virtual cam:', e);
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

    ensureVirtualMicAsDefault() {
        const psScript = [
            '$capId = $null',
            "Get-ChildItem 'HKLM:\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\MMDevices\\Audio\\Capture' -ErrorAction SilentlyContinue | ForEach-Object {",
            '  if ($capId) { return }',
            '  $st = (Get-ItemProperty $_.PSPath -ErrorAction SilentlyContinue).DeviceState',
            '  if ($st -ne 1) { return }',
            "  $pp = Join-Path $_.PSPath 'Properties'",
            '  $p = Get-ItemProperty $pp -ErrorAction SilentlyContinue',
            "  $d = [string]$p.'{a45c254e-df1c-4efd-8020-67d146a850e0},2'",
            "  $n = [string]$p.'{b3f8fa53-0004-438e-9002-2d4f3136ac5e},2'",
            "  if ($d -like '*CABLE*' -or $d -like '*DASMO*' -or $n -like '*VB-Audio*' -or $n -like '*DASMO*') { $capId = \"{0.0.1.00000000}.$($_.PSChildName)\" }",
            '}',
            'if ($capId) {',
            '  Add-Type -TypeDefinition \'using System; using System.Runtime.InteropServices; [ComImport, Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9")] internal class _PC {} [Guid("f8679f50-850a-41cf-9c72-430f290290c8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] internal interface IPolicyConfig { [PreserveSig] int A(); [PreserveSig] int B(); [PreserveSig] int C(); [PreserveSig] int D(); [PreserveSig] int E(); [PreserveSig] int F(); [PreserveSig] int G(); [PreserveSig] int H(); [PreserveSig] int I(); [PreserveSig] int J(); [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string id, int role); [PreserveSig] int K(); } public class DasmoP { public static void Set(string id) { var p = (IPolicyConfig)(new _PC()); p.SetDefaultEndpoint(id, 0); p.SetDefaultEndpoint(id, 1); p.SetDefaultEndpoint(id, 2); } }\' -ErrorAction SilentlyContinue',
            '  try { [DasmoP]::Set($capId) } catch {}',
            '}'
        ].join('; ');
        execFile('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-WindowStyle', 'Hidden', '-Command', psScript], { windowsHide: true }, () => {});
    }

    startAudioBridge(phoneIp) {
        if (this.audioProcess && this.currentAudioIp === phoneIp) {
            return;
        }
        if (this.audioProcess) {
            this.stopAudioBridge();
        }
        this.currentAudioIp = phoneIp;
        this.micMissing = false;

        this.ensureVirtualMicAsDefault();

        this.pythonPath = resolvePythonExecutable();
        const scriptPath = getDriverScriptPath('dasmo_audio_bridge.py');
        if (!fs.existsSync(scriptPath)) return;

        try {
            const spawnedAudio = spawn(this.pythonPath, [scriptPath, phoneIp], {
                stdio: ['pipe', 'pipe', 'pipe'],
                env: { ...process.env, PYTHONIOENCODING: 'utf-8', PYTHONUTF8: '1', PYTHONUNBUFFERED: '1' }
            });
            this.audioProcess = spawnedAudio;

            spawnedAudio.stdout.on('data', (d) => {
                const text = d.toString();
                console.log('[Audio Bridge]', text);
                if (text.includes('[DASMO_MIC_STATUS] MISSING_DRIVER')) {
                    this.micMissing = true;
                    this.emit('audio_status_change', { isAudioActive: true, micMissing: true, deviceIp: phoneIp });
                } else if (text.includes('[DASMO_MIC_STATUS] ACTIVE')) {
                    this.micMissing = false;
                    this.ensureVirtualMicAsDefault();
                    this.emit('audio_status_change', { isAudioActive: true, micMissing: false, deviceIp: phoneIp });
                }
            });

            spawnedAudio.stderr.on('data', (d) => {
                console.warn('[Audio Bridge Warning/Err]', d.toString());
            });

            spawnedAudio.on('exit', (code) => {
                console.log(`[Audio Bridge] Process exited with code ${code}`);
                if (this.audioProcess !== spawnedAudio) return;
                this.audioProcess = null;
                this.currentAudioIp = null;
                this.emit('audio_status_change', { isAudioActive: false });
            });

            spawnedAudio.on('error', (err) => {
                console.error('[Audio Bridge Process Error]', err);
                if (this.audioProcess !== spawnedAudio) return;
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
            const oldAudio = this.audioProcess;
            this.audioProcess = null;
            forceKillProcess(oldAudio, true);
        }
    }

    getStatus() {
        return {
            isActive: this.isActive,
            isAudioActive: !!this.audioProcess,
            micMissing: this.micMissing,
            status: this.status,
            deviceIp: this.currentDeviceIp
        };
    }
}

module.exports = { HardwareDriverBridge, getDriverScriptPath, resolvePythonExecutable };
