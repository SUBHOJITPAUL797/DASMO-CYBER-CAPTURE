# ==============================================================================
# DASMO CYBER CAPTURE // REAL-TIME FULL-DUPLEX AUDIO ENGINE
# 1. PC System Audio -> Streamed wirelessly to Phone Speaker (WASAPI Loopback)
# 2. Phone Microphone -> Streamed to Windows Virtual Mic (48kHz PCM via VB-Cable)
# ==============================================================================

import os
import sys
import time
import socket
import threading
import queue
import ctypes
import uuid
import struct
import base64
import urllib.request
import numpy as np

if hasattr(sys.stdout, 'reconfigure'):
    sys.stdout.reconfigure(encoding='utf-8', errors='replace', line_buffering=True)
if hasattr(sys.stderr, 'reconfigure'):
    sys.stderr.reconfigure(encoding='utf-8', errors='replace', line_buffering=True)

HAS_PYAUDIO_WPATCH = False
try:
    import pyaudiowpatch as pyaudio
    HAS_PYAUDIO_WPATCH = True
except ImportError:
    pass

HAS_SOUNDDEVICE = False
try:
    import sounddevice as sd
    HAS_SOUNDDEVICE = True
except ImportError:
    pass

# Single shared PyAudio instance for the process
GLOBAL_PA = pyaudio.PyAudio() if HAS_PYAUDIO_WPATCH else None

RAW_ARG = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
if ":" in RAW_ARG:
    parts = RAW_ARG.split(":")
    PHONE_IP = parts[0].replace("http://", "").replace("https://", "").strip()
    try:
        PORT = int(parts[1].strip())
    except ValueError:
        PORT = 8080
else:
    PHONE_IP = RAW_ARG.replace("http://", "").replace("https://", "").strip()
    PORT = 8080

SAMPLE_RATE = 48000
SPEAKER_CHANNELS = 2  # High-Resolution Industry-Grade Stereo (Left + Right)
MIC_CHANNELS = 1      # Virtual Microphone (Mono)
BLOCK_SIZE = 480      # 10.0ms native WASAPI quantum at 48kHz for ultra-low latency & jitter resilience


def enable_realtime_windows_audio_timing():
    """Requests 1ms Windows multimedia timer resolution so WASAPI & sleep loops don't jitter by 15.6ms."""
    if os.name != 'nt':
        return
    try:
        ctypes.windll.winmm.timeBeginPeriod(1)
    except Exception:
        pass


def boost_current_thread_priority():
    """Elevates current Windows audio thread to Pro Audio / HIGHEST priority."""
    if os.name != 'nt':
        return None
    try:
        h_thread = ctypes.windll.kernel32.GetCurrentThread()
        ctypes.windll.kernel32.SetThreadPriority(h_thread, 2)  # THREAD_PRIORITY_HIGHEST
    except Exception:
        pass
    try:
        task_idx = ctypes.c_uint(0)
        return ctypes.windll.avrt.AvSetMmThreadCharacteristicsW("Pro Audio", ctypes.byref(task_idx))
    except Exception:
        return None


def set_socket_low_latency(sock, tos=0xB8, sndbuf=32768, rcvbuf=65536):
    """Configures TCP_NODELAY and Wi-Fi WMM/DSCP Voice priority for minimal audio packet jitter."""
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except Exception:
        pass
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, sndbuf)
    except Exception:
        pass
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, rcvbuf)
    except Exception:
        pass
    try:
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_TOS, tos)
    except Exception:
        try:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_TOS, 0x10)
        except Exception:
            pass


def compute_endpoint_gain(scalar: float, db_level: float, min_db: float, is_muted: bool) -> float:
    """Converts Windows IAudioEndpointVolume scalar/dB/mute state into perceptual linear amplitude [0.0, 1.0]."""
    if is_muted or scalar <= 0.001:
        return 0.0
    if scalar >= 0.999 or db_level >= -0.05:
        return 1.0
    if db_level > min_db + 0.05 and db_level <= 0.0:
        return max(0.0, min(1.0, 10.0 ** (db_level / 20.0)))
    clamped = max(0.0, min(1.0, float(scalar)))
    return clamped * clamped


def apply_gain_ramp_stereo(pcm_stereo: np.ndarray, prev_gain: float, target_gain: float):
    """Applies smooth click-free per-frame gain ramping to 2-channel PCM (int16 or float32)."""
    target_gain = max(0.0, min(1.0, float(target_gain)))
    prev_gain = max(0.0, min(1.0, float(prev_gain)))
    if len(pcm_stereo) == 0:
        return pcm_stereo, target_gain
    if prev_gain >= 0.9999 and target_gain >= 0.9999:
        return pcm_stereo, 1.0
    if prev_gain <= 0.0005 and target_gain <= 0.0005:
        return np.zeros_like(pcm_stereo), 0.0

    n = pcm_stereo.shape[0]
    is_float = np.issubdtype(pcm_stereo.dtype, np.floating)
    if abs(target_gain - prev_gain) > 1e-4 and n > 1:
        ramp = np.linspace(prev_gain, target_gain, n, dtype=np.float32)[:, None]
        scaled = pcm_stereo.astype(np.float32) * ramp
    else:
        scaled = pcm_stereo.astype(np.float32) * np.float32(target_gain)

    if is_float:
        return np.clip(scaled, -1.0, 1.0).astype(pcm_stereo.dtype), target_gain
    return np.clip(np.rint(scaled), -32768, 32767).astype(np.int16), target_gain


class WindowsEndpointVolumeReader:
    """
    Zero-dependency Windows CoreAudio (IMMDeviceEnumerator + IAudioEndpointVolume) volume & mute tracker.
    Matches the captured loopback render endpoint so taskbar/hardware volume changes mirror onto PC -> Phone audio.
    """
    def __init__(self, loopback_device_name: str = ""):
        self.loopback_device_name = loopback_device_name or ""
        self.endpoint_name = "Default Render Endpoint"
        self._ole32 = None
        self._enum_ptr = None
        self._vol_ptr = None
        self._min_db = -64.0
        self._last_gain = 1.0
        self._last_scalar = 1.0
        self._last_muted = False
        self._guid_cls = None
        self._pkey_cls = None
        self._pv_cls = None
        if os.name == 'nt':
            self._init_com_types()
            self.bind(loopback_device_name)

    def _init_com_types(self):
        from ctypes import wintypes

        class GUID(ctypes.Structure):
            _fields_ = [
                ('Data1', wintypes.DWORD),
                ('Data2', wintypes.WORD),
                ('Data3', wintypes.WORD),
                ('Data4', ctypes.c_ubyte * 8),
            ]

            @classmethod
            def from_str(cls, s):
                u = uuid.UUID(s)
                return cls(u.time_low, u.time_mid, u.time_hi_version, (ctypes.c_ubyte * 8)(*u.bytes[8:]))

        class PROPERTYKEY(ctypes.Structure):
            _fields_ = [('fmtid', GUID), ('pid', wintypes.DWORD)]

        class PROPVARIANT(ctypes.Structure):
            _fields_ = [
                ('vt', wintypes.USHORT),
                ('wReserved1', wintypes.USHORT),
                ('wReserved2', wintypes.USHORT),
                ('wReserved3', wintypes.USHORT),
                ('val', ctypes.c_void_p),
                ('pad', ctypes.c_void_p),
            ]

        self._wintypes = wintypes
        self._guid_cls = GUID
        self._pkey_cls = PROPERTYKEY
        self._pv_cls = PROPVARIANT
        self._clsid_enum = GUID.from_str('{BCDE0395-E52F-467C-8E3D-C4579291692E}')
        self._iid_enum = GUID.from_str('{A95664D2-9614-4F35-A746-DE8DB63617E6}')
        self._iid_vol = GUID.from_str('{5CDF2C82-841E-4546-9722-0CF74078229A}')
        self._pkey_friendly = PROPERTYKEY(GUID.from_str('{a45c254e-df1c-4efd-8020-67d146a850e0}'), 14)
        self._ole32 = ctypes.OleDLL('ole32')
        self._ole32.PropVariantClear.argtypes = [ctypes.c_void_p]

    @staticmethod
    def _vtbl_call(ptr, idx, restype, *argtypes):
        vt = ctypes.cast(ctypes.cast(ptr, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))
        return ctypes.WINFUNCTYPE(restype, ctypes.c_void_p, *argtypes)(vt[idx])

    def _release_ptr(self, ptr):
        if ptr:
            try:
                self._vtbl_call(ptr, 2, self._wintypes.ULONG)(ptr)
            except Exception:
                pass

    def _read_friendly_name(self, dev_ptr) -> str:
        ps_ptr = ctypes.c_void_p()
        try:
            open_ps = self._vtbl_call(dev_ptr, 4, ctypes.HRESULT, self._wintypes.DWORD, ctypes.POINTER(ctypes.c_void_p))
            open_ps(dev_ptr, 0, ctypes.byref(ps_ptr))
            get_val = self._vtbl_call(ps_ptr, 5, ctypes.HRESULT, ctypes.POINTER(self._pkey_cls), ctypes.POINTER(self._pv_cls))
            pv = self._pv_cls()
            get_val(ps_ptr, ctypes.byref(self._pkey_friendly), ctypes.byref(pv))
            try:
                if pv.vt == 31 and pv.val:
                    return ctypes.wstring_at(pv.val)
            finally:
                self._ole32.PropVariantClear(ctypes.byref(pv))
        except Exception:
            pass
        finally:
            self._release_ptr(ps_ptr.value)
        return ""

    def bind(self, loopback_device_name: str = ""):
        if os.name != 'nt' or not self._ole32:
            return
        self.close()
        self.loopback_device_name = loopback_device_name or self.loopback_device_name
        target = self.loopback_device_name.replace('[Loopback]', '').strip().lower()

        col_ptr = ctypes.c_void_p()
        selected_dev = None
        selected_name = ""
        try:
            try:
                ctypes.windll.ole32.CoInitialize(None)
            except Exception:
                pass

            enum_ptr = ctypes.c_void_p()
            self._ole32.CoCreateInstance(
                ctypes.byref(self._clsid_enum),
                None,
                23,
                ctypes.byref(self._iid_enum),
                ctypes.byref(enum_ptr),
            )
            self._enum_ptr = enum_ptr.value

            # Match active eRender endpoint matching loopback_dev name before falling back to system default
            if target:
                enum_devs = self._vtbl_call(self._enum_ptr, 3, ctypes.HRESULT, ctypes.c_int, self._wintypes.DWORD, ctypes.POINTER(ctypes.c_void_p))
                enum_devs(self._enum_ptr, 0, 1, ctypes.byref(col_ptr))
                cnt = self._wintypes.UINT()
                self._vtbl_call(col_ptr.value, 3, ctypes.HRESULT, ctypes.POINTER(self._wintypes.UINT))(col_ptr.value, ctypes.byref(cnt))
                item_fn = self._vtbl_call(col_ptr.value, 4, ctypes.HRESULT, self._wintypes.UINT, ctypes.POINTER(ctypes.c_void_p))
                partial_match = None
                partial_name = ""
                for i in range(cnt.value):
                    cand = ctypes.c_void_p()
                    item_fn(col_ptr.value, i, ctypes.byref(cand))
                    fname = self._read_friendly_name(cand.value)
                    fname_l = fname.strip().lower()
                    if fname_l and fname_l == target:
                        selected_dev = cand.value
                        selected_name = fname
                        if partial_match:
                            self._release_ptr(partial_match)
                            partial_match = None
                        break
                    elif fname_l and (fname_l in target or target in fname_l) and partial_match is None:
                        partial_match = cand.value
                        partial_name = fname
                    else:
                        self._release_ptr(cand.value)
                if selected_dev is None and partial_match is not None:
                    selected_dev = partial_match
                    selected_name = partial_name

            if selected_dev is None:
                def_ptr = ctypes.c_void_p()
                self._vtbl_call(self._enum_ptr, 4, ctypes.HRESULT, ctypes.c_int, ctypes.c_int, ctypes.POINTER(ctypes.c_void_p))(
                    self._enum_ptr, 0, 1, ctypes.byref(def_ptr)
                )
                selected_dev = def_ptr.value
                selected_name = self._read_friendly_name(selected_dev) or "Default Render Endpoint"

            vol_ptr = ctypes.c_void_p()
            activate = self._vtbl_call(
                selected_dev, 3, ctypes.HRESULT, ctypes.POINTER(self._guid_cls), self._wintypes.DWORD, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)
            )
            activate(selected_dev, ctypes.byref(self._iid_vol), 23, None, ctypes.byref(vol_ptr))
            self._vol_ptr = vol_ptr.value
            self.endpoint_name = selected_name or "Default Render Endpoint"

            mn = ctypes.c_float(-64.0)
            mx = ctypes.c_float(0.0)
            inc = ctypes.c_float(0.1)
            self._vtbl_call(
                self._vol_ptr, 20, ctypes.HRESULT,
                ctypes.POINTER(ctypes.c_float), ctypes.POINTER(ctypes.c_float), ctypes.POINTER(ctypes.c_float)
            )(self._vol_ptr, ctypes.byref(mn), ctypes.byref(mx), ctypes.byref(inc))
            self._min_db = float(mn.value)
        except Exception:
            self.close()
        finally:
            self._release_ptr(selected_dev)
            self._release_ptr(col_ptr.value)

    def read_volume(self):
        """Returns (gain, scalar, is_muted)."""
        if os.name != 'nt':
            return self._last_gain, self._last_scalar, self._last_muted
        if not self._vol_ptr:
            self.bind(self.loopback_device_name)
            if not self._vol_ptr:
                return self._last_gain, self._last_scalar, self._last_muted

        for attempt in range(2):
            try:
                sc = ctypes.c_float()
                db = ctypes.c_float()
                mu = self._wintypes.BOOL()
                self._vtbl_call(self._vol_ptr, 9, ctypes.HRESULT, ctypes.POINTER(ctypes.c_float))(self._vol_ptr, ctypes.byref(sc))
                self._vtbl_call(self._vol_ptr, 8, ctypes.HRESULT, ctypes.POINTER(ctypes.c_float))(self._vol_ptr, ctypes.byref(db))
                self._vtbl_call(self._vol_ptr, 15, ctypes.HRESULT, ctypes.POINTER(self._wintypes.BOOL))(self._vol_ptr, ctypes.byref(mu))
                scalar = float(sc.value)
                muted = bool(mu.value)
                gain = compute_endpoint_gain(scalar, float(db.value), self._min_db, muted)
                self._last_gain = gain
                self._last_scalar = scalar
                self._last_muted = muted
                return gain, scalar, muted
            except Exception:
                if attempt == 0:
                    self.bind(self.loopback_device_name)
                else:
                    return self._last_gain, self._last_scalar, self._last_muted
        return self._last_gain, self._last_scalar, self._last_muted

    def close(self):
        self._release_ptr(self._vol_ptr)
        self._vol_ptr = None
        self._release_ptr(self._enum_ptr)
        self._enum_ptr = None


class StatefulResampler:
    """
    Phase-continuous multi-channel Int16 resampler.
    Maintains the last input frame & fractional cursor across chunks so sample-rate
    conversion (e.g. 48000Hz <-> 44100Hz) never produces chunk-boundary clicks or phase jumps.
    """
    def __init__(self, in_rate: int, out_rate: int, channels: int = 1):
        self.in_rate = int(in_rate) if in_rate > 0 else SAMPLE_RATE
        self.out_rate = int(out_rate) if out_rate > 0 else SAMPLE_RATE
        self.channels = max(1, int(channels))
        self.ratio = self.in_rate / float(self.out_rate)
        self.last_frame = None
        self.frac_pos = 0.0

    def reset(self):
        self.last_frame = None
        self.frac_pos = 0.0

    def process(self, frames: np.ndarray) -> np.ndarray:
        """frames: np.ndarray of shape (N, channels) or (N,), dtype int16 or numeric."""
        if frames is None or len(frames) == 0:
            return np.zeros((0, self.channels), dtype=np.int16)

        arr = np.asarray(frames, dtype=np.float32)
        if arr.ndim == 1:
            arr = arr.reshape(-1, 1)
        if arr.shape[1] != self.channels:
            if arr.shape[1] == 1 and self.channels > 1:
                arr = np.repeat(arr, self.channels, axis=1)
            elif arr.shape[1] > self.channels:
                arr = arr[:, :self.channels]
            else:
                pad = np.zeros((arr.shape[0], self.channels - arr.shape[1]), dtype=np.float32)
                arr = np.hstack((arr, pad))

        if self.in_rate == self.out_rate:
            self.last_frame = arr[-1:].copy()
            self.frac_pos = 0.0
            return np.clip(np.rint(arr), -32768, 32767).astype(np.int16)

        if self.last_frame is not None:
            buf = np.vstack((self.last_frame, arr))
        else:
            buf = arr

        max_pos = len(buf) - 1.0
        if max_pos <= 0.0 or self.frac_pos >= max_pos:
            self.last_frame = buf[-1:].copy()
            self.frac_pos = max(0.0, self.frac_pos - max(0.0, max_pos))
            return np.zeros((0, self.channels), dtype=np.int16)

        count = int(np.floor((max_pos - 1e-12 - self.frac_pos) / self.ratio)) + 1
        positions = self.frac_pos + np.arange(count, dtype=np.float64) * self.ratio
        idx0 = np.floor(positions).astype(np.int64)
        idx1 = idx0 + 1
        frac = (positions - idx0).astype(np.float32)[:, None]

        out = buf[idx0] * (1.0 - frac) + buf[idx1] * frac

        self.frac_pos = float(self.frac_pos + count * self.ratio - max_pos)
        self.last_frame = buf[-1:].copy()
        return np.clip(np.rint(out), -32768, 32767).astype(np.int16)


class AdaptiveAudioRingBuffer:
    """
    Smooth real-time jitter buffer & soft-PLC (Packet Loss Concealment) for WASAPI audio playback.
    Eliminates Wi-Fi voice breakage, clicks, pitch warble, and unbounded latency drift.
    """
    def __init__(self, sample_rate: int = 48000, channels: int = 2, prebuffer_ms: float = 45.0, max_cushion_ms: float = 180.0):
        self.sample_rate = max(8000, int(sample_rate))
        self.channels = max(1, int(channels))
        self.capacity = max(self.sample_rate, 8192)
        self.buffer = np.zeros((self.capacity, self.channels), dtype=np.float32)
        self.read_idx = 0
        self.write_idx = 0
        self.available = 0
        self.lock = threading.Lock()

        self.start_prebuffer_frames = max(256, int(round(self.sample_rate * prebuffer_ms / 1000.0)))
        self.target_frames = max(self.start_prebuffer_frames, int(round(self.sample_rate * max(prebuffer_ms, 45.0) / 1000.0))) if prebuffer_ms >= 40.0 else self.start_prebuffer_frames
        default_hw = max(0.078, (max_cushion_ms / 1000.0) * 0.72)
        self.high_watermark_frames = max(self.start_prebuffer_frames + 512, int(round(self.sample_rate * default_hw)))
        self.max_cushion_frames = max(self.high_watermark_frames + 512, int(round(self.sample_rate * max_cushion_ms / 1000.0)))

        self.buffering = True
        self.need_fade_in = True
        self.empty_runs = 0
        self.last_out_frame = np.zeros((self.channels,), dtype=np.float32)
        self.underrun_count = 0
        self.trim_count = 0

    def reset(self):
        with self.lock:
            self.read_idx = 0
            self.write_idx = 0
            self.available = 0
            self.buffering = True
            self.need_fade_in = True
            self.empty_runs = 0
            self.last_out_frame.fill(0.0)

    def push(self, frames_int16: np.ndarray):
        if frames_int16 is None or len(frames_int16) == 0:
            return
        arr = np.asarray(frames_int16, dtype=np.float32)
        if arr.ndim == 1:
            arr = arr.reshape(-1, 1)
        if arr.shape[1] != self.channels:
            if arr.shape[1] == 1:
                arr = np.repeat(arr, self.channels, axis=1)
            else:
                arr = arr[:, :self.channels]

        n = len(arr)
        with self.lock:
            if n >= self.capacity:
                arr = arr[-self.capacity:]
                n = self.capacity
                self.read_idx = 0
                self.write_idx = 0
                self.available = 0

            overflow = self.available + n - self.capacity
            if overflow > 0:
                self.read_idx = (self.read_idx + overflow) % self.capacity
                self.available -= overflow
                self.need_fade_in = True

            first = min(n, self.capacity - self.write_idx)
            self.buffer[self.write_idx:self.write_idx + first] = arr[:first]
            rem = n - first
            if rem > 0:
                self.buffer[0:rem] = arr[first:]
            self.write_idx = (self.write_idx + n) % self.capacity
            self.available += n

    def _consume_linear(self, count: int) -> np.ndarray:
        first = min(count, self.capacity - self.read_idx)
        if first == count:
            out = self.buffer[self.read_idx:self.read_idx + first].copy()
        else:
            rem = count - first
            out = np.vstack((self.buffer[self.read_idx:], self.buffer[0:rem]))
        self.read_idx = (self.read_idx + count) % self.capacity
        self.available -= count
        return out

    def read_int16(self, needed_frames: int) -> np.ndarray:
        out = np.zeros((needed_frames, self.channels), dtype=np.float32)
        with self.lock:
            if self.buffering:
                if self.available < self.start_prebuffer_frames:
                    return out.astype(np.int16)
                self.buffering = False
                self.need_fade_in = True
                self.empty_runs = 0

            if self.available > self.max_cushion_frames:
                # Severe Wi-Fi burst accumulated: jump cleanly to target latency and crossfade seam
                drop = self.available - self.target_frames
                self.read_idx = (self.read_idx + drop) % self.capacity
                self.available -= drop
                self.need_fade_in = True
                self.trim_count += 1

            if self.available >= needed_frames:
                self.empty_runs = 0
                # Phase-continuous micro-nudge (~0.2-1% drift pull) anchored to last_out_frame so seams never buzz
                if self.available > self.high_watermark_frames:
                    extra = max(1, min(max(2, needed_frames // 64), self.available - needed_frames))
                    src_len = needed_frames + extra
                    src = self._consume_linear(src_len)
                    buf = np.vstack((self.last_out_frame[None, :], src))
                    positions = np.linspace(0.0, float(src_len), needed_frames + 1, dtype=np.float64)[1:]
                    idx0 = np.floor(positions).astype(np.int64)
                    idx1 = np.minimum(idx0 + 1, src_len)
                    frac = (positions - idx0).astype(np.float32)[:, None]
                    out = buf[idx0] * (1.0 - frac) + buf[idx1] * frac
                    self.trim_count += 1
                else:
                    out = self._consume_linear(needed_frames)

                if self.need_fade_in and needed_frames > 0:
                    ramp_len = min(96, needed_frames)
                    alpha = np.linspace(0.0, 1.0, ramp_len, endpoint=True, dtype=np.float32)[:, None]
                    out[:ramp_len] = self.last_out_frame[None, :] * (1.0 - alpha) + out[:ramp_len] * alpha
                    self.need_fade_in = False

                self.last_out_frame = out[-1].copy()
            elif self.available > 0:
                n = self.available
                part = self._consume_linear(n)
                if self.need_fade_in:
                    ramp_len = min(64, n)
                    alpha = np.linspace(0.0, 1.0, ramp_len, endpoint=True, dtype=np.float32)[:, None]
                    part[:ramp_len] = self.last_out_frame[None, :] * (1.0 - alpha) + part[:ramp_len] * alpha
                    self.need_fade_in = False
                out[:n] = part
                # Soft-PLC exponential decay tail across remainder instead of harsh cliff-to-zero click
                tail_len = needed_frames - n
                tail_start = part[-1]
                decay = np.power(0.92, np.arange(1, tail_len + 1, dtype=np.float32))[:, None]
                out[n:] = tail_start[None, :] * decay
                self.last_out_frame = out[-1].copy()
                self.need_fade_in = True
                self.empty_runs += 1
                self.underrun_count += 1
            else:
                decay = np.power(0.90, np.arange(1, needed_frames + 1, dtype=np.float32))[:, None]
                out = self.last_out_frame[None, :] * decay
                self.last_out_frame = out[-1].copy()
                self.need_fade_in = True
                self.empty_runs += 1
                self.underrun_count += 1
                if self.empty_runs >= 5:
                    self.buffering = True

        return np.clip(np.rint(out), -32768, 32767).astype(np.int16)


if HAS_PYAUDIO_WPATCH or HAS_SOUNDDEVICE:
    WS_MIC_URL = f"ws://{PHONE_IP}:{PORT}/ws/mic"
    WS_SPEAKER_URL = f"ws://{PHONE_IP}:{PORT}/ws/speaker"
    AUDIO_FEED_URL = f"http://{PHONE_IP}:{PORT}/audio_feed"


def ws_handshake(sock, endpoint, host, port):
    key = base64.b64encode(os.urandom(16)).decode()
    req = (
        f"GET {endpoint} HTTP/1.1\r\n"
        f"Host: {host}:{port}\r\n"
        f"Upgrade: websocket\r\n"
        f"Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        f"Sec-WebSocket-Version: 13\r\n\r\n"
    )
    sock.sendall(req.encode('utf-8'))
    resp = b""
    while b"\r\n\r\n" not in resp:
        chunk = sock.recv(4096)
        if not chunk:
            raise ConnectionError("WS handshake: socket closed")
        resp += chunk
    if b"101 Switching Protocols" not in resp:
        raise ConnectionError(f"WS handshake failed: {resp[:200]}")


def send_ws_binary(sock, data):
    length = len(data)
    mask = os.urandom(4)
    if length < 126:
        header = bytearray([0x82, 0x80 | length])
    elif length <= 65535:
        header = bytearray([0x82, 0x80 | 126]) + struct.pack("!H", length)
    else:
        header = bytearray([0x82, 0x80 | 127]) + struct.pack("!Q", length)
    header.extend(mask)
    mask_bytes = (mask * ((length // 4) + 1))[:length]
    masked = np.bitwise_xor(np.frombuffer(data, dtype=np.uint8), np.frombuffer(mask_bytes, dtype=np.uint8)).tobytes()
    sock.sendall(header + masked)


def recv_exact(sock, n):
    buf = bytearray(n)
    view = memoryview(buf)
    pos = 0
    while pos < n:
        chunk_len = sock.recv_into(view[pos:])
        if not chunk_len:
            raise ConnectionError("Socket closed mid-frame")
        pos += chunk_len
    return bytes(buf)


def recv_ws_binary(sock):
    header = recv_exact(sock, 2)
    opcode = header[0] & 0x0F
    masked = (header[1] & 0x80) != 0
    payload_len = header[1] & 0x7F
    if payload_len == 126:
        payload_len = struct.unpack("!H", recv_exact(sock, 2))[0]
    elif payload_len == 127:
        payload_len = struct.unpack("!Q", recv_exact(sock, 8))[0]
    mask_key = recv_exact(sock, 4) if masked else None
    payload = recv_exact(sock, payload_len)
    if masked and mask_key and payload:
        mask_bytes = (mask_key * ((len(payload) // 4) + 1))[:len(payload)]
        payload = np.bitwise_xor(np.frombuffer(payload, dtype=np.uint8), np.frombuffer(mask_bytes, dtype=np.uint8)).tobytes()
    if opcode == 8:
        raise ConnectionError("Server sent WS close")
    return payload if opcode == 2 else None


# --- 1. PC Audio -> Phone Speaker (WASAPI System Loopback) ---
class PcToPhoneSpeakerTransmitter:
    def __init__(self, ip, port):
        self.ip = ip
        self.port = port
        self.audio_queue = queue.Queue(maxsize=30)  # Generous low-latency buffer (~600ms ceiling)
        self.running = True
        self.current_device_name = "Detecting..."
        self._pc_volume_gain = 1.0
        
        # Start dedicated network sender thread
        self.sender_thread = threading.Thread(target=self._network_sender_loop, daemon=True)
        self.sender_thread.start()
        
        # Start WASAPI capture thread
        self.capture_thread = threading.Thread(target=self._capture_loop, daemon=True)
        self.capture_thread.start()

    def _network_sender_loop(self):
        """Dedicated thread to send queued PCM chunks to phone with zero latency and smooth continuity."""
        avrt_handle = boost_current_thread_priority()
        last_err_log = 0.0
        while self.running:
            sock = None
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                set_socket_low_latency(sock, tos=0xB8, sndbuf=32768, rcvbuf=32768)
                sock.settimeout(5)
                sock.connect((self.ip, self.port))
                sock.settimeout(None)

                is_ws = True
                try:
                    ws_handshake(sock, "/ws/speaker?channels=2", self.ip, self.port)
                    print(f"[+] Connected to Phone Speaker via WebSocket (ws://{self.ip}:{self.port}/ws/speaker?channels=2) [48kHz STEREO]", flush=True)
                    last_err_log = 0.0
                except Exception:
                    is_ws = False
                    http_header = (
                        f"POST /speaker_feed?channels=2 HTTP/1.1\r\n"
                        f"Host: {self.ip}:{self.port}\r\n"
                        f"Content-Type: audio/x-raw; rate={SAMPLE_RATE}; channels={SPEAKER_CHANNELS}; format=s16le\r\n"
                        f"Connection: keep-alive\r\n\r\n"
                    ).encode('utf-8')
                    sock.sendall(http_header)
                    print(f"[+] Connected to Phone Speaker via HTTP fallback ({self.ip}:{self.port}/speaker_feed)", flush=True)
                    last_err_log = 0.0

                while self.running:
                    try:
                        chunk = self.audio_queue.get(timeout=0.2)
                    except queue.Empty:
                        continue

                    # Trim only if queue backed up > 16 chunks (~160ms) so normal Wi-Fi bursts never stutter
                    if self.audio_queue.qsize() > 16:
                        while self.audio_queue.qsize() > 6:
                            try:
                                self.audio_queue.get_nowait()
                            except Exception:
                                break

                    if is_ws:
                        send_ws_binary(sock, chunk)
                    else:
                        sock.sendall(chunk)

            except Exception as e:
                if self.running:
                    now = time.time()
                    if now - last_err_log >= 25.0:
                        last_err_log = now
                        print(f"[*] Speaker relay notice: {e}", flush=True)
                    time.sleep(1.2)
            finally:
                if sock:
                    try:
                        sock.close()
                    except Exception:
                        pass

    def _capture_loop(self):
        """Captures system audio using WASAPI loopback, tracking active Windows default output."""
        try:
            ctypes.windll.ole32.CoInitialize(None)
        except Exception:
            pass

        while self.running:
            try:
                if HAS_PYAUDIO_WPATCH and GLOBAL_PA:
                    self._run_pyaudiowpatch_loop()
                elif HAS_SOUNDDEVICE:
                    self._run_sounddevice_loop()
            except Exception as e:
                if self.running:
                    print(f"[*] Loopback capture notice: {e}", flush=True)
                    time.sleep(2.0)

    def _run_pyaudiowpatch_loop(self):
        p = GLOBAL_PA
        loopback_dev = None

        def is_virtual_or_mic_device(name):
            name_l = name.lower()
            return any(k in name_l for k in ['cable', 'virtual', 'vb-audio', 'dasmo', '{769552b1', '{b1d118cd', 'line in', 'stereo mix'])

        # 1. First check default WASAPI loopback, but ensure it is NOT a virtual cable / mic bridge
        try:
            cur_def = p.get_default_wasapi_loopback()
            if cur_def and not is_virtual_or_mic_device(cur_def['name']):
                loopback_dev = cur_def
        except Exception:
            pass

        # 2. If default was a virtual device (or None), search for physical speakers / headphones loopback
        if not loopback_dev:
            for i in range(p.get_device_count()):
                try:
                    dev = p.get_device_info_by_index(i)
                    if dev.get('isLoopbackDevice') and not is_virtual_or_mic_device(dev['name']):
                        loopback_dev = dev
                        break
                except Exception:
                    pass

        if not loopback_dev:
            print("[!] No physical WASAPI loopback device found. Waiting...", flush=True)
            time.sleep(3.0)
            return

        dev_channels = int(loopback_dev['maxInputChannels'])
        dev_rate = int(loopback_dev['defaultSampleRate'])
        self.current_device_name = loopback_dev['name']
        print(f"[+] Capturing PC system audio from: '{self.current_device_name}' ({dev_rate}Hz, {dev_channels}ch -> 48kHz Stereo)", flush=True)

        loopback_resampler = StatefulResampler(dev_rate, SAMPLE_RATE, channels=2) if dev_rate != SAMPLE_RATE else None
        vol_reader = WindowsEndpointVolumeReader(self.current_device_name)
        cur_gain, cur_scalar, cur_muted = vol_reader.read_volume()
        self._pc_volume_gain = cur_gain
        applied_gain = cur_gain
        last_logged_pct = -1
        last_logged_mute = cur_muted
        print(
            f"[SPEAKER VOLUME SYNC] Tracking Windows endpoint '{vol_reader.endpoint_name}' @ {round(cur_scalar * 100)}% (muted={cur_muted}, gain={cur_gain:.3f})",
            flush=True
        )
        last_rms_log = 0.0
        pcm_packet_buf = bytearray()
        target_packet_bytes = BLOCK_SIZE * 4  # 1920 bytes = exact 10ms @ 48kHz stereo

        def callback(in_data, frame_count, time_info, status):
            nonlocal last_rms_log, applied_gain
            if not self.running or not in_data:
                return (None, pyaudio.paContinue)

            try:
                # Capture in pristine 16-bit 2-channel Stereo
                if dev_channels == 2:
                    pcm_stereo = np.frombuffer(in_data, dtype=np.int16).reshape(-1, 2)
                elif dev_channels == 1:
                    pcm_mono = np.frombuffer(in_data, dtype=np.int16)
                    pcm_stereo = np.column_stack((pcm_mono, pcm_mono))
                else:
                    # Multi-channel (5.1 / 7.1) -> downmix to stereo
                    pcm_all = np.frombuffer(in_data, dtype=np.int16).reshape(-1, dev_channels)
                    fl = pcm_all[:, 0].astype(np.float32)
                    fr = pcm_all[:, 1].astype(np.float32)
                    c = pcm_all[:, 2].astype(np.float32) if dev_channels > 2 else 0.0
                    left = np.clip(fl + 0.707 * c, -32768, 32767).astype(np.int16)
                    right = np.clip(fr + 0.707 * c, -32768, 32767).astype(np.int16)
                    pcm_stereo = np.column_stack((left, right))

                # Phase-continuous studio resampling if hardware sample rate != 48000Hz (e.g. 44100Hz or 96000Hz)
                if loopback_resampler is not None and len(pcm_stereo) > 0:
                    pcm_stereo = loopback_resampler.process(pcm_stereo)
                    if len(pcm_stereo) == 0:
                        return (None, pyaudio.paContinue)

                # Mirror Windows Master Volume / Mute onto loopback PCM with smooth ramp (zero clicks)
                pcm_stereo, applied_gain = apply_gain_ramp_stereo(pcm_stereo, applied_gain, self._pc_volume_gain)

                # Periodic volume logging so user knows audio is actively captured
                now = time.time()
                if now - last_rms_log > 3.0:
                    last_rms_log = now
                    max_amp = int(np.max(np.abs(pcm_stereo))) if len(pcm_stereo) > 0 else 0
                    if max_amp > 150:
                        print(f"[SPEAKER STREAMING] Audio active: Peak = {max_amp} / 32767 -> Playing on Phone (Stereo 48kHz)", flush=True)

                pcm_packet_buf.extend(pcm_stereo.tobytes())
                while len(pcm_packet_buf) >= target_packet_bytes:
                    pkt = bytes(pcm_packet_buf[:target_packet_bytes])
                    del pcm_packet_buf[:target_packet_bytes]
                    while self.audio_queue.qsize() >= 18:
                        try:
                            self.audio_queue.get_nowait()
                        except Exception:
                            break
                    try:
                        self.audio_queue.put_nowait(pkt)
                    except Exception:
                        pass
            except Exception:
                pass

            return (None, pyaudio.paContinue)

        frames_per_cb = max(256, int(round(BLOCK_SIZE * dev_rate / SAMPLE_RATE)))
        stream = p.open(
            format=pyaudio.paInt16,
            channels=dev_channels,
            rate=dev_rate,
            input=True,
            input_device_index=loopback_dev['index'],
            frames_per_buffer=frames_per_cb,
            stream_callback=callback
        )
        print("[SUCCESS] PC Audio is now streaming to your Mobile Phone Speaker!", flush=True)
        stream.start_stream()

        try:
            poll_tick = 0
            last_logged_pct = round(cur_scalar * 100)
            while self.running and stream.is_active():
                time.sleep(0.05)
                gain, scalar, muted = vol_reader.read_volume()
                self._pc_volume_gain = gain
                pct = round(scalar * 100)
                if muted != last_logged_mute or abs(pct - last_logged_pct) >= 5:
                    last_logged_pct = pct
                    last_logged_mute = muted
                    print(f"[SPEAKER VOLUME SYNC] Windows Volume: {pct}% (muted={muted}, gain={gain:.3f})", flush=True)

                poll_tick += 1
                if poll_tick >= 20:
                    poll_tick = 0
                    # Seamlessly re-attach if user switches Windows default output device
                    try:
                        cur_def = p.get_default_wasapi_loopback()
                        if cur_def and cur_def['index'] != loopback_dev['index']:
                            print(f"[*] Windows Sound Output changed to: '{cur_def['name']}'. Re-attaching capture...", flush=True)
                            break
                    except Exception:
                        pass
        finally:
            vol_reader.close()
            try:
                stream.stop_stream()
                stream.close()
            except Exception:
                pass

    def _run_sounddevice_loop(self):
        loopback_dev = None
        for i, dev in enumerate(sd.query_devices()):
            name = dev['name'].lower()
            if dev['max_input_channels'] > 0 and 'loopback' in name and not any(k in name for k in ['cable', 'virtual', 'vb-audio', 'dasmo', '{769552b1', '{b1d118cd', 'line in', 'stereo mix']):
                loopback_dev = i
                self.current_device_name = dev['name']
                break

        vol_reader = WindowsEndpointVolumeReader(self.current_device_name)
        cur_gain, _, _ = vol_reader.read_volume()
        self._pc_volume_gain = cur_gain
        applied_gain = cur_gain

        def audio_callback(indata, frames, time_info, status):
            nonlocal applied_gain
            if not self.running:
                return
            if indata.shape[1] >= 2:
                stereo_float = indata[:, :2]
            else:
                stereo_float = np.column_stack((indata[:, 0], indata[:, 0]))
            stereo_float, applied_gain = apply_gain_ramp_stereo(stereo_float, applied_gain, self._pc_volume_gain)
            pcm_stereo = (np.clip(stereo_float, -1.0, 1.0) * 32767).astype(np.int16)
            pcm_bytes = pcm_stereo.tobytes()
            while self.audio_queue.qsize() >= 25:
                try:
                    self.audio_queue.get_nowait()
                except Exception:
                    break
            try:
                self.audio_queue.put_nowait(pcm_bytes)
            except Exception:
                pass

        stream_kwargs = {
            'samplerate': SAMPLE_RATE,
            'channels': 2,
            'dtype': 'float32',
            'blocksize': BLOCK_SIZE,
            'callback': audio_callback
        }
        if loopback_dev is not None:
            stream_kwargs['device'] = loopback_dev

        try:
            with sd.InputStream(**stream_kwargs):
                print("[SUCCESS] PC Audio is streaming to Mobile Phone Speaker (sounddevice)!", flush=True)
                while self.running:
                    time.sleep(0.05)
                    gain, _, _ = vol_reader.read_volume()
                    self._pc_volume_gain = gain
        finally:
            vol_reader.close()


# --- 2. Phone Microphone -> PC (Receiver & Virtual Cable Injector) ---
class PhoneMicToPcReceiver:
    def __init__(self, ip, port):
        self.ip = ip
        self.port = port
        self.running = True
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def _run(self):
        try:
            ctypes.windll.ole32.CoInitialize(None)
        except Exception:
            pass

        last_err_log = 0.0
        while self.running:
            try:
                self._stream_mic()
                last_err_log = 0.0
            except Exception as e:
                now = time.time()
                if now - last_err_log >= 25.0:
                    last_err_log = now
                    print(f"[*] Phone mic reconnection notice: {e} - auto-reconnecting...", flush=True)
            time.sleep(0.8)

    def _candidate_virtual_cable_indices(self):
        """Returns ordered list of candidate output device indices for VB-Cable / DASMO Cyber Audio Link."""
        virtual_keywords = ['cable input', 'dasmo cyber audio link', 'vb-audio', 'cable', 'dasmo', '{769552b1']
        physical_keywords = ['realtek', 'headphone', 'earphone', 'intel(r) display', 'nvidia']
        candidates = []

        if HAS_PYAUDIO_WPATCH and GLOBAL_PA:
            p = GLOBAL_PA
            ranked = []
            for i in range(p.get_device_count()):
                try:
                    d = p.get_device_info_by_index(i)
                    if d.get('maxOutputChannels', 0) > 0:
                        name_l = d['name'].lower()
                        if any(k in name_l for k in virtual_keywords) and not any(ph in name_l for ph in physical_keywords):
                            host_api = p.get_host_api_info_by_index(d['hostApi'])['name'].lower()
                            prio = 0 if 'wasapi' in host_api else (1 if 'directsound' in host_api else (2 if 'wdm' in host_api else 3))
                            ranked.append((prio, d['index']))
                except Exception:
                    pass
            ranked.sort(key=lambda x: x[0])
            candidates = [idx for _, idx in ranked]
        elif HAS_SOUNDDEVICE:
            for i, dev in enumerate(sd.query_devices()):
                if dev['max_output_channels'] > 0:
                    name_l = dev['name'].lower()
                    if any(k in name_l for k in virtual_keywords) and not any(ph in name_l for ph in physical_keywords):
                        candidates.append(i)
        return candidates

    def _find_virtual_cable_index(self):
        candidates = self._candidate_virtual_cable_indices()
        return candidates[0] if candidates else None

    def _open_virtual_mic_stream(self, stream_callback=None):
        """
        Opens the virtual microphone bridge matching Windows MixFormat (handles 2ch Stereo & 44.1/48kHz!).
        Prefers callback-driven WASAPI I/O for glitch-free playback when stream_callback is supplied.
        """
        if not (HAS_PYAUDIO_WPATCH and GLOBAL_PA):
            return None, 1, SAMPLE_RATE, False

        p = GLOBAL_PA
        for dev_idx in self._candidate_virtual_cable_indices():
            try:
                d = p.get_device_info_by_index(dev_idx)
                max_ch = max(1, int(d.get('maxOutputChannels', 2)))
                def_rate = int(round(d.get('defaultSampleRate', SAMPLE_RATE))) or SAMPLE_RATE
                pref_ch = 2 if max_ch >= 2 else 1

                attempts = [
                    (pref_ch, def_rate),
                    (pref_ch, SAMPLE_RATE),
                    (1, SAMPLE_RATE),
                    (1, def_rate),
                    (max_ch, def_rate),
                ]
                tried = set()
                for ch, rate in attempts:
                    if ch < 1 or ch > max_ch or (ch, rate) in tried:
                        continue
                    tried.add((ch, rate))
                    frames = max(240, int(round(BLOCK_SIZE * rate / SAMPLE_RATE)))
                    if stream_callback is not None:
                        try:
                            stream = p.open(
                                format=pyaudio.paInt16,
                                channels=ch,
                                rate=rate,
                                output=True,
                                frames_per_buffer=frames,
                                output_device_index=dev_idx,
                                stream_callback=stream_callback
                            )
                            host_api = p.get_host_api_info_by_index(d['hostApi'])['name']
                            print(f"[+] Connected Phone Mic -> '{d['name']}' [{host_api} Callback] ({rate}Hz, {ch}ch, {frames}f)", flush=True)
                            print(f"[DASMO_MIC_STATUS] ACTIVE {d['name']}", flush=True)
                            return stream, ch, rate, True
                        except Exception:
                            pass
                    try:
                        stream = p.open(
                            format=pyaudio.paInt16,
                            channels=ch,
                            rate=rate,
                            output=True,
                            frames_per_buffer=frames,
                            output_device_index=dev_idx
                        )
                        host_api = p.get_host_api_info_by_index(d['hostApi'])['name']
                        print(f"[+] Connected Phone Mic -> '{d['name']}' [{host_api}] ({rate}Hz, {ch}ch, {frames}f)", flush=True)
                        print(f"[DASMO_MIC_STATUS] ACTIVE {d['name']}", flush=True)
                        return stream, ch, rate, False
                    except Exception:
                        continue
            except Exception:
                continue
        return None, 1, SAMPLE_RATE, False

    def _create_mic_converter(self, target_ch, target_rate):
        return StatefulResampler(SAMPLE_RATE, target_rate, target_ch)

    def _stream_mic(self):
        boost_current_thread_priority()
        cable_dev_index = self._find_virtual_cable_index()
        if cable_dev_index is not None:
            if HAS_PYAUDIO_WPATCH and GLOBAL_PA:
                dev_info = GLOBAL_PA.get_device_info_by_index(cable_dev_index)
                print(f"[+] Found DASMO Virtual Audio Target: '{dev_info['name']}' (Index {cable_dev_index})", flush=True)
            elif HAS_SOUNDDEVICE:
                print(f"[+] Found DASMO Virtual Audio Target Index: {cable_dev_index}", flush=True)
        else:
            print("[!] DASMO Virtual Microphone is not installed in Windows yet.", flush=True)
            print("[DASMO_MIC_STATUS] MISSING_DRIVER", flush=True)
            print("[*] Open Desktop App -> Drivers -> Click '1-Click Setup Mic' so Win+H & apps see your phone mic.", flush=True)

        # 1. Try WebSocket microphone stream first (dedicated /ws/mic channel)
        sock = None
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            set_socket_low_latency(sock, tos=0xB8, sndbuf=16384, rcvbuf=32768)
            sock.settimeout(4)
            sock.connect((self.ip, self.port))
            sock.settimeout(None)
            self._play_ws_mic(sock, cable_dev_index)
            return
        except Exception:
            if sock:
                try: sock.close()
                except Exception: pass

        # 2. Fallback to HTTP audio_feed stream
        req = urllib.request.Request(AUDIO_FEED_URL)
        req.add_header("User-Agent", "DASMO-CYBER-CAPTURE-Desktop")

        with urllib.request.urlopen(req, timeout=6) as resp:
            print("[SUCCESS] Phone Microphone stream is live via HTTP -> feeding into DASMO MIC.", flush=True)
            if HAS_PYAUDIO_WPATCH and GLOBAL_PA:
                self._play_with_pyaudiowpatch(resp, cable_dev_index)
            elif HAS_SOUNDDEVICE:
                self._play_with_sounddevice(resp)

    def _play_ws_mic(self, sock, dev_index):
        p = GLOBAL_PA if HAS_PYAUDIO_WPATCH else None
        ring_ref = [None]
        writer_stop = threading.Event()
        writer_thread = None

        def open_and_start_pipeline():
            nonlocal writer_thread
            writer_stop.clear()
            tmp_ring = [None]
            cb_channels = [2]

            def output_callback(in_data, frame_count, time_info, status):
                rb = tmp_ring[0]
                if not self.running or rb is None:
                    return (b"\x00" * (frame_count * cb_channels[0] * 2), pyaudio.paContinue)
                pcm = rb.read_int16(frame_count)
                return (pcm.tobytes(), pyaudio.paContinue)

            # Determine target device format first via probe, then create ring before starting callback
            s, ch, rate, is_cb = self._open_virtual_mic_stream(stream_callback=None)
            if s is None:
                return None, 1, SAMPLE_RATE, False, None, None

            # Close non-callback probe stream so callback stream opens cleanly with initialized ring
            cb_channels[0] = max(1, ch)
            ring = AdaptiveAudioRingBuffer(sample_rate=rate, channels=ch, prebuffer_ms=45.0, max_cushion_ms=180.0)
            tmp_ring[0] = ring
            resampler = self._create_mic_converter(ch, rate)

            try:
                s.close()
            except Exception:
                pass

            s, ch, rate, is_cb = self._open_virtual_mic_stream(stream_callback=output_callback)
            if s is None:
                return None, 1, SAMPLE_RATE, False, None, None

            ring_ref[0] = ring
            if is_cb:
                s.start_stream()
            else:
                # Fallback paced Pro Audio writer thread if virtual audio host rejects callback mode
                block_f = max(240, int(round(BLOCK_SIZE * rate / SAMPLE_RATE)))

                def _blocking_writer(audio_stream, rb, stop_ev, bf):
                    boost_current_thread_priority()
                    period_s = bf / float(rate)
                    next_t = time.perf_counter()
                    while self.running and not stop_ev.is_set():
                        pcm = rb.read_int16(bf)
                        try:
                            audio_stream.write(pcm.tobytes(), exception_on_underflow=False)
                        except Exception:
                            break
                        next_t += period_s
                        now_t = time.perf_counter()
                        if next_t - now_t > 0.001:
                            time.sleep(next_t - now_t - 0.0005)
                        elif now_t - next_t > 0.05:
                            next_t = now_t

                writer_thread = threading.Thread(
                    target=_blocking_writer,
                    args=(s, ring, writer_stop, block_f),
                    daemon=True
                )
                writer_thread.start()

            return s, ch, rate, is_cb, ring, resampler

        # Open virtual mic device BEFORE WS handshake so Android doesn't build a 600ms startup backlog during WASAPI probe
        stream, target_ch, target_rate, is_cb, ring, resampler = open_and_start_pipeline()
        try:
            ws_handshake(sock, "/ws/mic", self.ip, self.port)
            print(f"[SUCCESS] Phone Microphone stream active via WebSocket ({WS_MIC_URL})", flush=True)
        except Exception:
            writer_stop.set()
            if stream is not None:
                try:
                    stream.stop_stream()
                    stream.close()
                except Exception:
                    pass
            raise
        last_mic_log = 0.0
        last_dev_scan = time.time()

        try:
            while self.running:
                try:
                    chunk = recv_ws_binary(sock)
                    if chunk is None or len(chunk) == 0:
                        continue

                    now = time.time()

                    # Periodic auto-detection of virtual device if installed after startup
                    if stream is None and p and (now - last_dev_scan > 3.0):
                        last_dev_scan = now
                        stream, target_ch, target_rate, is_cb, ring, resampler = open_and_start_pipeline()

                    # Re-check stream health if callback died
                    if stream is not None and is_cb:
                        try:
                            if not stream.is_active():
                                raise RuntimeError("WASAPI callback stream became inactive")
                        except Exception as err:
                            print(f"[*] Virtual mic callback restarting ({err})...", flush=True)
                            writer_stop.set()
                            try: stream.stop_stream(); stream.close()
                            except Exception: pass
                            stream, target_ch, target_rate, is_cb, ring, resampler = open_and_start_pipeline()

                    arr = np.frombuffer(chunk, dtype=np.int16)

                    # Log peak activity
                    if now - last_mic_log > 2.5:
                        peak = int(np.max(np.abs(arr))) if len(arr) > 0 else 0
                        if peak > 150:
                            last_mic_log = now
                            if stream is not None:
                                print(f"[DASMO MIC ACTIVE] Peak: {peak} / 32767 -> '{target_rate}Hz {target_ch}ch' (Buffered ~{int(ring.available * 1000 / max(1, target_rate))}ms, Underruns={ring.underrun_count})", flush=True)
                            else:
                                print(f"[PHONE MIC ACTIVE] Peak: {peak} / 32767 (Waiting for DASMO Virtual Microphone driver setup)", flush=True)

                    if stream is not None and ring is not None and resampler is not None and len(arr) > 0:
                        converted = resampler.process(arr)
                        if len(converted) > 0:
                            ring.push(converted)
                except (ConnectionError, socket.error):
                    break
        finally:
            writer_stop.set()
            if writer_thread is not None:
                try: writer_thread.join(timeout=0.3)
                except Exception: pass
            if stream is not None:
                try:
                    stream.stop_stream()
                    stream.close()
                except Exception:
                    pass

    def _play_with_pyaudiowpatch(self, resp, dev_index):
        stream, target_ch, target_rate, _ = self._open_virtual_mic_stream()
        if stream is None:
            print("[!] Virtual Microphone not detected. Mic muted to PC speakers to prevent echo loop.", flush=True)
            while self.running:
                chunk = resp.read(2048)
                if not chunk:
                    break
            return

        resampler = self._create_mic_converter(target_ch, target_rate)
        try:
            while self.running:
                chunk = resp.read(960)
                if not chunk:
                    break
                arr = np.frombuffer(chunk, dtype=np.int16)
                out_pcm = resampler.process(arr)
                if len(out_pcm) > 0:
                    stream.write(out_pcm.tobytes(), exception_on_underflow=False)
        finally:
            try:
                stream.stop_stream()
                stream.close()
            except Exception:
                pass

    def _play_with_sounddevice(self, resp):
        dev_index = self._find_virtual_cable_index()
        if dev_index is None:
            print("[!] Virtual Microphone not detected. Mic muted to PC speakers to prevent echo loop.", flush=True)
            while self.running:
                chunk = resp.read(2048)
                if not chunk:
                    break
            return

        d = sd.query_devices(dev_index)
        target_ch = 2 if d.get('max_output_channels', 2) >= 2 else 1
        target_rate = int(round(d.get('default_samplerate', SAMPLE_RATE))) or SAMPLE_RATE
        resampler = self._create_mic_converter(target_ch, target_rate)
        out_stream = sd.RawOutputStream(
            samplerate=target_rate,
            channels=target_ch,
            dtype='int16',
            device=dev_index,
            blocksize=max(240, int(round(BLOCK_SIZE * target_rate / SAMPLE_RATE)))
        )
        out_stream.start()
        try:
            while self.running:
                chunk = resp.read(960)
                if not chunk:
                    break
                arr = np.frombuffer(chunk, dtype=np.int16)
                out_pcm = resampler.process(arr)
                if len(out_pcm) > 0:
                    out_stream.write(out_pcm.tobytes())
        finally:
            try:
                out_stream.stop()
                out_stream.close()
            except Exception:
                pass


def main():
    if not HAS_PYAUDIO_WPATCH and not HAS_SOUNDDEVICE:
        print("[ERROR] Neither PyAudioWPatch nor sounddevice is installed.", flush=True)
        print("[*] Please run: pip install PyAudioWPatch sounddevice numpy", flush=True)
        sys.exit(1)

    enable_realtime_windows_audio_timing()
    print("==========================================================", flush=True)
    print("  [AUDIO] DASMO CYBER CAPTURE // WEBSOCKET AUDIO ENGINE   ", flush=True)
    print(f"  Phone Target: {PHONE_IP}:{PORT}", flush=True)
    print(f"  [1] PC System Audio  ==>  Mobile Phone Speaker ({WS_SPEAKER_URL}) [48kHz STEREO]", flush=True)
    print(f"  [2] Phone Microphone ==>  PC Virtual Mic ({WS_MIC_URL}) [10ms Pro Audio + Jitter Guard]", flush=True)
    print(f"  Backend: {'PyAudioWPatch (Native WASAPI)' if HAS_PYAUDIO_WPATCH else 'sounddevice'}", flush=True)
    print("==========================================================", flush=True)

    audio_mode = sys.argv[2].lower() if len(sys.argv) > 2 else "full"
    speaker_relay = PcToPhoneSpeakerTransmitter(PHONE_IP, PORT) if audio_mode != "mic_only_no_speaker" else None
    mic_receiver = PhoneMicToPcReceiver(PHONE_IP, PORT)

    def start_parent_watchdog():
        """Monitors parent Electron process; exits cleanly if parent dies to avoid orphaned loopback locks."""
        if os.name != 'nt':
            return
        try:
            ppid = os.getppid()
            if not ppid or ppid <= 4:
                return
            handle = ctypes.windll.kernel32.OpenProcess(0x00100000, False, ppid)
            if not handle:
                return

            def _watch():
                try:
                    res = ctypes.windll.kernel32.WaitForSingleObject(handle, 0xFFFFFFFF)
                    ctypes.windll.kernel32.CloseHandle(handle)
                    if res == 0:
                        if speaker_relay:
                            speaker_relay.running = False
                        mic_receiver.running = False
                        os._exit(0)
                except Exception:
                    pass

            threading.Thread(target=_watch, daemon=True).start()
        except Exception:
            pass

    start_parent_watchdog()

    print("\n[*] DASMO Audio Bridge running. Audio synchronization active.", flush=True)
    print("[*] Press Ctrl+C to stop.\n", flush=True)

    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        print("\n[*] Stopping DASMO Audio Bridge...", flush=True)
        if speaker_relay:
            speaker_relay.running = False
        mic_receiver.running = False
        if GLOBAL_PA:
            try:
                GLOBAL_PA.terminate()
            except Exception:
                pass


if __name__ == "__main__":
    main()
