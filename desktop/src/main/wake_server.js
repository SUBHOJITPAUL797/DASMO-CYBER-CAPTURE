const dgram = require('dgram');
const http = require('http');
const fs = require('fs');
const path = require('path');
const EventEmitter = require('events');

const DEFAULT_WAKE_PORT = 8089;

/**
 * WakeServer listens for wake signals from the DASMO CYBER CAPTURE Android mobile app.
 * Supports:
 *  1. UDP Broadcast/Unicast packets on port 8089 (with reuseAddr: true)
 *  2. HTTP GET /wake requests on port 8089
 *  3. Guaranteed-free loopback control server on 127.0.0.1:0 (recorded to controlFilePath)
 *     so local /show and /wake IPC never fail even if port 8089 is blocked/excluded on Windows.
 */
class WakeServer extends EventEmitter {
    constructor(port = DEFAULT_WAKE_PORT, options = {}) {
        super();
        this.port = port;
        this.controlFilePath = options.controlFilePath || null;
        this.udpSocket = null;
        this.httpServer = null;
        this.controlServer = null;
        this.controlPort = 0;
        this.lastWakeByIp = new Map();
        this.stopped = false;
        this._httpRetryTimer = null;
    }

    startControlServer() {
        if (this.controlServer || this.stopped) return;
        try {
            this.controlServer = http.createServer((req, res) => this._handleHttpRequest(req, res));
            this.controlServer.on('error', (err) => {
                console.warn('[WakeServer Control Notice]', err.message);
            });
            this.controlServer.listen(0, '127.0.0.1', () => {
                const addr = this.controlServer?.address();
                this.controlPort = addr && typeof addr === 'object' ? addr.port : 0;
                this._writeControlFile();
                console.log(`[+] Local Control IPC active on http://127.0.0.1:${this.controlPort}`);
            });
        } catch (e) {
            console.warn('[WakeServer] Failed to initialize control IPC:', e.message);
        }
    }

    _writeControlFile() {
        if (!this.controlFilePath || !this.controlPort) return;
        try {
            fs.mkdirSync(path.dirname(this.controlFilePath), { recursive: true });
            const tmpPath = `${this.controlFilePath}.tmp.${process.pid}`;
            fs.writeFileSync(tmpPath, JSON.stringify({
                pid: process.pid,
                controlPort: this.controlPort,
                wakePort: this.port,
                updatedAt: Date.now()
            }));
            fs.renameSync(tmpPath, this.controlFilePath);
        } catch (e) {
            console.warn('[WakeServer] Could not write control file:', e.message);
        }
    }

    _removeControlFile() {
        if (!this.controlFilePath) return;
        try {
            if (fs.existsSync(this.controlFilePath)) {
                const parsed = JSON.parse(fs.readFileSync(this.controlFilePath, 'utf-8'));
                if (!parsed || !parsed.pid || parsed.pid === process.pid) {
                    fs.unlinkSync(this.controlFilePath);
                }
            }
        } catch (_) {}
    }

    start() {
        this.stopped = false;
        this.startControlServer();
        if (!this.udpSocket) {
            this._startUdpServer();
        }
        if (!this.httpServer) {
            this._startHttpServer();
        }
    }

    _startUdpServer() {
        try {
            this.udpSocket = dgram.createSocket({ type: 'udp4', reuseAddr: true });

            this.udpSocket.on('message', (msg, rinfo) => {
                try {
                    const text = msg.toString('utf-8').trim();
                    let data = {};
                    if (text.startsWith('{')) {
                        data = JSON.parse(text);
                    }

                    const isWakeCmd = data.cmd === 'WAKE_DESKTOP' ||
                                      data.action === 'wake' ||
                                      data.action === 'silent_background' ||
                                      data.app === 'DASMO CYBER CAPTURE' ||
                                      text.includes('WAKE_DESKTOP');

                    if (isWakeCmd) {
                        const phoneIp = data.phone_ip || rinfo.address;
                        const port = data.port || 8080;
                        const phoneName = data.phone_name || data.device_name || `DASMO Phone (${phoneIp})`;
                        this._handleWake(phoneIp, port, phoneName, 'UDP', {
                            streamMode: data.stream_mode || 'CAMERA_MIC',
                            isCameraEnabled: data.is_camera_enabled !== undefined ? !!data.is_camera_enabled : true,
                            isMicEnabled: data.is_mic_enabled !== undefined ? !!data.is_mic_enabled : true
                        });
                    }
                } catch (e) {
                    console.warn('[WakeServer UDP] Error parsing message:', e.message);
                }
            });

            this.udpSocket.on('error', (err) => {
                console.warn('[WakeServer UDP Error]', err.message);
                try { this.udpSocket.close(); } catch (_) {}
            });

            this.udpSocket.bind(this.port, '0.0.0.0', () => {
                try { this.udpSocket.setBroadcast(true); } catch (_) {}
                console.log(`[+] WakeServer UDP broadcast listener active on 0.0.0.0:${this.port}`);
            });
        } catch (e) {
            console.warn('[WakeServer] Failed to initialize UDP socket:', e.message);
        }
    }

    _handleHttpRequest(req, res) {
        res.setHeader('Access-Control-Allow-Origin', '*');
        res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
        res.setHeader('Access-Control-Allow-Headers', '*');

        if (req.method === 'OPTIONS') {
            res.writeHead(204);
            res.end();
            return;
        }

        const urlObj = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
        const rawRemote = req.socket.remoteAddress || '';
        const clientIp = rawRemote.replace(/^.*:/, '');
        const isLoopback = rawRemote === '127.0.0.1' || rawRemote === '::ffff:127.0.0.1' || rawRemote === '::1' || clientIp === '127.0.0.1';

        if (urlObj.pathname === '/show') {
            if (!isLoopback) {
                res.writeHead(403, { 'Content-Type': 'application/json' });
                res.end(JSON.stringify({ status: 'forbidden' }));
                return;
            }
            this.emit('show');
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({
                status: 'ok',
                shown: true,
                app: 'DASMO CYBER CAPTURE'
            }));
        } else if (urlObj.pathname === '/wake' || urlObj.pathname === '/open' || urlObj.pathname === '/ping') {
            const phoneIp = urlObj.searchParams.get('phone_ip') || clientIp;
            const port = parseInt(urlObj.searchParams.get('port') || '8080', 10);
            const phoneName = urlObj.searchParams.get('phone_name') || `DASMO Phone (${phoneIp})`;
            const streamMode = (urlObj.searchParams.get('stream_mode') || 'CAMERA_MIC').toUpperCase();

            if (urlObj.pathname !== '/ping') {
                this._handleWake(phoneIp, port, phoneName, 'HTTP', {
                    streamMode,
                    isCameraEnabled: streamMode !== 'MIC_ONLY',
                    isMicEnabled: streamMode === 'CAMERA_MIC' || streamMode === 'MIC_ONLY'
                });
            }

            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({
                status: 'ok',
                app: 'DASMO CYBER CAPTURE',
                pid: process.pid,
                message: 'Desktop client active silently in background'
            }));
        } else {
            res.writeHead(404, { 'Content-Type': 'text/plain' });
            res.end('Not Found');
        }
    }

    _startHttpServer(retried = false) {
        if (this.stopped) return;
        try {
            const srv = http.createServer((req, res) => this._handleHttpRequest(req, res));
            this.httpServer = srv;

            srv.on('error', (err) => {
                console.warn('[WakeServer HTTP Notice]', err.message);
                if (this.httpServer === srv) {
                    this.httpServer = null;
                }
                try { srv.close(); } catch (_) {}
                if (!this.stopped && !retried && (err.code === 'EADDRINUSE' || err.code === 'EACCES')) {
                    this._httpRetryTimer = setTimeout(() => {
                        this._httpRetryTimer = null;
                        this._startHttpServer(true);
                    }, 2500);
                }
            });

            srv.listen(this.port, '0.0.0.0', () => {
                console.log(`[+] WakeServer HTTP listener active on http://0.0.0.0:${this.port}/wake`);
            });
        } catch (e) {
            console.warn('[WakeServer] Failed to initialize HTTP server:', e.message);
        }
    }

    _handleWake(phoneIp, port, phoneName, protocol, wakeMeta = {}) {
        if (!phoneIp || phoneIp === '0.0.0.0') return;
        const now = Date.now();
        const key = `${phoneIp}:${port}`;
        const prev = this.lastWakeByIp.get(key) || 0;
        const modeChanged = wakeMeta.streamMode && this.lastModeByIp?.get(key) !== wakeMeta.streamMode;
        if (!modeChanged && now - prev < 1500) {
            return;
        }
        this.lastWakeByIp.set(key, now);
        if (!this.lastModeByIp) this.lastModeByIp = new Map();
        if (wakeMeta.streamMode) this.lastModeByIp.set(key, wakeMeta.streamMode);

        console.log(`[WakeServer] Received WAKE signal from ${phoneName} (${phoneIp}:${port}, mode=${wakeMeta.streamMode || 'CAMERA_MIC'}) via ${protocol}`);
        this.emit('wake', {
            phoneIp,
            port,
            phoneName,
            protocol,
            streamMode: wakeMeta.streamMode || 'CAMERA_MIC',
            isCameraEnabled: wakeMeta.isCameraEnabled !== undefined ? wakeMeta.isCameraEnabled : true,
            isMicEnabled: wakeMeta.isMicEnabled !== undefined ? wakeMeta.isMicEnabled : true
        });
    }

    stop() {
        this.stopped = true;
        if (this._httpRetryTimer) {
            clearTimeout(this._httpRetryTimer);
            this._httpRetryTimer = null;
        }
        if (this.udpSocket) {
            try { this.udpSocket.close(); } catch (_) {}
            this.udpSocket = null;
        }
        if (this.httpServer) {
            try { this.httpServer.close(); } catch (_) {}
            this.httpServer = null;
        }
        if (this.controlServer) {
            try { this.controlServer.close(); } catch (_) {}
            this.controlServer = null;
        }
        this.controlPort = 0;
        this._removeControlFile();
    }
}

module.exports = { WakeServer, DEFAULT_WAKE_PORT };
