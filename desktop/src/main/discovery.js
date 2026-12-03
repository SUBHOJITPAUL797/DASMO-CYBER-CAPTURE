const http = require('http');
const os = require('os');
const fs = require('fs');
const path = require('path');
const EventEmitter = require('events');

class NetworkDiscoveryEngine extends EventEmitter {
    constructor(cacheDir = null) {
        super();
        this.discoveredDevices = new Map();
        this.isScanning = false;
        this.scanInterval = null;
        this.bonjour = null;
        this.isConnected = false;
        this.cacheFile = cacheDir ? path.join(cacheDir, 'last_phone.json') : null;
        this.hostName = os.hostname() || 'DASMO-PC';
    }

    setIsConnected(connected) {
        this.isConnected = !!connected;
    }

    saveLastKnownPhone(ip, port, name) {
        if (!this.cacheFile || !ip) return;
        try {
            fs.writeFileSync(this.cacheFile, JSON.stringify({
                ip,
                port: port || 8080,
                name: name || `DASMO Phone (${ip})`,
                savedAt: Date.now()
            }));
        } catch (_) {}
    }

    getLastKnownPhone() {
        if (!this.cacheFile || !fs.existsSync(this.cacheFile)) return null;
        try {
            const raw = fs.readFileSync(this.cacheFile, 'utf-8');
            const parsed = JSON.parse(raw);
            if (parsed && parsed.ip) return parsed;
        } catch (_) {}
        return null;
    }

    startDiscovery() {
        // 1. Try mDNS discovery via bonjour-service
        try {
            const { Bonjour } = require('bonjour-service');
            this.bonjour = new Bonjour();

            this.bonjour.find({ type: 'dasmo-cyber-capture' }, (service) => {
                const ip = service.addresses && service.addresses.find(a => a.includes('.') && !a.startsWith('127.')) || service.host;
                const port = service.port || 8080;
                if (ip) {
                    this.probeIp(ip, port);
                }
            });
        } catch (e) {
            console.log('[Discovery] mDNS module initialization notice:', e.message);
        }

        // 2. Fast probe of last known phone IP first, then subnet scan
        this.scanLocalSubnet();

        // 3. Periodic background scan (every 8s when idle, skipped when actively connected)
        if (!this.scanInterval) {
            this.scanInterval = setInterval(() => {
                if (!this.isConnected) {
                    this.scanLocalSubnet();
                }
            }, 8000);
        }
    }

    stopDiscovery() {
        if (this.scanInterval) {
            clearInterval(this.scanInterval);
            this.scanInterval = null;
        }
        if (this.bonjour) {
            try { this.bonjour.destroy(); } catch (_) {}
            this.bonjour = null;
        }
    }

    getLocalSubnets() {
        const subnets = [];
        const virtualFilter = /vethernet|vmware|virtualbox|vbox|wsl|hyper-v|loopback|tailscale|zerotier/i;
        const interfaces = os.networkInterfaces();

        for (const name of Object.keys(interfaces)) {
            if (virtualFilter.test(name)) continue;
            for (const iface of interfaces[name]) {
                if (iface.family === 'IPv4' && !iface.internal) {
                    if (iface.address.startsWith('169.254.')) continue; // skip link-local APIPA
                    const parts = iface.address.split('.');
                    if (parts.length === 4) {
                        subnets.push({
                            prefix: `${parts[0]}.${parts[1]}.${parts[2]}`,
                            myIp: iface.address
                        });
                    }
                }
            }
        }
        return subnets;
    }

    async scanLocalSubnet(force = false) {
        if (this.isScanning) return;
        this.isScanning = true;

        try {
            // 1. Instant probe of last connected phone before scanning 254 IPs
            const cached = this.getLastKnownPhone();
            if (cached && cached.ip && (!this.isConnected || force)) {
                await this.probeIp(cached.ip, cached.port || 8080);
                if (this.isConnected && !force) return;
            }

            const subnets = this.getLocalSubnets();
            const allTargets = [];

            for (const sub of subnets) {
                for (let i = 1; i <= 254; i++) {
                    const targetIp = `${sub.prefix}.${i}`;
                    if (targetIp !== sub.myIp) {
                        allTargets.push(targetIp);
                    }
                }
            }

            // Batch 24 concurrent lightweight HTTP probes
            const batchSize = 24;
            for (let i = 0; i < allTargets.length; i += batchSize) {
                if (this.isConnected && !force) break;
                const batch = allTargets.slice(i, i + batchSize);
                await Promise.allSettled(batch.map(ip => this.probeIp(ip, 8080)));
            }
        } finally {
            this.isScanning = false;
        }
    }

    probeIp(ip, port = 8080) {
        return new Promise((resolve) => {
            const req = http.get({
                host: ip,
                port: port,
                path: `/status.json?pc_name=${encodeURIComponent(this.hostName)}&_t=${Date.now()}`,
                headers: {
                    'X-Dasmo-Host': this.hostName
                },
                timeout: 1100
            }, (res) => {
                if (res.statusCode === 200) {
                    let rawData = '';
                    res.on('data', chunk => rawData += chunk);
                    res.on('end', () => {
                        try {
                            let json;
                            try {
                                json = JSON.parse(rawData);
                            } catch (_) {
                                // Backwards-compatible fallback if an older APK sent UTF-16 length in Content-Length (truncating closing quotes/braces)
                                const trimmed = rawData.trim();
                                const lastCompleteComma = trimmed.lastIndexOf(',"');
                                if (trimmed.startsWith('{') && lastCompleteComma > 0) {
                                    json = JSON.parse(trimmed.slice(0, lastCompleteComma) + '}');
                                } else {
                                    throw _;
                                }
                            }
                            if (json.app && (json.app.includes('DASMO') || json.app.includes('AirLink') || json.app.includes('CYBER'))) {
                                const friendlyName = json.device_name || json.model || json.app;
                                const dev = this.probeAndRegisterDevice(ip, port, friendlyName, json);
                                resolve(dev);
                                return;
                            }
                        } catch (_) {}
                        resolve(null);
                    });
                } else {
                    res.resume();
                    resolve(null);
                }
            });

            req.on('error', () => resolve(null));
            req.on('timeout', () => {
                req.destroy();
                resolve(null);
            });
        });
    }

    probeAndRegisterDevice(ip, port, deviceName, statusData = null) {
        const id = `${ip}:${port}`;
        const existing = this.discoveredDevices.get(id);
        const now = Date.now();

        const resolvedName = (statusData && statusData.device_name) || deviceName || (existing ? existing.name : 'DASMO Phone');

        // Purge older stale entries that represent the exact same phone model on an outdated DHCP IP
        if (resolvedName && !resolvedName.startsWith('DASMO Phone (')) {
            for (const [otherId, otherDev] of this.discoveredDevices.entries()) {
                if (otherId !== id && otherDev.name === resolvedName && (now - (otherDev.lastSeen || 0)) > 6000) {
                    this.discoveredDevices.delete(otherId);
                    this.emit('device_lost', otherId);
                }
            }
        }

        const device = {
            id: id,
            ip: ip,
            port: port,
            name: resolvedName,
            lastSeen: now,
            status: statusData || (existing ? existing.status : {}),
            streamUrl: `http://${ip}:${port}/video_feed`,
            snapshotUrl: `http://${ip}:${port}/snapshot.jpg`,
            audioUrl: `http://${ip}:${port}/audio_feed`,
            speakerUrl: `http://${ip}:${port}/speaker_feed`,
            controlUrl: `http://${ip}:${port}/api/control`
        };

        this.discoveredDevices.set(id, device);
        this.emit('device_discovered', device);
        return device;
    }

    getDevices() {
        const now = Date.now();
        const active = [];
        for (const [id, dev] of this.discoveredDevices.entries()) {
            if (now - dev.lastSeen < 25000) {
                active.push(dev);
            } else {
                this.discoveredDevices.delete(id);
                this.emit('device_lost', id);
            }
        }
        return active;
    }
}

module.exports = { NetworkDiscoveryEngine };
