# ==============================================================================
# DASMO CYBER CAPTURE // ULTRA-LOW LATENCY REAL-TIME VIRTUAL CAMERA DRIVER
# Transport: Dedicated WebSocket binary JPEG (/ws/video)
# Engine:    Hardware-accelerated SIMD decoding (simplejpeg / libjpeg-turbo)
# Anti-Lag:  Socket buffer draining (select.select) — 0 queued stale frames
# Framerate: True 60.0 FPS clock synchronization into DirectShow
# Device:    "DASMO CAMERA" -> WhatsApp / Zoom / Teams / Google Meet / OBS
# ==============================================================================

import os
import sys
import time
import threading
import struct
import socket
import select
import base64
import urllib.request
import ctypes
import numpy as np


def start_parent_watchdog(on_parent_exit=None):
    """Monitors parent Electron process via Win32 handle; cleanly exits if parent dies to avoid orphaned locks."""
    if os.name != 'nt':
        return
    try:
        ppid = os.getppid()
        if not ppid or ppid <= 4:
            return
        SYNCHRONIZE = 0x00100000
        WAIT_OBJECT_0 = 0x00000000
        handle = ctypes.windll.kernel32.OpenProcess(SYNCHRONIZE, False, ppid)
        if not handle:
            return

        def _watch():
            try:
                res = ctypes.windll.kernel32.WaitForSingleObject(handle, 0xFFFFFFFF)
                ctypes.windll.kernel32.CloseHandle(handle)
                if res == WAIT_OBJECT_0:
                    print("[Watchdog] Parent Electron process terminated. Cleaning up virtual camera...", flush=True)
                    if on_parent_exit:
                        try:
                            on_parent_exit()
                        except Exception:
                            pass
                    os._exit(0)
            except Exception:
                pass

        t = threading.Thread(target=_watch, daemon=True)
        t.start()
    except Exception:
        pass

if hasattr(sys.stdout, 'reconfigure'):
    sys.stdout.reconfigure(encoding='utf-8', errors='replace', line_buffering=True)
if hasattr(sys.stderr, 'reconfigure'):
    sys.stderr.reconfigure(encoding='utf-8', errors='replace', line_buffering=True)

HAS_SIMPLEJPEG = False
try:
    import simplejpeg
    HAS_SIMPLEJPEG = True
except ImportError:
    pass

try:
    import cv2
except ImportError:
    cv2 = None

try:
    import pyvirtualcam
except ImportError:
    pyvirtualcam = None

RAW_ARG = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
if ":" in RAW_ARG:
    parts = RAW_ARG.split(":")
    PHONE_IP = parts[0].replace("http://", "").replace("https://", "").strip()
    PORT = int(parts[1].strip())
else:
    PHONE_IP = RAW_ARG.replace("http://", "").replace("https://", "").strip()
    PORT = 8080

TARGET_FPS = int(sys.argv[2]) if len(sys.argv) > 2 else 60
RAW_BG_MODE = sys.argv[3].lower() if len(sys.argv) > 3 else "raw"
RAW_BG_COLOR = sys.argv[4] if len(sys.argv) > 4 else "255,255,255"

INIT_COLOR = (255, 255, 255)
try:
    c_parts = [int(x.strip()) for x in RAW_BG_COLOR.split(",")]
    if len(c_parts) == 3:
        INIT_COLOR = (c_parts[0], c_parts[1], c_parts[2])
except Exception:
    pass

INIT_MODE = "color" if RAW_BG_MODE in ["color", "white", "blue", "red"] else "raw"
VALID_FIT_MODES = ("auto", "square", "passport", "wide", "fit")
RAW_FIT_MODE = sys.argv[5].strip().lower() if len(sys.argv) > 5 else "auto"
INIT_FIT_MODE = RAW_FIT_MODE if RAW_FIT_MODE in VALID_FIT_MODES else "auto"

WS_URL   = f"ws://{PHONE_IP}:{PORT}/ws/video"
HTTP_URL = f"http://{PHONE_IP}:{PORT}/video_feed"


def enable_realtime_windows_timer():
    """Requests 1ms Windows multimedia timer so 60 FPS frame sleep aligns cleanly (eliminates 15.6ms jitter)."""
    if os.name != 'nt':
        return
    try:
        ctypes.windll.winmm.timeBeginPeriod(1)
    except Exception:
        pass


def boost_video_thread_priority():
    if os.name != 'nt':
        return
    try:
        h_thread = ctypes.windll.kernel32.GetCurrentThread()
        ctypes.windll.kernel32.SetThreadPriority(h_thread, 1)  # THREAD_PRIORITY_ABOVE_NORMAL
    except Exception:
        pass


def extract_latest_jpeg_from_buffer(buf: bytes):
    """Finds and returns ONLY the newest complete JPEG frame in buf plus unparsed remainder (zero stale queue)."""
    latest_jpeg = None
    search_pos = 0
    while True:
        start = buf.find(b'\xff\xd8', search_pos)
        if start == -1:
            tail = buf[search_pos:] if latest_jpeg is not None else b""
            return latest_jpeg, tail
        end = buf.find(b'\xff\xd9', start + 2)
        if end == -1:
            return latest_jpeg, buf[start:]
        latest_jpeg = bytes(buf[start:end + 2])
        search_pos = end + 2


def trim_solid_bars(frame: np.ndarray) -> np.ndarray:
    """Conservatively trims dark Gallery/screen letterbox bars from edges without cutting bright walls or hair."""
    if frame is None or frame.ndim != 3:
        return frame
    h, w = frame.shape[:2]
    if h < 120 or w < 120:
        return frame

    # Fast downsample luminance check for <0.1ms runtime
    scale = min(1.0, 240.0 / float(max(h, w)))
    if scale < 1.0:
        small = cv2.resize(frame, (max(16, int(w * scale)), max(16, int(h * scale))), interpolation=cv2.INTER_NEAREST)
    else:
        small = frame
    gray = small.mean(axis=2)
    sh, sw = gray.shape

    def is_dark_bar(strip):
        return float(np.percentile(strip, 95)) < 26.0 and float(np.std(strip)) < 14.0

    max_y = int(sh * 0.35)
    max_x = int(sw * 0.35)

    top = 0
    while top < max_y and is_dark_bar(gray[top, :]):
        top += 1
    bot = sh
    while (sh - bot) < max_y and bot > top + int(sh * 0.40) and is_dark_bar(gray[bot - 1, :]):
        bot -= 1

    left = 0
    while left < max_x and is_dark_bar(gray[top:bot, left]):
        left += 1
    right = sw
    while (sw - right) < max_x and right > left + int(sw * 0.40) and is_dark_bar(gray[top:bot, right - 1]):
        right -= 1

    if top == 0 and bot == sh and left == 0 and right == sw:
        return frame
    if (bot - top) < int(sh * 0.40) or (right - left) < int(sw * 0.40):
        return frame

    y0 = int(round(top / float(sh) * h))
    y1 = int(round(bot / float(sh) * h))
    x0 = int(round(left / float(sw) * w))
    x1 = int(round(right / float(sw) * w))
    if (y1 - y0) < int(h * 0.40) or (x1 - x0) < int(w * 0.40):
        return frame
    return frame[y0:y1, x0:x1]


def resolve_target_dimensions(src_w: int, src_h: int, fit_mode: str = "auto"):
    """Selects optimal virtual camera dimensions for portal compatibility (Auto -> Square 1:1 on portrait)."""
    mode = (fit_mode or "auto").strip().lower()
    if mode == "square":
        return 720, 720
    if mode == "passport":
        return 720, 960
    if mode == "wide":
        return 1280, 720
    if mode == "fit":
        safe_w = max(2, int(src_w))
        safe_h = max(2, int(src_h))
        long_edge = max(safe_w, safe_h)
        if long_edge > 1280:
            s = 1280.0 / float(long_edge)
            safe_w = int(round(safe_w * s))
            safe_h = int(round(safe_h * s))
        return max(2, safe_w & ~1), max(2, safe_h & ~1)

    # Auto mode: portrait phone screen / portrait camera -> 720x720 Square (zero black pillarbox bars on Govt/ABHA portals)
    if src_h > src_w * 1.12:
        return 720, 720
    safe_w = max(2, int(src_w))
    safe_h = max(2, int(src_h))
    if safe_w > 1280:
        s = 1280.0 / float(safe_w)
        safe_w = int(round(safe_w * s))
        safe_h = int(round(safe_h * s))
    return max(2, safe_w & ~1), max(2, safe_h & ~1)


def compute_person_crop_center(prob_cropped: np.ndarray):
    """Returns normalized (cx, cy) head-and-shoulders crop anchor from a segmentation probability map, or None."""
    if prob_cropped is None or prob_cropped.size == 0:
        return None
    nh, nw = prob_cropped.shape[:2]
    mask = prob_cropped > 0.55
    area_ratio = float(mask.mean())
    if area_ratio < 0.04 or area_ratio > 0.92:
        return None
    ys, xs = np.where(mask)
    if len(xs) < 20:
        return None
    x_min = float(np.percentile(xs, 3))
    x_max = float(np.percentile(xs, 97))
    y_top = float(np.percentile(ys, 2))
    y_bot = float(np.percentile(ys, 98))
    cx = (0.5 * (x_min + x_max)) / float(max(1, nw))
    # Bias toward upper torso / face (~36% down the person box) so forehead & hair stay comfortably framed
    cy = (y_top + 0.36 * (y_bot - y_top)) / float(max(1, nh))
    cx = max(0.15, min(0.85, cx))
    cy = max(0.20, min(0.65, cy))
    return (cx, cy)


def fit_frame_preserve_aspect(frame: np.ndarray, target_w: int, target_h: int) -> np.ndarray:
    """Resizes frame to (target_w, target_h), letterboxing/pillarboxing when aspect ratio differs."""
    fh, fw = frame.shape[:2]
    if fw == target_w and fh == target_h:
        return frame
    if fw <= 0 or fh <= 0 or target_w <= 0 or target_h <= 0:
        return frame

    src_aspect = fw / float(fh)
    dst_aspect = target_w / float(target_h)
    if abs(src_aspect - dst_aspect) / dst_aspect <= 0.08:
        return cv2.resize(frame, (target_w, target_h), interpolation=cv2.INTER_LINEAR)

    scale = min(target_w / float(fw), target_h / float(fh))
    new_w = max(2, min(target_w, int(round(fw * scale))))
    new_h = max(2, min(target_h, int(round(fh * scale))))
    interp = cv2.INTER_AREA if scale < 1.0 else cv2.INTER_LINEAR
    resized = cv2.resize(frame, (new_w, new_h), interpolation=interp)

    canvas = np.zeros((target_h, target_w, 3), dtype=frame.dtype)
    off_x = (target_w - new_w) // 2
    off_y = (target_h - new_h) // 2
    canvas[off_y:off_y + new_h, off_x:off_x + new_w] = resized
    return canvas


def smart_fit_frame(
    frame: np.ndarray,
    target_w: int,
    target_h: int,
    fit_mode: str = "auto",
    subject_center=(0.5, 0.42),
    trim_bars: bool = True
) -> np.ndarray:
    """Produces a clean full-bleed (zero black bars) crop centered on subject, or uncropped letterbox in 'fit' mode."""
    if frame is None or frame.ndim != 3:
        return frame
    mode = (fit_mode or "auto").strip().lower()
    if mode == "fit":
        return fit_frame_preserve_aspect(frame, target_w, target_h)

    clean = trim_solid_bars(frame) if trim_bars else frame
    ch, cw = clean.shape[:2]
    if cw == target_w and ch == target_h:
        return clean
    if cw <= 0 or ch <= 0 or target_w <= 0 or target_h <= 0:
        return clean

    src_aspect = cw / float(ch)
    dst_aspect = target_w / float(target_h)
    if abs(src_aspect - dst_aspect) / dst_aspect <= 0.06:
        interp = cv2.INTER_AREA if cw > target_w else cv2.INTER_LINEAR
        return cv2.resize(clean, (target_w, target_h), interpolation=interp)

    # Full-bleed cover crop (zero black bars, zero stretching) anchored at subject_center
    scale = max(target_w / float(cw), target_h / float(ch))
    crop_w = min(cw, max(2, int(round(target_w / scale))))
    crop_h = min(ch, max(2, int(round(target_h / scale))))
    cx, cy = subject_center if subject_center is not None else (0.5, 0.42)
    x0 = int(round(float(cx) * cw - crop_w / 2.0))
    y0 = int(round(float(cy) * ch - crop_h / 2.0))
    x0 = max(0, min(cw - crop_w, x0))
    y0 = max(0, min(ch - crop_h, y0))

    cropped = clean[y0:y0 + crop_h, x0:x0 + crop_w]
    interp = cv2.INTER_AREA if crop_w > target_w or crop_h > target_h else cv2.INTER_LINEAR
    return cv2.resize(cropped, (target_w, target_h), interpolation=interp)


class AIBgSegmenter:
    """High-Definition Studio Matting & AI Segmentation Engine for Portal Live Photos & Virtual Webcam."""
    def __init__(self, initial_mode="raw", initial_color=(255, 255, 255)):
        self.net = None
        self.input_dims = (256, 256)
        driver_dir = os.path.dirname(os.path.abspath(__file__))
        
        # Prioritize 256x256 square portrait model for 2x finer facial & hair resolution
        model_candidates = [
            (os.path.join(driver_dir, "selfie_segmentation.tflite"), (256, 256)),
            (os.path.join(driver_dir, "..", "src", "renderer", "vendor", "mediapipe", "selfie_segmentation.tflite"), (256, 256)),
            (os.path.join(driver_dir, "selfie_segmentation_landscape.tflite"), (256, 144)),
            (os.path.join(driver_dir, "..", "src", "renderer", "vendor", "mediapipe", "selfie_segmentation_landscape.tflite"), (256, 144)),
        ]
        
        for mp, dims in model_candidates:
            if os.path.exists(mp):
                try:
                    self.net = cv2.dnn.readNetFromTFLite(mp)
                    self.input_dims = dims
                    print(f"[+] Loaded Studio AI Segmentation Engine: {os.path.basename(mp)} {dims}", flush=True)
                    break
                except Exception as e:
                    print(f"[!] Could not load TFLite model {mp}: {e}", flush=True)

        self.lock = threading.Lock()
        self.bg_mode = initial_mode
        self.bg_color = initial_color
        self.latest_raw_frame = None
        self.latest_alpha = None
        self.latest_inv_alpha = None
        self.latest_mask_dims = (0, 0)
        self.needs_tracking = False
        self.subject_center = (0.5, 0.42)
        self.running = True

        if self.net is not None:
            self.worker_thread = threading.Thread(target=self._inference_loop, daemon=True)
            self.worker_thread.start()
        else:
            print("[!] AI background model not found. Running in standard raw mode.", flush=True)

    def set_mode(self, mode, color=None):
        with self.lock:
            self.bg_mode = mode
            if color is not None:
                self.bg_color = color
        print(f"[CAM] Virtual Camera BG set to: {mode} {self.bg_color if mode == 'color' else ''}", flush=True)

    def update_raw_frame(self, frame):
        with self.lock:
            self.latest_raw_frame = frame

    def set_tracking_needed(self, needed: bool):
        with self.lock:
            self.needs_tracking = bool(needed)

    def get_subject_center(self):
        with self.lock:
            return self.subject_center

    def _inference_loop(self):
        while self.running:
            with self.lock:
                mode = self.bg_mode
                needs_tracking = self.needs_tracking
                frame = self.latest_raw_frame

            if (mode != "color" and not needs_tracking) or frame is None or self.net is None:
                time.sleep(0.08)
                continue

            try:
                h, w = frame.shape[:2]
                target_w, target_h = self.input_dims

                # Letterbox to preserve human body & head proportions without squishing
                scale = min(target_w / w, target_h / h)
                nw, nh = max(1, int(w * scale)), max(1, int(h * scale))
                scaled = cv2.resize(frame, (nw, nh), interpolation=cv2.INTER_LINEAR)

                canvas = np.zeros((target_h, target_w, 3), dtype=np.uint8)
                dx = (target_w - nw) // 2
                dy = (target_h - nh) // 2
                canvas[dy:dy+nh, dx:dx+nw] = scaled

                # Feed RGB normalized image into MediaPipe TFLite
                blob = cv2.dnn.blobFromImage(canvas, 1.0 / 255.0, (target_w, target_h), swapRB=False)
                self.net.setInput(blob)
                out = self.net.forward()
                prob_small = out[0, 0] # Continuous float32 [0.0, 1.0]

                # Unpad back to original aspect ratio
                prob_cropped = prob_small[dy:dy+nh, dx:dx+nw]

                # Update smoothed head-and-shoulders crop anchor for smart portal framing
                detected_center = compute_person_crop_center(prob_cropped)
                with self.lock:
                    prev_cx, prev_cy = self.subject_center
                    if detected_center is not None:
                        ncx, ncy = detected_center
                        self.subject_center = (0.30 * ncx + 0.70 * prev_cx, 0.30 * ncy + 0.70 * prev_cy)
                    else:
                        self.subject_center = (0.15 * 0.5 + 0.85 * prev_cx, 0.15 * 0.48 + 0.85 * prev_cy)

                if mode != "color":
                    time.sleep(0.32)
                    continue

                # Sub-pixel continuous probability upscaling with bicubic interpolation
                prob_full = cv2.resize(prob_cropped, (w, h), interpolation=cv2.INTER_CUBIC)
                prob_full = np.clip(prob_full, 0.0, 1.0)

                # Smoothstep Hermite sigmoid curve for razor-sharp, natural human edges:
                # 0.52 to 0.78 cleanly separates person from background chairs & shadows
                edge0, edge1 = 0.52, 0.78
                t = np.clip((prob_full - edge0) / (edge1 - edge0), 0.0, 1.0)
                alpha = (t * t * (3.0 - 2.0 * t)).astype(np.float32)

                # Morphological noise & island removal:
                # Retain only the main connected person component, eliminating background chair parts
                core = (prob_full > 0.60).astype(np.uint8)
                num_labels, labels, stats, _ = cv2.connectedComponentsWithStats(core, connectivity=8)
                if num_labels > 1:
                    areas = stats[1:, cv2.CC_STAT_AREA]
                    largest_label = 1 + np.argmax(areas)
                    person_mask = (labels == largest_label).astype(np.uint8)
                    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (15, 15))
                    person_mask = cv2.dilate(person_mask, kernel).astype(np.float32)
                    alpha = alpha * person_mask

                # Antialiasing Gaussian feathering on alpha (smooth sub-pixel transition)
                alpha = cv2.GaussianBlur(alpha, (5, 5), 0)
                inv_alpha = 1.0 - alpha

                with self.lock:
                    self.latest_alpha = alpha
                    self.latest_inv_alpha = inv_alpha
                    self.latest_mask_dims = (w, h)
            except Exception as e:
                time.sleep(0.04)

            time.sleep(0.015)

    def apply_background(self, frame):
        with self.lock:
            mode = self.bg_mode
            color = self.bg_color
            alpha = self.latest_alpha
            inv_alpha = self.latest_inv_alpha
            mask_dims = self.latest_mask_dims

        if mode != "color" or alpha is None:
            return frame

        h, w = frame.shape[:2]
        if mask_dims != (w, h):
            alpha = cv2.resize(alpha, (w, h), interpolation=cv2.INTER_LINEAR)
            inv_alpha = 1.0 - alpha

        bg_frame = np.full((h, w, 3), color, dtype=np.uint8)
        # Native OpenCV SIMD linear alpha blending: true 60 FPS sub-pixel quality!
        return cv2.blendLinear(frame, bg_frame, alpha, inv_alpha)



current_freeze_frame = None
freeze_lock = threading.Lock()
fit_state = {"mode": INIT_FIT_MODE, "version": 0}
fit_lock = threading.Lock()

def stdin_control_loop(segmenter):
    """Listens for dynamic background color, framing fit mode, and freeze/unfreeze commands from desktop companion UI."""
    global current_freeze_frame
    while True:
        try:
            line = sys.stdin.readline()
            if not line:
                break
            line = line.strip()
            if not line:
                continue
            parts = line.split()
            if parts[0] == "BG_MODE":
                if parts[1] == "raw":
                    segmenter.set_mode("raw")
                elif parts[1] == "color" and len(parts) >= 5:
                    r = int(parts[2])
                    g = int(parts[3])
                    b = int(parts[4])
                    segmenter.set_mode("color", (r, g, b))
            elif parts[0] == "FIT_MODE" and len(parts) >= 2:
                new_mode = parts[1].strip().lower()
                if new_mode in VALID_FIT_MODES:
                    with fit_lock:
                        if fit_state["mode"] != new_mode:
                            fit_state["mode"] = new_mode
                            fit_state["version"] += 1
                    print(f"[VirtualCam] Portal Fit mode set to: {new_mode}", flush=True)
            elif parts[0] == "FREEZE_FILE" and len(parts) >= 2:
                img_path = line[len("FREEZE_FILE "):].strip()
                if os.path.exists(img_path):
                    bgr = cv2.imread(img_path)
                    if bgr is not None:
                        rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
                        with freeze_lock:
                            current_freeze_frame = rgb
                        print(f"[VirtualCam] Frozen on studio photo: {img_path}", flush=True)
            elif parts[0] == "UNFREEZE":
                with freeze_lock:
                    current_freeze_frame = None
                print("[VirtualCam] Resumed live camera stream", flush=True)
        except Exception:
            time.sleep(0.1)



def decode_jpeg_to_rgb(jpeg_bytes):
    """Decodes JPEG directly into RGB numpy uint8 array with zero intermediate overhead."""
    if HAS_SIMPLEJPEG:
        try:
            return simplejpeg.decode_jpeg(jpeg_bytes, colorspace='RGB')
        except Exception:
            pass
    arr = np.frombuffer(jpeg_bytes, dtype=np.uint8)
    bgr = cv2.imdecode(arr, cv2.IMREAD_COLOR)
    if bgr is not None:
        return cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
    return None


class WebSocketJpegGrabber:
    def __init__(self, ip, port):
        self.ip = ip
        self.port = port
        self.latest_frame = None
        self.lock = threading.Lock()
        self.running = True
        self.has_first_frame = False
        self.connected = False
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def _ws_handshake(self, sock):
        key = base64.b64encode(os.urandom(16)).decode()
        req = (
            f"GET /ws/video HTTP/1.1\r\n"
            f"Host: {self.ip}:{self.port}\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            f"Sec-WebSocket-Version: 13\r\n"
            f"\r\n"
        )
        sock.sendall(req.encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = sock.recv(4096)
            if not chunk:
                raise ConnectionError("WS handshake: server closed")
            resp += chunk
        if b"101 Switching Protocols" not in resp:
            raise ConnectionError(f"WS handshake failed: {resp[:200]}")

    def _recv_exact(self, sock, n):
        buf = bytearray(n)
        view = memoryview(buf)
        pos = 0
        while pos < n:
            chunk_len = sock.recv_into(view[pos:])
            if not chunk_len:
                raise ConnectionError("Socket closed mid-frame")
            pos += chunk_len
        return bytes(buf)

    def _read_ws_frame(self, sock):
        header = self._recv_exact(sock, 2)
        opcode = header[0] & 0x0F
        masked = (header[1] & 0x80) != 0
        payload_len = header[1] & 0x7F
        if payload_len == 126:
            payload_len = struct.unpack("!H", self._recv_exact(sock, 2))[0]
        elif payload_len == 127:
            payload_len = struct.unpack("!Q", self._recv_exact(sock, 8))[0]
        mask_key = self._recv_exact(sock, 4) if masked else None
        payload = self._recv_exact(sock, payload_len)
        if masked and mask_key and payload:
            mask_bytes = (mask_key * ((len(payload) // 4) + 1))[:len(payload)]
            payload = np.bitwise_xor(np.frombuffer(payload, dtype=np.uint8), np.frombuffer(mask_bytes, dtype=np.uint8)).tobytes()
        if opcode == 8:
            raise ConnectionError("Server sent WS close frame")
        return payload if opcode == 2 else None

    def _run(self):
        boost_video_thread_priority()
        while self.running:
            sock = None
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 262144)
                sock.settimeout(5)
                sock.connect((self.ip, self.port))
                sock.settimeout(15)
                self._ws_handshake(sock)
                self.connected = True
                print(f"[+] WebSocket connected: {self.ip}:{self.port}/ws/video")
                while self.running:
                    payload = self._read_ws_frame(sock)
                    if payload and len(payload) > 100:
                        # ANTI-LAG ZERO-QUEUE CONFLATION:
                        # If more frames are already buffered in the OS socket queue due to Wi-Fi jitter,
                        # drain older frames immediately and decode only the freshest frame!
                        while True:
                            rlist, _, _ = select.select([sock], [], [], 0)
                            if not rlist:
                                break
                            try:
                                fresher = self._read_ws_frame(sock)
                                if fresher and len(fresher) > 100:
                                    payload = fresher
                                else:
                                    break
                            except Exception:
                                break

                        rgb_frame = decode_jpeg_to_rgb(payload)
                        if rgb_frame is not None:
                            with self.lock:
                                self.latest_frame = rgb_frame
                                self.has_first_frame = True
            except Exception as e:
                self.connected = False
                if self.running:
                    print(f"[*] WS video notice ({type(e).__name__}: {e}) - auto-reconnecting in 0.5s...", flush=True)
                    time.sleep(0.5)
            finally:
                if sock:
                    try: sock.close()
                    except: pass

    def read(self):
        with self.lock:
            f = self.latest_frame
            return f is not None, f

    def release(self):
        self.running = False


class MjpegJpegGrabber:
    def __init__(self, url):
        self.url = url
        self.latest_frame = None
        self.lock = threading.Lock()
        self.running = True
        self.has_first_frame = False
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def _run(self):
        boost_video_thread_priority()
        while self.running:
            try:
                req = urllib.request.Request(self.url)
                req.add_header("User-Agent", "DASMO-CYBER-CAPTURE-Desktop")
                with urllib.request.urlopen(req, timeout=6) as resp:
                    print("[+] MJPEG fallback connected", flush=True)
                    buf = bytearray()
                    while self.running:
                        chunk = resp.read(16384)
                        if not chunk:
                            break
                        buf.extend(chunk)
                        jpeg_data, rem = extract_latest_jpeg_from_buffer(buf)
                        buf = bytearray(rem)
                        if len(buf) > 524288:
                            buf.clear()
                        if jpeg_data:
                            rgb_frame = decode_jpeg_to_rgb(jpeg_data)
                            if rgb_frame is not None:
                                with self.lock:
                                    self.latest_frame = rgb_frame
                                    self.has_first_frame = True
            except Exception as e:
                if self.running:
                    print(f"[*] MJPEG fallback reconnecting ({e})...", flush=True)
                    time.sleep(1.0)

    def read(self):
        with self.lock:
            f = self.latest_frame
            return f is not None, f

    def release(self):
        self.running = False


def run_virtual_camera():
    if cv2 is None:
        print("[ERROR] OpenCV not installed. Run: pip install opencv-python", flush=True)
        sys.exit(1)
    if pyvirtualcam is None:
        print("[ERROR] pyvirtualcam not installed. Run: pip install pyvirtualcam", flush=True)
        sys.exit(1)

    enable_realtime_windows_timer()
    boost_video_thread_priority()

    print("==========================================================", flush=True)
    print("  [CAM] DASMO CYBER CAPTURE // 60 FPS WEBSOCKET DRIVER   ", flush=True)
    print(f"  Phone Target: {PHONE_IP}:{PORT}", flush=True)
    print(f"  Stream URL:   {WS_URL}", flush=True)
    print(f"  Target Clock: {TARGET_FPS} FPS (1ms MMTimer Ultra-Low Latency)", flush=True)
    print(f"  SIMD Engine:  {'simplejpeg (libjpeg-turbo direct RGB)' if HAS_SIMPLEJPEG else 'OpenCV fallback'}", flush=True)
    print(f"  AI Background: {'ACTIVE (' + str(INIT_COLOR) + ')' if INIT_MODE == 'color' else 'RAW (Ready)'}", flush=True)
    print(f"  Portal Fit:    {INIT_FIT_MODE.upper()} (Auto-fill, zero black bars)", flush=True)
    print("==========================================================", flush=True)

    ai_segmenter = AIBgSegmenter(initial_mode=INIT_MODE, initial_color=INIT_COLOR)
    stdin_thread = threading.Thread(target=stdin_control_loop, args=(ai_segmenter,), daemon=True)
    stdin_thread.start()

    print("[*] Connecting via WebSocket (zero green-screen mode)...")
    grabber = WebSocketJpegGrabber(PHONE_IP, PORT)
    start_parent_watchdog(on_parent_exit=grabber.release)

    for _ in range(120):
        if grabber.has_first_frame:
            break
        time.sleep(0.05)

    if not grabber.has_first_frame:
        print("[!] WebSocket: waiting on first frame, trying MJPEG fallback...")
        grabber.release()
        grabber = MjpegJpegGrabber(HTTP_URL)
        for _ in range(120):
            if grabber.has_first_frame:
                break
            time.sleep(0.05)

    ret, initial_frame = grabber.read()
    if not ret or initial_frame is None:
        print(f"[ERROR] No frame from {PHONE_IP}:{PORT}. Is DASMO app running?")
        grabber.release()
        sys.exit(1)

    h, w = initial_frame.shape[:2]
    with fit_lock:
        cur_fit_mode = fit_state["mode"]
        last_fit_version = fit_state["version"]
    out_w, out_h = resolve_target_dimensions(w, h, cur_fit_mode)
    print(f"[+] Stream: {w}x{h} -> Virtual Cam Output: {out_w}x{out_h} (fit={cur_fit_mode})", flush=True)
    print("[+] Launching Windows Virtual Camera (DASMO CAMERA)...", flush=True)

    def stream_loop(cam_instance, active_fit_version):
        target_w = cam_instance.width
        target_h = cam_instance.height
        print(f"\n[SUCCESS] Virtual Camera ACTIVE: '{cam_instance.device}' {target_w}x{target_h} @ {TARGET_FPS} FPS", flush=True)
        print("[*] WhatsApp / Zoom / Teams / OBS -> Settings -> Camera", flush=True)
        print(f"[*]   Select: '{cam_instance.device}'", flush=True)
        print(f"[*] Smart Portal Framing active (zero black bars)!\n", flush=True)
        last_valid_frame = None
        pending_dims = None
        pending_since = 0.0
        while True:
            with fit_lock:
                fit_mode_now = fit_state["mode"]
                fit_ver_now = fit_state["version"]

            with freeze_lock:
                frozen = current_freeze_frame

            if frozen is not None:
                if fit_ver_now != active_fit_version:
                    fw, fh = frozen.shape[1], frozen.shape[0]
                    dw, dh = resolve_target_dimensions(fw, fh, fit_mode_now)
                    if (dw, dh) != (target_w, target_h):
                        return (dw, dh), fit_ver_now
                    active_fit_version = fit_ver_now
                out_frozen = smart_fit_frame(
                    frozen, target_w, target_h,
                    fit_mode=fit_mode_now,
                    subject_center=ai_segmenter.get_subject_center(),
                    trim_bars=False
                )
                cam_instance.send(out_frozen)
                cam_instance.sleep_until_next_frame()
                continue

            r, raw_f = grabber.read()
            if r and raw_f is not None:
                rw, rh = raw_f.shape[1], raw_f.shape[0]
                dw, dh = resolve_target_dimensions(rw, rh, fit_mode_now)
                if fit_ver_now != active_fit_version:
                    if (dw, dh) != (target_w, target_h):
                        print(f"[VirtualCam] Switching output resolution {target_w}x{target_h} -> {dw}x{dh} (fit={fit_mode_now})", flush=True)
                        return (dw, dh), fit_ver_now
                    active_fit_version = fit_ver_now
                elif (dw, dh) != (target_w, target_h):
                    # Hysteresis avoids reopening on brief tilt jitter when auto-adapting portrait <-> landscape
                    now = time.monotonic()
                    if pending_dims != (dw, dh):
                        pending_dims = (dw, dh)
                        pending_since = now
                    elif (now - pending_since) >= 0.8:
                        print(f"[VirtualCam] Auto-adapting output {target_w}x{target_h} -> {dw}x{dh} for {rw}x{rh} input", flush=True)
                        return (dw, dh), fit_ver_now
                else:
                    pending_dims = None

                needs_crop = (fit_mode_now != "fit") and (abs((rw / float(max(1, rh))) - (target_w / float(max(1, target_h)))) > 0.08)
                ai_segmenter.set_tracking_needed(needs_crop)
                cleaned_f = trim_solid_bars(raw_f) if fit_mode_now != "fit" else raw_f
                subj_center = ai_segmenter.get_subject_center()

                f = smart_fit_frame(
                    cleaned_f, target_w, target_h,
                    fit_mode=fit_mode_now,
                    subject_center=subj_center,
                    trim_bars=False
                )
                if ai_segmenter.bg_mode == "color":
                    ai_segmenter.update_raw_frame(f)
                    f = ai_segmenter.apply_background(f)
                else:
                    ai_segmenter.update_raw_frame(cleaned_f)

                last_valid_frame = f
                cam_instance.send(f)
            elif last_valid_frame is not None:
                cam_instance.send(last_valid_frame)
            else:
                time.sleep(0.002)
                continue
            cam_instance.sleep_until_next_frame()

    launched = False
    active_device_name = None
    cur_dims = (out_w, out_h)
    cur_fit_ver = last_fit_version
    candidate_devices = ["DASMO CAMERA", "DASMO CYBER CAPTURE", "Unity Video Capture", None]

    try:
        while True:
            reopen_result = None
            devices_to_try = [active_device_name] if active_device_name is not None else candidate_devices
            opened_this_round = False
            for device_name in devices_to_try:
                try:
                    kwargs = {'width': cur_dims[0], 'height': cur_dims[1], 'fps': TARGET_FPS, 'fmt': pyvirtualcam.PixelFormat.RGB}
                    if device_name:
                        kwargs['device'] = device_name
                    with pyvirtualcam.Camera(**kwargs) as cam:
                        launched = True
                        opened_this_round = True
                        active_device_name = device_name
                        reopen_result = stream_loop(cam, cur_fit_ver)
                    break
                except KeyboardInterrupt:
                    launched = True
                    reopen_result = None
                    opened_this_round = True
                    break
                except Exception as e:
                    print(f"[*] '{device_name}' unavailable ({type(e).__name__}), trying next...", flush=True)
                    continue

            if not opened_this_round or reopen_result is None:
                break
            cur_dims, cur_fit_ver = reopen_result
    except KeyboardInterrupt:
        pass

    ai_segmenter.running = False
    if not launched:
        print("\n[ERROR] No virtual camera backend found.")
        print("[*] Fix: Run 'install_dasmo_camera.bat' as Administrator, or install OBS Studio.")

    grabber.release()
    print("[*] DASMO Virtual Camera closed.")


if __name__ == "__main__":
    run_virtual_camera()
