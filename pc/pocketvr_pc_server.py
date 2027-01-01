#!/usr/bin/env python3
"""
PocketVR v5.1 — Hybrid 60 FPS PC Offload Engine (MR Desktop + PC MediaPipe Hand Offload)

Mode 1 (DEFAULT — 3D MR Desktop Window, PKT_DESKTOP 0x13):
  - PC streams crisp PC Desktop video at 35-45 fps straight into PocketVR's native 60 FPS 3D
    Liquid Glass window (NvPcDesktop), so turning your head is locked 60 FPS silky smooth,
    the floating 3D Dock & all mobile apps/games stay 100% usable, and your hand clicks the PC mouse!
  - PC also runs MediaPipe HandLandmarker (supporting both new MediaPipe Tasks API with
    hand_landmarker.task and legacy mp.solutions.hands) and sends 21-point landmarks (PKT_HANDS 0x12)
    back to the phone so the phone's 60 FPS GPU draws the Liquid Glass Hand Silhouette with 0% phone AI heat.

Mode 2 (VR Grid Space + PC Desktop, full-screen PKT_FRAME)
Mode 3 (Direct Full-Screen PC Desktop, PKT_FRAME)

Hotkeys (click PC preview window):
  [1] 3D MR Desktop Window (60fps on phone, DEFAULT)
  [2] Full-Screen VR Grid + Desktop
  [3] Full-Screen Direct Desktop
  [R] Resolution (960x540 -> 1280x720 -> 1600x900)
  [+/-] JPEG Quality (40..95)
  [Q] Quit
"""

import argparse
import ctypes
import json
import math
import os
import re
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import List, Optional

import cv2
import numpy as np

try:
    import mss
    HAS_MSS = True
except Exception:
    HAS_MSS = False

# Support BOTH new MediaPipe Tasks API (0.10.30+) AND legacy mp.solutions.hands
MP_BACKEND = "none"
try:
    import mediapipe as mp
    if hasattr(mp, "solutions") and hasattr(mp.solutions, "hands"):
        MP_BACKEND = "solutions"
    else:
        from mediapipe.tasks import python as mp_python
        from mediapipe.tasks.python import vision as mp_vision
        MP_BACKEND = "tasks"
except Exception:
    MP_BACKEND = "none"

PKT_POSE = 0x01
PKT_CAM = 0x02
PKT_META = 0x03
PKT_MOUSE = 0x04
PKT_FRAME = 0x10
PKT_OVERLAY = 0x11
PKT_HANDS = 0x12
PKT_DESKTOP = 0x13
PKT_AUDIO = 0x14
PKT_HANDMASK = 0x15

PC_DISCOVERY_PORT = 9877
PHONE_HOST_DISCOVERY_PORT = 9878

IS_WIN = sys.platform.startswith("win")
if IS_WIN:
    _user32 = ctypes.windll.user32
    _MOUSEEVENTF_LEFTDOWN = 0x0002
    _MOUSEEVENTF_LEFTUP = 0x0004
else:
    _user32 = None


HAND_MODEL_URL = "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
SEG_MODEL_URL = "https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_multiclass_256x256/float32/latest/selfie_multiclass_256x256.tflite"


def find_seg_model_path() -> Optional[str]:
    here = Path(__file__).resolve().parent
    dst = here / "selfie_multiclass_256x256.tflite"
    if dst.is_file() and dst.stat().st_size > 1_000_000:
        return str(dst)
    try:
        import urllib.request
        print("[PocketVR v5.5] Downloading Google MediaPipe selfie_multiclass_256x256.tflite (~16 MB) for Neural Hand Cutout...")
        tmp = here / "selfie_multiclass_256x256.tflite.part"
        urllib.request.urlretrieve(SEG_MODEL_URL, str(tmp))
        if tmp.is_file() and tmp.stat().st_size > 1_000_000:
            tmp.replace(dst)
            print(f"[PocketVR v5.5] Saved PC neural segmentation model: {dst}")
            return str(dst)
    except Exception as e:
        print(f"[PocketVR v5.5] Auto-download selfie_multiclass failed ({e})")
    return None


def find_hand_model_path() -> Optional[str]:
    here = Path(__file__).resolve().parent
    cands = [
        here / "hand_landmarker.task",
        here.parent / "app" / "src" / "main" / "assets" / "hand_landmarker.task",
        Path.cwd() / "app" / "src" / "main" / "assets" / "hand_landmarker.task",
    ]
    for c in cands:
        if c.is_file() and c.stat().st_size > 100_000:
            return str(c)
    # Auto-download official MediaPipe hand_landmarker.task once so PC Hand Offload works out of the box!
    dst = here / "hand_landmarker.task"
    try:
        import urllib.request
        print("[PocketVR] Downloading hand_landmarker.task (~7.5 MB) for PC Hand Offload...")
        tmp = here / "hand_landmarker.task.part"
        urllib.request.urlretrieve(HAND_MODEL_URL, str(tmp))
        if tmp.is_file() and tmp.stat().st_size > 100_000:
            tmp.replace(dst)
            print(f"[PocketVR] Saved PC hand model: {dst}")
            return str(dst)
    except Exception as e:
        print(f"[PocketVR] Auto-download hand_landmarker.task failed ({e})")
    return None


class SharedState:
    def __init__(self):
        self.lock = threading.Lock()
        self.rot = np.eye(4, dtype=np.float32)
        self.anchor_rot_inv = np.eye(3, dtype=np.float32)
        self.recenter_req = True
        self.pose_ts = 0.0

        self.cam_frame: Optional[np.ndarray] = None
        self.cam_seq = 0
        self.cam_ts = 0.0

        self.hands_pkt: Optional[bytes] = None
        self.hands_seq = 0
        self.hands_count = 0
        self.mask_pkt: Optional[bytes] = None
        self.mask_seq = 0
        self.seg_active = False

        self.target_w = 960
        self.target_h = 540
        self.fov_deg = 80.0
        self.mode = 1               # 1=3D MR Desktop (PKT_DESKTOP), 2=VR Grid, 3=Full Desk
        self.jpeg_quality = 80

        self.mouse_down_prev = False
        self.monitor = None

        self.connected = False
        self.client_addr = None
        self.active_conn = None
        self.discovered_phone_ip = ""
        self.discovered_phone_port = 9876
        self.send_lock = threading.Lock()
        self.audio_enabled = True
        self.audio_active = False
        self.running = True


def send_packet(conn: socket.socket, state: SharedState, pkt_type: int, payload: bytes) -> bool:
    try:
        hdr = struct.pack(">BI", pkt_type, len(payload))
        with state.send_lock:
            conn.sendall(hdr + payload)
        return True
    except OSError:
        return False


def audio_worker_loop(state: SharedState):
    if not IS_WIN:
        print("[PocketVR] PC Audio loopback is currently supported on Windows.")
        return
    try:
        import pyaudiowpatch as pyaudio
    except Exception:
        print("[PocketVR] PC Audio: OFF (install with: python -m pip install pyaudiowpatch)")
        return

    TARGET_RATE = 44100
    p = None
    stream = None
    try:
        p = pyaudio.PyAudio()
        loopback = p.get_default_wasapi_loopback()
        src_rate = int(loopback["defaultSampleRate"])
        src_ch = max(1, int(loopback["maxInputChannels"]))
        chunk = max(256, int(src_rate * 0.02))  # ~20ms chunks
        stream = p.open(
            format=pyaudio.paInt16,
            channels=src_ch,
            rate=src_rate,
            input=True,
            input_device_index=loopback["index"],
            frames_per_buffer=chunk,
        )
        state.audio_active = True
        print(f"[PocketVR] PC Audio: ON ({loopback['name']} | {src_rate}Hz {src_ch}ch -> 44100Hz stereo)")

        while state.running:
            try:
                raw = stream.read(chunk, exception_on_overflow=False)
            except Exception:
                time.sleep(0.02)
                continue
            with state.lock:
                conn = state.active_conn if (state.connected and state.audio_enabled) else None
            if conn is None or not raw:
                continue

            # Convert to 44100Hz 16-bit stereo PCM
            samples = np.frombuffer(raw, dtype=np.int16)
            if src_ch == 1:
                stereo = np.repeat(samples[:, None], 2, axis=1)
            elif src_ch == 2:
                stereo = samples.reshape(-1, 2)
            else:
                stereo = samples.reshape(-1, src_ch)[:, :2]

            if src_rate != TARGET_RATE and len(stereo) > 1:
                n_in = len(stereo)
                n_out = max(1, int(round(n_in * TARGET_RATE / src_rate)))
                xp = np.linspace(0.0, 1.0, n_in, dtype=np.float32)
                xnew = np.linspace(0.0, 1.0, n_out, dtype=np.float32)
                l = np.interp(xnew, xp, stereo[:, 0].astype(np.float32))
                r = np.interp(xnew, xp, stereo[:, 1].astype(np.float32))
                out_pcm = np.stack([l, r], axis=1).clip(-32768, 32767).astype(np.int16).tobytes()
            else:
                out_pcm = stereo.astype(np.int16).tobytes()

            if not send_packet(conn, state, PKT_AUDIO, out_pcm):
                time.sleep(0.05)
    except Exception as e:
        print(f"[PocketVR] PC Audio error: {e}")
    finally:
        state.audio_active = False
        if stream is not None:
            try:
                stream.stop_stream()
                stream.close()
            except Exception:
                pass
        if p is not None:
            try:
                p.terminate()
            except Exception:
                pass


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray(n)
    view = memoryview(buf)
    got = 0
    while got < n:
        chunk = sock.recv(n - got)
        if not chunk:
            raise ConnectionError("EOF")
        view[got:got + len(chunk)] = chunk
        got += len(chunk)
    return bytes(buf)


def pc_discovery_broadcaster(state: SharedState, port: int):
    hostname = socket.gethostname()
    msg = f"POCKETVR_PC:{port}:{hostname}".encode("utf-8")
    ds = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    ds.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    while state.running:
        try:
            ds.sendto(msg, ("255.255.255.255", PC_DISCOVERY_PORT))
        except OSError:
            pass
        time.sleep(1.0)
    ds.close()


def detect_gateway_ips() -> List[str]:
    ips = []
    try:
        if IS_WIN:
            out = subprocess.check_output(["ipconfig"], text=True, errors="ignore", timeout=2)
            for m in re.finditer(r"Default Gateway[ .]*:[ ]*([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+)", out):
                ip = m.group(1).strip()
                if ip and ip != "0.0.0.0" and ip not in ips:
                    ips.append(ip)
    except Exception:
        pass
    return ips


def phone_host_listener(state: SharedState):
    ds = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    ds.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        ds.bind(("", PHONE_HOST_DISCOVERY_PORT))
        ds.settimeout(1.0)
        while state.running:
            try:
                data, addr = ds.recvfrom(256)
                msg = data.decode("utf-8", errors="ignore").strip()
                if msg.startswith("POCKETVR_PHONE:"):
                    parts = msg.split(":")
                    p = int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else 9876
                    ip = parts[2] if len(parts) >= 3 and parts[2] else addr[0]
                    with state.lock:
                        state.discovered_phone_ip = ip
                        state.discovered_phone_port = p
            except socket.timeout:
                continue
    except OSError:
        pass
    finally:
        ds.close()


def hand_worker_loop(state: SharedState):
    """Runs MediaPipe Hands on PC (both Tasks API and legacy Solutions) and packs PKT_HANDS for phone."""
    detector = None
    mode_used = "none"
    if MP_BACKEND == "solutions":
        try:
            detector = mp.solutions.hands.Hands(
                static_image_mode=False, max_num_hands=2, model_complexity=0,
                min_detection_confidence=0.35, min_tracking_confidence=0.25
            )
            mode_used = "solutions"
        except Exception:
            detector = None
    elif MP_BACKEND == "tasks":
        model_path = find_hand_model_path()
        if model_path:
            try:
                opts = mp_vision.HandLandmarkerOptions(
                    base_options=mp_python.BaseOptions(model_asset_path=model_path),
                    running_mode=mp_vision.RunningMode.IMAGE,
                    num_hands=2,
                    min_hand_detection_confidence=0.35,
                    min_hand_presence_confidence=0.25,
                    min_tracking_confidence=0.25,
                )
                detector = mp_vision.HandLandmarker.create_from_options(opts)
                mode_used = "tasks"
                print(f"[PocketVR v5.1] PC HandLandmarker loaded: {os.path.basename(model_path)}")
            except Exception as e:
                print(f"[PocketVR v5.1] HandLandmarker init skipped ({e}); phone local hands will run automatically.")
                detector = None
        else:
            print("[PocketVR v5.1] hand_landmarker.task not found locally; phone local hands will run automatically.")

    # Neural ImageSegmenter disabled in v5.6 so HandLandmarker runs at full 15-25 Hz with zero lag
    segmenter = None
    if False and MP_BACKEND == "tasks":
        seg_path = find_seg_model_path()
        if seg_path:
            try:
                seg_opts = mp_vision.ImageSegmenterOptions(
                    base_options=mp_python.BaseOptions(model_asset_path=seg_path),
                    running_mode=mp_vision.RunningMode.IMAGE,
                    output_category_mask=False,
                    output_confidence_masks=True,
                )
                segmenter = mp_vision.ImageSegmenter.create_from_options(seg_opts)
                state.seg_active = True
                print("[PocketVR v5.5] PC Neural Hand Segmenter: ON (all 5 fingertips pixel-cutout)")
            except Exception as e:
                print(f"[PocketVR v5.5] PC Neural Hand Segmenter skipped ({e})")
                segmenter = None

    if detector is None:
        return

    MASK_W, MASK_H = 256, 144
    last_seq = -1
    try:
        while state.running:
            with state.lock:
                seq = state.cam_seq
                cam = state.cam_frame.copy() if (state.cam_frame is not None and seq != last_seq) else None
            if cam is None:
                time.sleep(0.01)
                continue
            last_seq = seq
            rgb = cv2.cvtColor(cam, cv2.COLOR_BGR2RGB)
            hands_list = []
            if mode_used == "solutions":
                res = detector.process(rgb)
                if res.multi_hand_landmarks:
                    for hlm in res.multi_hand_landmarks[:2]:
                        hands_list.append([(lm.x, lm.y, lm.z) for lm in hlm.landmark])
            else:
                mp_img = mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb)
                res = detector.detect(mp_img)
                if res.hand_landmarks:
                    for hlm in res.hand_landmarks[:2]:
                        hands_list.append([(lm.x, lm.y, lm.z) for lm in hlm])

            # Pack exact NvCam.result format: [float(count), x0, y0, z0, ..., x20, y20, z20, ...]
            vals = [float(len(hands_list))]
            for hpts in hands_list:
                for x, y, z in hpts:
                    vals.extend((float(x), float(y), float(z)))
            pkt = struct.pack(f">{len(vals)}f", *vals)
            mask_bytes = None
            if segmenter is not None:
                if len(hands_list) > 0:
                    try:
                        seg_res = segmenter.segment(mp_img)
                        cmasks = seg_res.confidence_masks
                        if cmasks and len(cmasks) >= 4:
                            # Class 2 = body-skin (hands, fingers, arms), Class 3 = face-skin fallback
                            skin_prob = np.maximum(cmasks[2].numpy_view(), cmasks[3].numpy_view() * 0.85)
                            skin_prob = cv2.resize(skin_prob.astype(np.float32), (MASK_W, MASK_H), interpolation=cv2.INTER_LINEAR)
                            # Generous landmark + forearm gate so ALL 5 fingertips & wrist are 100% preserved while background skin is excluded
                            gate = np.zeros((MASK_H, MASK_W), dtype=np.uint8)
                            for hpts in hands_list:
                                pts = np.array([[int(x * MASK_W), int(y * MASK_H)] for (x, y, _) in hpts], dtype=np.int32)
                                palm_sz = max(10.0, float(np.hypot(pts[9][0] - pts[0][0], pts[9][1] - pts[0][1])))
                                hull = cv2.convexHull(pts)
                                cv2.fillConvexPoly(gate, hull, 255)
                                r_tip = max(6, int(palm_sz * 0.34))
                                for idx_pt in (4, 8, 12, 16, 20, 3, 7, 11, 15, 19):
                                    cv2.circle(gate, (int(pts[idx_pt][0]), int(pts[idx_pt][1])), r_tip, 255, -1)
                                ax = float(pts[0][0] - pts[9][0])
                                ay = float(pts[0][1] - pts[9][1])
                                al = max(1.0, float(np.hypot(ax, ay)))
                                ax /= al; ay /= al
                                p_arm = (int(pts[0][0] + ax * palm_sz * 2.4), int(pts[0][1] + ay * palm_sz * 2.4))
                                cv2.line(gate, (int(pts[0][0]), int(pts[0][1])), p_arm, 255, max(14, int(palm_sz * 0.95)))
                            k_dil = max(5, int(MASK_W * 0.045)) | 1
                            gate = cv2.dilate(gate, np.ones((k_dil, k_dil), np.uint8))
                            gate_f = cv2.GaussianBlur(gate.astype(np.float32) / 255.0, (9, 9), 0)
                            alpha = np.clip((skin_prob - 0.28) / 0.42, 0.0, 1.0) * gate_f
                            alpha = cv2.GaussianBlur(alpha, (3, 3), 0)
                            mask_u8 = np.flipud(np.clip(alpha * 255.0, 0, 255).astype(np.uint8))
                            ok_m, enc_m = cv2.imencode(".png", mask_u8)
                            if ok_m:
                                mask_bytes = enc_m.tobytes()
                    except Exception:
                        mask_bytes = None
                else:
                    ok_m, enc_m = cv2.imencode(".png", np.zeros((MASK_H, MASK_W), dtype=np.uint8))
                    if ok_m:
                        mask_bytes = enc_m.tobytes()

            with state.lock:
                state.hands_pkt = pkt
                state.hands_seq += 1
                state.hands_count = len(hands_list)
                if mask_bytes is not None:
                    state.mask_pkt = mask_bytes
                    state.mask_seq += 1
    finally:
        try:
            detector.close()
        except Exception:
            pass
        if segmenter is not None:
            try:
                segmenter.close()
            except Exception:
                pass


def handle_phone_mouse(nx: float, ny: float, down: bool, state: SharedState):
    if not IS_WIN or _user32 is None or state.monitor is None:
        return
    mon = state.monitor
    x = int(mon["left"] + max(0.0, min(1.0, nx)) * mon["width"])
    y = int(mon["top"] + max(0.0, min(1.0, ny)) * mon["height"])
    _user32.SetCursorPos(x, y)
    if down and not state.mouse_down_prev:
        _user32.mouse_event(_MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
    elif not down and state.mouse_down_prev:
        _user32.mouse_event(_MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
    state.mouse_down_prev = down


def project_3d(pts_world: np.ndarray, rot4: np.ndarray, w: int, h: int, fov_deg: float):
    R = rot4[:3, :3]
    cam = pts_world @ R.T
    f = (w * 0.5) / math.tan(math.radians(max(40.0, min(120.0, fov_deg)) * 0.5))
    z = cam[:, 2]
    valid = z < -0.15
    u = (cam[:, 0] / np.where(valid, -z, 1.0)) * f + w * 0.5
    v = (-cam[:, 1] / np.where(valid, -z, 1.0)) * f + h * 0.5
    return u, v, valid


def draw_vr_grid(img: np.ndarray, rot4: np.ndarray, fov_deg: float):
    h, w = img.shape[:2]
    for gx in range(-6, 7):
        pts = np.array([[gx * 0.65, -1.25, -0.6], [gx * 0.65, -1.25, -9.0]], dtype=np.float32)
        u, v, ok = project_3d(pts, rot4, w, h, fov_deg)
        if ok[0] and ok[1]:
            cv2.line(img, (int(u[0]), int(v[0])), (int(u[1]), int(v[1])), (52, 56, 62), 1, cv2.LINE_AA)
    for gz in range(1, 13):
        pts = np.array([[-4.0, -1.25, -gz * 0.72], [4.0, -1.25, -gz * 0.72]], dtype=np.float32)
        u, v, ok = project_3d(pts, rot4, w, h, fov_deg)
        if ok[0] and ok[1]:
            cv2.line(img, (int(u[0]), int(v[0])), (int(u[1]), int(v[1])), (52, 56, 62), 1, cv2.LINE_AA)


def rx_loop(conn: socket.socket, state: SharedState):
    err_msg = ""
    try:
        while state.running and state.connected and state.active_conn is conn:
            hdr = recv_exact(conn, 5)
            pkt_type = hdr[0]
            pkt_len = struct.unpack(">I", hdr[1:5])[0]
            if pkt_len <= 0 or pkt_len > 4 * 1024 * 1024:
                break
            payload = recv_exact(conn, pkt_len)
            if pkt_type == PKT_POSE and pkt_len == 68:
                vals = struct.unpack(">17f", payload)
                mat = np.array(vals[:16], dtype=np.float32).reshape((4, 4))
                with state.lock:
                    state.rot = mat
                    state.pose_ts = time.time()
                    if state.recenter_req:
                        state.anchor_rot_inv = mat[:3, :3].copy()
                        state.recenter_req = False
            elif pkt_type == PKT_CAM:
                arr = np.frombuffer(payload, dtype=np.uint8)
                frame = cv2.imdecode(arr, cv2.IMREAD_COLOR)
                if frame is not None:
                    with state.lock:
                        state.cam_frame = frame
                        state.cam_seq += 1
                        state.cam_ts = time.time()
            elif pkt_type == PKT_MOUSE and pkt_len == 9:
                nx, ny, down_b = struct.unpack(">ffB", payload)
                handle_phone_mouse(nx, ny, bool(down_b), state)
            elif pkt_type == PKT_META:
                try:
                    meta = json.loads(payload.decode("utf-8"))
                    with state.lock:
                        state.fov_deg = float(meta.get("fov", 80.0))
                except Exception:
                    pass
    except Exception as e:
        err_msg = f"{type(e).__name__}: {e}"
    finally:
        with state.lock:
            if state.active_conn is conn:
                state.connected = False
                if err_msg:
                    print(f"[PocketVR] Disconnected ({err_msg})")


def run_worker(port: int, fps_limit: int, show_preview: bool, connect_target: str):
    state = SharedState()
    connect_mode = bool(connect_target)

    if connect_mode:
        threading.Thread(target=phone_host_listener, args=(state,), daemon=True).start()
        print(f"[PocketVR v5.1 Worker] Connect-to-Phone LAN Host (target={connect_target}, UDP {PHONE_HOST_DISCOVERY_PORT})")
    else:
        threading.Thread(target=pc_discovery_broadcaster, args=(state, port), daemon=True).start()
        print(f"[PocketVR v5.1 Server] Listening on TCP {port} (UDP {PC_DISCOVERY_PORT})")

    if MP_BACKEND != "none":
        threading.Thread(target=hand_worker_loop, args=(state,), daemon=True).start()
    threading.Thread(target=audio_worker_loop, args=(state,), daemon=True).start()

    sct = (mss.MSS() if hasattr(mss, "MSS") else mss.mss()) if HAS_MSS else None
    monitor = sct.monitors[1] if sct and len(sct.monitors) > 1 else (sct.monitors[0] if sct else None)
    state.monitor = monitor

    print(f"[PocketVR v5.1] MR Desktop (mss): {'ON' if HAS_MSS else 'OFF'} | PC Hands ({MP_BACKEND}): {'ON' if MP_BACKEND != 'none' else 'Phone-Fallback'}")

    srv = None
    if not connect_mode:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("0.0.0.0", port))
        srv.listen(1)
        srv.settimeout(0.5)

    conn = None
    frame_interval = 1.0 / max(15, fps_limit)
    fps_cnt = 0
    fps_t0 = time.time()
    live_fps = 0.0
    last_sent_hand_seq = -1
    last_sent_mask_seq = -1

    try:
        while state.running:
            if conn is None or not state.connected:
                if conn is not None:
                    try:
                        conn.close()
                    except Exception:
                        pass
                    conn = None

                if connect_mode:
                    with state.lock:
                        host_ip = state.discovered_phone_ip if connect_target == "auto" else connect_target
                        host_port = state.discovered_phone_port if connect_target == "auto" else port
                    candidates = [(host_ip, host_port)] if host_ip else [(g, port) for g in detect_gateway_ips()]
                    for cand_ip, cand_port in candidates:
                        try:
                            c = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                            c.settimeout(0.8 if not host_ip else 2.0)
                            c.connect((cand_ip, cand_port))
                            host_ip, host_port = cand_ip, cand_port
                            c.settimeout(None)
                            c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                            c.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
                            c.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 262144)
                            c.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 262144)
                            conn = c
                            with state.lock:
                                state.connected = True
                                state.active_conn = c
                                state.client_addr = f"{host_ip}:{host_port}"
                                state.recenter_req = True
                            print(f"[PocketVR v5.1 Worker] Connected to Phone LAN Host: {host_ip}:{host_port}")
                            threading.Thread(target=rx_loop, args=(conn, state), daemon=True).start()
                            break
                        except OSError:
                            pass
                    if conn is not None:
                        continue
                    if show_preview:
                        idle = np.zeros((320, 600, 3), dtype=np.uint8)
                        cv2.putText(idle, "PocketVR v5.1 Hybrid 60fps Worker", (24, 130),
                                    cv2.FONT_HERSHEY_SIMPLEX, 0.78, (180, 235, 255), 2, cv2.LINE_AA)
                        msg = "Searching for Phone LAN Host (Wi-Fi / Hotspot)..." if not host_ip else f"Connecting to {host_ip}:{host_port}..."
                        cv2.putText(idle, msg, (24, 180),
                                    cv2.FONT_HERSHEY_SIMPLEX, 0.56, (210, 220, 235), 1, cv2.LINE_AA)
                        cv2.imshow("PocketVR v5.1 Hybrid", idle)
                        k = cv2.waitKey(300) & 0xFF
                        if k in (ord('q'), 27):
                            break
                    else:
                        time.sleep(0.4)
                    continue
                else:
                    try:
                        c, addr = srv.accept()
                        c.settimeout(None)
                        c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                        c.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
                        c.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 262144)
                        c.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 262144)
                        conn = c
                        with state.lock:
                            state.connected = True
                            state.active_conn = c
                            state.client_addr = addr[0]
                            state.recenter_req = True
                        print(f"[PocketVR v5.1 Server] Phone connected: {addr[0]}")
                        threading.Thread(target=rx_loop, args=(conn, state), daemon=True).start()
                    except socket.timeout:
                        if show_preview:
                            idle = np.zeros((320, 600, 3), dtype=np.uint8)
                            cv2.putText(idle, f"PocketVR v5.1 Hybrid Server (:{port})", (24, 130),
                                        cv2.FONT_HERSHEY_SIMPLEX, 0.78, (255, 225, 130), 2, cv2.LINE_AA)
                            cv2.putText(idle, "Waiting for PocketVR Android app...", (24, 180),
                                        cv2.FONT_HERSHEY_SIMPLEX, 0.60, (200, 210, 225), 1, cv2.LINE_AA)
                            cv2.imshow("PocketVR v5.1 Hybrid", idle)
                            k = cv2.waitKey(100) & 0xFF
                            if k in (ord('q'), 27):
                                break
                        continue

            t0 = time.time()
            with state.lock:
                w, h = state.target_w, state.target_h
                mode = state.mode
                qual = state.jpeg_quality
                rot_raw = state.rot.copy()
                anchor_inv = state.anchor_rot_inv.copy()
                fov = state.fov_deg
                hpkt = state.hands_pkt if state.hands_seq != last_sent_hand_seq else None
                hseq = state.hands_seq
                hcnt = state.hands_count
                mpkt = state.mask_pkt if state.mask_seq != last_sent_mask_seq else None
                mseq = state.mask_seq

            # 1) Send latest PC MediaPipe hands (~170B) and Neural Hand Mask (~3KB PNG) if ready
            if hpkt is not None and conn is not None:
                if send_packet(conn, state, PKT_HANDS, hpkt):
                    last_sent_hand_seq = hseq
            if mpkt is not None and conn is not None:
                if send_packet(conn, state, PKT_HANDMASK, mpkt):
                    last_sent_mask_seq = mseq

            # 2) Grab PC Desktop cleanly at 35-45 fps
            if sct and monitor:
                raw = np.array(sct.grab(monitor))
                desk = cv2.cvtColor(raw, cv2.COLOR_BGRA2BGR)
                frame = cv2.resize(desk, (w, h), interpolation=cv2.INTER_LINEAR)
            else:
                frame = np.zeros((h, w, 3), dtype=np.uint8)
                cv2.putText(frame, "mss not installed", (40, h // 2), cv2.FONT_HERSHEY_SIMPLEX, 1.0, (255, 255, 255), 2)

            if mode == 1:
                # Native 60fps 3D Liquid Glass Window on Phone!
                pkt_out = PKT_DESKTOP
            elif mode == 2:
                # Full-screen VR Grid Room + floating PC desktop
                vr = np.zeros((h, w, 3), dtype=np.uint8)
                vr[:, :] = (22, 22, 26)
                rel = np.eye(4, dtype=np.float32)
                rel[:3, :3] = rot_raw[:3, :3].T @ anchor_inv
                draw_vr_grid(vr, rel, fov)
                corners = np.array([[-1.15, 0.72, -1.85], [1.15, 0.72, -1.85], [1.15, -0.58, -1.85], [-1.15, -0.58, -1.85]], dtype=np.float32)
                u, v, ok = project_3d(corners, rel, w, h, fov)
                if np.all(ok):
                    dst = np.stack([u, v], axis=1).astype(np.float32)
                    src = np.array([[0, 0], [w, 0], [w, h], [0, h]], dtype=np.float32)
                    H_mat = cv2.getPerspectiveTransform(src, dst)
                    warped = cv2.warpPerspective(frame, H_mat, (w, h))
                    nz = warped.max(axis=2) > 4
                    vr[nz] = warped[nz]
                frame = vr
                pkt_out = PKT_FRAME
            else:
                pkt_out = PKT_FRAME

            ok, enc = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), qual])
            if ok and conn is not None:
                data = enc.tobytes()
                if not send_packet(conn, state, pkt_out, data):
                    print("[PocketVR] Send error (socket closed)")
                    with state.lock:
                        if state.active_conn is conn:
                            state.connected = False

            fps_cnt += 1
            now = time.time()
            if now - fps_t0 >= 1.0:
                live_fps = fps_cnt / (now - fps_t0)
                fps_cnt = 0
                fps_t0 = now

            if show_preview:
                prev = cv2.resize(frame, (600, 338), interpolation=cv2.INTER_LINEAR)
                mode_lbl = {1: "3D MR-Desk (60fps Phone)", 2: "VR Grid", 3: "Full Desk"}.get(mode, "")
                aud_lbl = "ON" if (state.audio_active and state.audio_enabled) else ("MUTE" if state.audio_active else "OFF")
                cv2.putText(prev, f"v5.2 [{mode_lbl}] {w}x{h} {live_fps:.0f}fps Q={qual} Hands:{hcnt} Aud:{aud_lbl}",
                            (10, 24), cv2.FONT_HERSHEY_SIMPLEX, 0.46, (170, 245, 255), 1, cv2.LINE_AA)
                cv2.putText(prev, "Keys: [1]MR-Desk [2]VR-Grid [3]Full [M]Audio [R]Res [+/-]Qual [Q]Quit",
                            (10, 326), cv2.FONT_HERSHEY_SIMPLEX, 0.42, (230, 240, 250), 1, cv2.LINE_AA)
                cv2.imshow("PocketVR v5.2 Hybrid", prev)
                k = cv2.waitKey(1) & 0xFF
                if k in (ord('q'), 27):
                    break
                elif k == ord('1'):
                    state.mode = 1
                elif k == ord('2'):
                    state.mode = 2
                elif k == ord('3'):
                    state.mode = 3
                elif k in (ord('m'), ord('M')):
                    state.audio_enabled = not state.audio_enabled
                elif k in (ord('+'), ord('=')):
                    state.jpeg_quality = min(95, state.jpeg_quality + 5)
                elif k == ord('-'):
                    state.jpeg_quality = max(40, state.jpeg_quality - 5)
                elif k in (ord('r'), ord('R')):
                    with state.lock:
                        if state.target_w < 1100:
                            state.target_w, state.target_h = 1280, 720
                        elif state.target_w < 1400:
                            state.target_w, state.target_h = 1600, 900
                        else:
                            state.target_w, state.target_h = 960, 540

            dt = time.time() - t0
            if dt < frame_interval:
                time.sleep(frame_interval - dt)
    finally:
        state.running = False
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
        if srv is not None:
            srv.close()
        if show_preview:
            cv2.destroyAllWindows()


def main():
    ap = argparse.ArgumentParser(description="PocketVR v5.1 Hybrid 60fps MR Desktop + PC Hand Offload")
    ap.add_argument("--port", type=int, default=9876, help="TCP port (default 9876)")
    ap.add_argument("--fps", type=int, default=45, help="Target desktop stream FPS (default 45)")
    ap.add_argument("--connect", type=str, default="", help="LAN Worker mode: 'auto' or phone IP")
    ap.add_argument("--no-preview", action="store_true", help="Headless mode")
    args = ap.parse_args()
    run_worker(args.port, args.fps, not args.no_preview, args.connect.strip())


if __name__ == "__main__":
    main()
