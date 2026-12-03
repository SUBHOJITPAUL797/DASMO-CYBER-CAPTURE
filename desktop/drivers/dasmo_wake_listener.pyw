"""
DASMO CYBER CAPTURE - Background Auto-Wake Watchdog Service
Silently listens for UDP broadcast wake packets from the DASMO Android App on port 8089.
- If Desktop software is NOT running: writes wake handoff info and launches it silently in tray (--hidden).
- If Desktop software IS running: forwards wake payload via HTTP localhost:8089/wake so unicast UDP packets are never lost.
Uses ~10MB RAM, 0% CPU.
"""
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
                    exe_path = val.split("--")[0].strip().strip('"').strip()
                    if os.path.exists(exe_path):
                        return exe_path
    except Exception:
        pass
    return None


def relay_to_running_desktop(phone_ip, port, phone_name):
    try:
        params = urllib.parse.urlencode({
            "phone_ip": phone_ip,
            "port": str(port),
            "phone_name": phone_name
        })
        url = f"http://127.0.0.1:{WAKE_PORT}/wake?{params}"
        req = urllib.request.Request(url)
        with urllib.request.urlopen(req, timeout=1.5) as resp:
            resp.read()
        return True
    except Exception:
        return False


def write_pending_wake(phone_ip, port, phone_name):
    try:
        payload = {
            "phoneIp": phone_ip,
            "port": int(port),
            "phoneName": phone_name,
            "timestamp": time.time()
        }
        with open(PENDING_WAKE_FILE, "w", encoding="utf-8") as f:
            json.dump(payload, f)
    except Exception:
        pass


def launch_desktop(phone_ip="", port=8080, phone_name="DASMO Phone"):
    exe = find_desktop_executable()
    if exe:
        try:
            if phone_ip:
                write_pending_wake(phone_ip, port, phone_name)
            args = [exe, "--hidden"]
            if phone_ip:
                args.extend([f"--wake-ip={phone_ip}", f"--wake-port={port}", f"--wake-name={phone_name}"])
            subprocess.Popen(
                args,
                creationflags=0x00000008 | 0x00000200 | 0x08000000,  # DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW
                close_fds=True
            )
            return True
        except Exception:
            pass
    return False


def main():
    if not acquire_single_instance_lock():
        sys.exit(0)

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)

    bound = False
    for _ in range(5):
        try:
            sock.bind(('0.0.0.0', WAKE_PORT))
            bound = True
            break
        except Exception:
            time.sleep(2)

    if not bound:
        sys.exit(0)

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

            now = time.time()
            if is_desktop_running():
                if now - last_relay_time > 1.5:
                    last_relay_time = now
                    relay_to_running_desktop(phone_ip, port, phone_name)
            else:
                if now - last_launch_time > 4.0:
                    last_launch_time = now
                    launch_desktop(phone_ip, port, phone_name)
        except Exception:
            time.sleep(0.5)


if __name__ == '__main__':
    main()
