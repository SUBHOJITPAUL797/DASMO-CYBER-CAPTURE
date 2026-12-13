const fs = require('fs');
const path = require('path');

const MAX_MAIN_LOG_BYTES = 2 * 1024 * 1024; // 2 MB per file, keeps .1 and .2 backups

function formatLocalTimestamp(date = new Date()) {
    const pad = (n, w = 2) => String(n).padStart(w, '0');
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ` +
        `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}.${pad(date.getMilliseconds(), 3)}`;
}

function formatArg(arg) {
    if (arg instanceof Error) {
        return arg.stack || arg.message || String(arg);
    }
    if (typeof arg === 'string') return arg;
    try {
        return JSON.stringify(arg);
    } catch (_) {
        return String(arg);
    }
}

class DesktopLogger {
    constructor() {
        this.logsDir = null;
        this.mainLogPath = null;
        this.consoleHooked = false;
        this.isWriting = false;
        this.origConsole = null;
    }

    init(userDataDir) {
        if (!userDataDir) return this;
        const targetDir = path.join(userDataDir, 'logs');
        if (this.logsDir === targetDir && this.mainLogPath) {
            return this;
        }
        this.logsDir = targetDir;
        this.mainLogPath = path.join(targetDir, 'desktop.log');
        try {
            fs.mkdirSync(targetDir, { recursive: true });
        } catch (_) {}
        return this;
    }

    _rotateIfNeeded(filePath, maxBytes = MAX_MAIN_LOG_BYTES) {
        try {
            if (!fs.existsSync(filePath)) return;
            const st = fs.statSync(filePath);
            if (st.size < maxBytes) return;
            const b2 = `${filePath}.2`;
            const b1 = `${filePath}.1`;
            try { if (fs.existsSync(b2)) fs.unlinkSync(b2); } catch (_) {}
            try { if (fs.existsSync(b1)) fs.renameSync(b1, b2); } catch (_) {}
            fs.renameSync(filePath, b1);
        } catch (_) {}
    }

    write(level, scope, message, extra = null) {
        if (!this.mainLogPath || this.isWriting) return;
        this.isWriting = true;
        try {
            this._rotateIfNeeded(this.mainLogPath);
            const cleanMsg = String(message ?? '').replace(/\r?\n/g, '\n    ').trimEnd();
            const suffix = extra !== null && extra !== undefined
                ? ` | ${typeof extra === 'string' ? extra : formatArg(extra)}`
                : '';
            const line = `[${formatLocalTimestamp()}] [${String(level || 'INFO').toUpperCase().padEnd(5)}] [pid=${process.pid}] [${scope}] ${cleanMsg}${suffix}\n`;
            fs.appendFileSync(this.mainLogPath, line, 'utf-8');
        } catch (_) {
            // Never let logging failures break application execution
        } finally {
            this.isWriting = false;
        }
    }

    info(scope, msg, extra) { this.write('INFO', scope, msg, extra); }
    warn(scope, msg, extra) { this.write('WARN', scope, msg, extra); }
    error(scope, msg, extra) { this.write('ERROR', scope, msg, extra); }

    hookConsole() {
        if (this.consoleHooked) return;
        this.consoleHooked = true;
        this.origConsole = {
            log: console.log.bind(console),
            info: console.info.bind(console),
            warn: console.warn.bind(console),
            error: console.error.bind(console)
        };

        const forward = (level, origFn) => (...args) => {
            try { origFn(...args); } catch (_) {}
            const joined = args.map(formatArg).join(' ').trim();
            if (joined) {
                this.write(level, 'Console', joined);
            }
        };

        console.log = forward('INFO', this.origConsole.log);
        console.info = forward('INFO', this.origConsole.info);
        console.warn = forward('WARN', this.origConsole.warn);
        console.error = forward('ERROR', this.origConsole.error);
    }

    _readTail(filePath, maxLines = 80) {
        try {
            if (!filePath || !fs.existsSync(filePath)) return '';
            const stat = fs.statSync(filePath);
            const readSize = Math.min(stat.size, 65536);
            const fd = fs.openSync(filePath, 'r');
            const buf = Buffer.alloc(readSize);
            fs.readSync(fd, buf, 0, readSize, Math.max(0, stat.size - readSize));
            fs.closeSync(fd);
            const lines = buf.toString('utf-8').split(/\r?\n/);
            return lines.slice(-maxLines).join('\n').trim();
        } catch (_) {
            return '';
        }
    }

    getDiagnostics(maxLines = 90) {
        const files = [];
        if (this.logsDir && fs.existsSync(this.logsDir)) {
            for (const name of fs.readdirSync(this.logsDir)) {
                try {
                    const p = path.join(this.logsDir, name);
                    const st = fs.statSync(p);
                    if (st.isFile()) {
                        files.push({ name, path: p, size: st.size, updatedAt: st.mtimeMs });
                    }
                } catch (_) {}
            }
        }

        const msiLog = path.join(process.env.ProgramData || 'C:\\ProgramData', 'DASMO_CYBER_CAPTURE', 'msi_install.log');
        if (fs.existsSync(msiLog)) {
            try {
                const st = fs.statSync(msiLog);
                files.push({ name: 'msi_install.log', path: msiLog, size: st.size, updatedAt: st.mtimeMs });
            } catch (_) {}
        }

        const desktopTail = this._readTail(this.mainLogPath, maxLines);
        const watchdogTail = this._readTail(this.logsDir ? path.join(this.logsDir, 'wake_watchdog.log') : null, 45);
        const msiTail = this._readTail(msiLog, 35);

        const sections = [];
        if (desktopTail) sections.push(`=== desktop.log (latest) ===\n${desktopTail}`);
        if (watchdogTail) sections.push(`=== wake_watchdog.log (latest) ===\n${watchdogTail}`);
        if (msiTail) sections.push(`=== msi_install.log (latest) ===\n${msiTail}`);

        return {
            logsDir: this.logsDir || '',
            files: files.sort((a, b) => b.updatedAt - a.updatedAt),
            preview: sections.join('\n\n') || 'No log entries recorded yet.'
        };
    }
}

const logger = new DesktopLogger();
module.exports = { logger, DesktopLogger, formatLocalTimestamp };
