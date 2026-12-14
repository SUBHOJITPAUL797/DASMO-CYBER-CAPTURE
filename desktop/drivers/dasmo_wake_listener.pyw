"""
DASMO CYBER CAPTURE - Background Auto-Wake Watchdog Service
Silently listens for UDP broadcast wake packets from the DASMO Android App on port 8089.
- If Desktop software is NOT running: writes wake handoff info and launches it silently in tray (--hidden).
- If Desktop software IS running: forwards wake payload via HTTP localhost:8089/wake so unicast UDP packets are never lost.
Uses ~10MB RAM, 0% CPU.
"""
import re
import logging
from logging.handlers import RotatingFileHandler
import socket
import json
import subprocess
import os
import sys
import time
import tempfile
import urllib.request
import urllib.parse

WAKE_PORT = 8089
LOCK_FILE = os.path.join(tempfile.gettempdir(), "dasmo_wake_listener.lock")
PENDING_WAKE_FILE = os.path.join(tempfile.gettempdir(), "dasmo_pending_wake.json")
UPGRADE_LOCK_FILE = os.path.join(
    os.environ.get("ProgramData") or tempfile.gettempdir(),
    "DASMO_CyberCapture_Upgrading.lock",
)
APPDATA_DIR = os.path.join(
    os.environ.get("APPDATA") or os.path.expanduser("~"),
    "dasmo-cyber-capture-desktop",
)
CONTROL_FILE = os.path.join(APPDATA_DIR, "control.json")
LOG_FILE = os.path.join(APPDATA_DIR, "logs", "wake_watchdog.log")


def _setup_logger():
    log = logging.getLogger("dasmo_wake_watchdog")
    if log.handlers:
        return log
    log.setLevel(logging.INFO)
    try:
        os.makedirs(os.path.dirname(LOG_FILE), exist_ok=True)
        handler = RotatingFileHandler(LOG_FILE, maxBytes=512 * 1024, backupCount=1, encoding="utf-8")
        formatter = logging.Formatter("[%(asctime)s] [%(levelname)s] [pid=%(process)d] %(message)s")
        handler.setFormatter(formatter)
        log.addHandler(handler)
    except Exception:
        log.addHandler(logging.NullHandler())
    return log


logger = _setup_logger()


def is_installer_upgrading():
    try:
        if os.path.exists(UPGRADE_LOCK_FILE):
            age = time.time() - os.path.getmtime(UPGRADE_LOCK_FILE)
            if 0 <= age < 180:
                return True
    except Exception:
        pass
    return False


def is_pid_alive(pid):
    try:
        output = subprocess.check_output(
            f'tasklist /FI "PID eq {pid}" /NH',
            shell=True,
            text=True,
            creationflags=0x08000000
        )
        return str(pid) in output
    except Exception:
        return False


def acquire_single_instance_lock():
    try:
        if os.path.exists(LOCK_FILE):
            with open(LOCK_FILE, "r", encoding="utf-8") as f:
                old_pid_str = f.read().strip()
            if old_pid_str.isdigit():
                old_pid = int(old_pid_str)
                if old_pid != os.getpid() and is_pid_alive(old_pid):
                    return False
        with open(LOCK_FILE, "w", encoding="utf-8") as f:
            f.write(str(os.getpid()))
        return True
    except Exception:
        return True


def is_desktop_running():
    try:
        output = subprocess.check_output(
            'tasklist /FI "IMAGENAME eq DASMO CYBER CAPTURE.exe" /NH',
            shell=True,
            text=True,
            creationflags=0x08000000  # CREATE_NO_WINDOW
        )
        if "DASMO CYBER CAPTURE.exe" in output:
            return True
    except Exception:
        pass
    return False


def find_desktop_executable():
    candidates = [
        r"C:\Program Files\DASMO CYBER CAPTURE\DASMO CYBER CAPTURE.exe",
        os.path.expandvars(r"%LOCALAPPDATA%\Programs\dasmo-cyber-capture-desktop\DASMO CYBER CAPTURE.exe"),
        os.path.expandvars(r"%LOCALAPPDATA%\Programs\DASMO CYBER CAPTURE\DASMO CYBER CAPTURE.exe"),
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "dist-msi", "win-unpacked", "DASMO CYBER CAPTURE.exe"),
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "dist-msi", "win-unpacked", "DASMO CYBER CAPTURE.exe"),
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "dist", "win-unpacked", "DASMO CYBER CAPTURE.exe"),
    ]
    for p in candidates:
        if os.path.exists(p):
            return p

    # Fallback: Check Windows Run registry key set by Electron/installer
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run") as key:
            for i in range(winreg.QueryInfoKey(key)[1]):
                name, val, _ = winreg.EnumValue(key, i)
                if "DASMO CYBER CAPTURE.exe" in val:
                    m = re.match(r'^\s*"?([^"]+?\.[Ee][Xx][Ee])"?(?:\s|$)', val)
                    if m and os.path.exists(m.group(1)):
                        return m.group(1)
    except Exception:
        pass
    return None


def get_relay_ports():
    ports = []
    try:
        if os.path.exists(CONTROL_FILE):
            with open(CONTROL_FILE, "r", encoding="utf-8") as f:
                data = json.load(f)
            cport = int(data.get("controlPort") or 0)
            cpid = int(data.get("pid") or 0)
            if cport > 0 and (cpid <= 0 or is_pid_alive(cpid)):
                ports.append(cport)
    except Exception:
        pass
    if WAKE_PORT not in ports:
        ports.append(WAKE_PORT)
    return ports


def relay_to_running_desktop(phone_ip, port, phone_name, stream_mode="CAMERA_MIC"):
    params = urllib.parse.urlencode({
        "phone_ip": phone_ip,
        "port": str(port),
        "phone_name": phone_name,
        "stream_mode": stream_mode or "CAMERA_MIC",
    })
    for target_port in get_relay_ports():
        try:
            url = f"http://127.0.0.1:{target_port}/wake?{params}"
            req = urllib.request.Request(url)
            with urllib.request.urlopen(req, timeout=1.5) as resp:
                resp.read()
            logger.info("Relayed WAKE [%s] to running desktop via 127.0.0.1:%s for %s (%s:%s)", stream_mode, target_port, phone_name, phone_ip, port)
            return True
        except Exception:
            continue
    logger.warning("Relay failed on local ports; wrote pending wake file for %s (%s:%s)", phone_name, phone_ip, port)
    write_pending_wake(phone_ip, port, phone_name, stream_mode)
    return False


def write_pending_wake(phone_ip, port, phone_name, stream_mode="CAMERA_MIC"):
    try:
        payload = {
            "phoneIp": phone_ip,
            "port": int(port),
            "phoneName": phone_name,
            "streamMode": stream_mode or "CAMERA_MIC",
            "timestamp": time.time()
        }
        with open(PENDING_WAKE_FILE, "w", encoding="utf-8") as f:
            json.dump(payload, f)
    except Exception:
        pass


def launch_desktop(phone_ip="", port=8080, phone_name="DASMO Phone", stream_mode="CAMERA_MIC"):
    if is_installer_upgrading():
        logger.info("Skipped desktop launch because MSI installer upgrade lock is active")
        return False
    exe = find_desktop_executable()
    if exe:
        try:
            if phone_ip:
                write_pending_wake(phone_ip, port, phone_name, stream_mode)
            args = [exe, "--hidden"]
            if phone_ip:
                args.extend([f"--wake-ip={phone_ip}", f"--wake-port={port}", f"--wake-name={phone_name}", f"--wake-mode={stream_mode}"])
            subprocess.Popen(
                args,
                creationflags=0x00000008 | 0x00000200 | 0x08000000,  # DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW
                close_fds=True
            )
            logger.info("Launched desktop silently (--hidden, mode=%s) from %s for %s (%s:%s)", stream_mode, exe, phone_name, phone_ip, port)
            return True
        except Exception as e:
            logger.error("Failed launching desktop exe %s: %s", exe, e)
    else:
        logger.warning("Could not locate DASMO CYBER CAPTURE.exe for wake from %s", phone_ip)
    return False


def main():
    if not acquire_single_instance_lock():
        logger.info("Another wake watchdog instance is already active; exiting cleanly")
        sys.exit(0)

    logger.info("Wake watchdog starting (lock=%s)", LOCK_FILE)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)

    bound = False
    for _ in range(5):
        try:
            sock.bind(('0.0.0.0', WAKE_PORT))
            bound = True
            break
        except Exception as e:
            logger.warning("UDP bind on 0.0.0.0:%s retrying (%s)", WAKE_PORT, e)
            time.sleep(2)

    if not bound:
        logger.error("Failed to bind UDP 0.0.0.0:%s after retries; exiting", WAKE_PORT)
        sys.exit(0)

    logger.info("UDP wake listener active on 0.0.0.0:%s", WAKE_PORT)
    last_launch_time = 0.0
    last_relay_time = 0.0

    while True:
        try:
            data, addr = sock.recvfrom(4096)
            if not data:
                continue

            text = data.decode('utf-8', errors='ignore').strip()
            parsed = {}
            if text.startswith("{"):
                try:
                    parsed = json.loads(text)
                except Exception:
                    parsed = {}

            is_wake = (
                parsed.get("cmd") == "WAKE_DESKTOP"
                or parsed.get("app") == "DASMO CYBER CAPTURE"
                or "WAKE_DESKTOP" in text
                or "DASMO" in text
            )
            if not is_wake:
                continue

            phone_ip = parsed.get("phone_ip") or addr[0]
            port = int(parsed.get("port") or 8080)
            phone_name = parsed.get("phone_name") or parsed.get("device_name") or f"DASMO Phone ({phone_ip})"
            stream_mode = str(parsed.get("stream_mode") or "CAMERA_MIC").upper()

            now = time.time()
            if is_desktop_running():
                if now - last_relay_time > 1.5:
                    last_relay_time = now
                    relay_to_running_desktop(phone_ip, port, phone_name, stream_mode)
            else:
                if now - last_launch_time > 4.0:
                    last_launch_time = now
                    launch_desktop(phone_ip, port, phone_name, stream_mode)
        except Exception as e:
            logger.exception("Unexpected error in wake watchdog loop: %s", e)
            time.sleep(0.5)


if __name__ == '__main__':
    main()
