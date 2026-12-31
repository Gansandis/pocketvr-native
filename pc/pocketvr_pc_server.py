#!/usr/bin/env python3
"""
PocketVR PC Offload Worker / Server
-----------------------------------
Supports TWO connection modes so you can run VR/MR processing on your PC and stream back to the phone:

1) PC Server Mode (default: `python pocketvr_pc_server.py`):
   - PC listens on TCP 9876 and broadcasts LAN discovery on UDP 9877.
   - Phone connects in "PC Link" mode (Wi-Fi Auto / Manual IP / USB `adb reverse`).

2) Connect-to-Phone LAN Host Mode (`python pocketvr_pc_server.py --connect auto` or `--connect <PHONE_IP>`):
   - Phone runs in "LAN Host" mode (opens TCP 9876 on phone & broadcasts UDP 9878).
   - PC connects OUTBOUND to the phone (never blocked by Windows Firewall!), receives gyro+camera,
     processes VR/MR/Hands on the PC, and streams rendered VR frames right back to the phone.

Controls in the PC preview window:
  [1] MR + 3D Room (phone camera passthrough + 3D floating objects + optional PC MediaPipe Hands)
  [2] 3D VR Space + Floating PC Desktop Screen (driven by phone head-tracking)
  [3] Direct PC Desktop Mirror (ultra-low-latency desktop stream to VR headset)
  [+ / -] Adjust JPEG quality (35..92)
  [Q / ESC] Quit
"""

import argparse
import json
import math
import socket
import struct
import threading
import time

import cv2
import numpy as np

try:
    import mss
    HAS_MSS = True
except ImportError:
    HAS_MSS = False

try:
    import mediapipe as mp
    HAS_MP = True
except ImportError:
    HAS_MP = False

PKT_POSE = 0x01
PKT_CAM = 0x02
PKT_META = 0x03
PKT_FRAME = 0x10
PKT_OVERLAY = 0x11

PC_DISCOVERY_PORT = 9877
PHONE_HOST_DISCOVERY_PORT = 9878


class SharedState:
    def __init__(self):
        self.lock = threading.Lock()
        self.rot = np.eye(4, dtype=np.float32)
        self.cam_frame = None
        self.cam_ts = 0.0
        self.pose_ts = 0.0
        self.target_w = 1600
        self.target_h = 900
        self.fov_deg = 80.0
        self.client_addr = None
        self.active_conn = None
        self.connected = False
        self.mode = 1
        self.jpeg_quality = 90
        self.running = True
        self.discovered_phone_ip = ""
        self.discovered_phone_port = 9876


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



def detect_gateway_ips():
    """Return candidate Default Gateway IPv4s (e.g. Android Mobile Hotspot IP) when UDP broadcast is blocked."""
    import re, subprocess, sys
    ips = []
    try:
        if sys.platform.startswith("win"):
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


def project_3d(pts_world: np.ndarray, rot4: np.ndarray, w: int, h: int, fov_deg: float):
    R = rot4[:3, :3]
    cam = pts_world @ R
    f = (w * 0.5) / math.tan(math.radians(max(40.0, min(120.0, fov_deg)) * 0.5))
    z = cam[:, 2]
    valid = z < -0.15
    u = (cam[:, 0] / np.where(valid, -z, 1.0)) * f + w * 0.5
    v = (-cam[:, 1] / np.where(valid, -z, 1.0)) * f + h * 0.5
    return u, v, valid


def draw_3d_grid_and_cube(img: np.ndarray, rot4: np.ndarray, fov_deg: float, t_sec: float, draw_floor: bool = True):
    h, w = img.shape[:2]
    if draw_floor:
        lines = []
        for x in range(-6, 7):
            lines.append(([x * 0.8, -1.2, -5.0], [x * 0.8, -1.2, 5.0]))
        for z in range(-6, 7):
            lines.append(([-5.0, -1.2, z * 0.8], [5.0, -1.2, z * 0.8]))
        pts = np.array([p for seg in lines for p in seg], dtype=np.float32)
        u, v, ok = project_3d(pts, rot4, w, h, fov_deg)
        for i in range(0, len(pts), 2):
            if ok[i] and ok[i + 1]:
                p1 = (int(u[i]), int(v[i]))
                p2 = (int(u[i + 1]), int(v[i + 1]))
                if -w < p1[0] < 2 * w and -h < p1[1] < 2 * h:
                    cv2.line(img, p1, p2, (70, 55, 110), 1, cv2.LINE_AA)

    s = 0.35
    verts = np.array([
        [-s, -s, -s], [s, -s, -s], [s, s, -s], [-s, s, -s],
        [-s, -s,  s], [s, -s,  s], [s, s,  s], [-s, s,  s],
    ], dtype=np.float32)
    ang = t_sec * 1.1
    ca, sa = math.cos(ang), math.sin(ang)
    ry = np.array([[ca, 0, sa], [0, 1, 0], [-sa, 0, ca]], dtype=np.float32)
    rx = np.array([[1, 0, 0], [0, math.cos(ang * 0.6), -math.sin(ang * 0.6)],
                   [0, math.sin(ang * 0.6), math.cos(ang * 0.6)]], dtype=np.float32)
    world_v = (verts @ ry @ rx) + np.array([0.0, 0.15 * math.sin(t_sec * 1.8), -2.2], dtype=np.float32)
    u, v, ok = project_3d(world_v, rot4, w, h, fov_deg)
    edges = [
        (0, 1), (1, 2), (2, 3), (3, 0),
        (4, 5), (5, 6), (6, 7), (7, 4),
        (0, 4), (1, 5), (2, 6), (3, 7),
    ]
    for a, b in edges:
        if ok[a] and ok[b]:
            cv2.line(img, (int(u[a]), int(v[a])), (int(u[b]), int(v[b])), (255, 220, 80), 2, cv2.LINE_AA)


def warp_desktop_into_3d(canvas: np.ndarray, desktop: np.ndarray, rot4: np.ndarray, fov_deg: float):
    h, w = canvas.shape[:2]
    corners = np.array([
        [-1.2,  0.675, -2.4],
        [ 1.2,  0.675, -2.4],
        [ 1.2, -0.675, -2.4],
        [-1.2, -0.675, -2.4],
    ], dtype=np.float32)
    u, v, ok = project_3d(corners, rot4, w, h, fov_deg)
    if not np.all(ok):
        return
    dst = np.stack([u, v], axis=1).astype(np.float32)
    dh, dw = desktop.shape[:2]
    src = np.array([[0, 0], [dw, 0], [dw, dh], [0, dh]], dtype=np.float32)
    H_mat = cv2.getPerspectiveTransform(src, dst)
    warped = cv2.warpPerspective(desktop, H_mat, (w, h))
    mask = np.zeros((h, w), dtype=np.uint8)
    cv2.fillConvexPoly(mask, dst.astype(np.int32), 255)
    canvas[mask > 0] = warped[mask > 0]
    cv2.polylines(canvas, [dst.astype(np.int32)], True, (180, 230, 255), 2, cv2.LINE_AA)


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
            elif pkt_type == PKT_CAM:
                arr = np.frombuffer(payload, dtype=np.uint8)
                frame = cv2.imdecode(arr, cv2.IMREAD_COLOR)
                if frame is not None:
                    with state.lock:
                        state.cam_frame = frame
                        state.cam_ts = time.time()
            elif pkt_type == PKT_META:
                try:
                    meta = json.loads(payload.decode("utf-8"))
                    with state.lock:
                        state.target_w = max(480, min(1920, int(meta.get("w", 1280))))
                        state.target_h = max(270, min(1080, int(meta.get("h", 720))))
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
        print(f"[PocketVR Worker] Connect-to-Phone LAN Host mode (target={connect_target}, UDP {PHONE_HOST_DISCOVERY_PORT})")
    else:
        threading.Thread(target=pc_discovery_broadcaster, args=(state, port), daemon=True).start()
        print(f"[PocketVR PC Server] Listening on TCP {port} (LAN auto-discovery UDP {PC_DISCOVERY_PORT})")

    sct = (mss.MSS() if hasattr(mss, 'MSS') else mss.mss()) if HAS_MSS else None
    monitor = sct.monitors[1] if sct and len(sct.monitors) > 1 else (sct.monitors[0] if sct else None)

    mp_hands = None
    mp_draw = None
    if HAS_MP:
        try:
            mp_hands = mp.solutions.hands.Hands(
                static_image_mode=False, max_num_hands=2,
                min_detection_confidence=0.5, min_tracking_confidence=0.5
            )
            mp_draw = mp.solutions.drawing_utils
        except Exception:
            mp_hands = None

    print(f"[PocketVR] Desktop capture (mss): {'ON' if HAS_MSS else 'OFF'} | PC Hands (mediapipe): {'ON' if mp_hands else 'OFF'}")

    srv = None
    if not connect_mode:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("0.0.0.0", port))
        srv.listen(1)
        srv.settimeout(0.5)

    conn = None
    t_start = time.time()
    frame_interval = 1.0 / max(15, fps_limit)
    fps_cnt = 0
    fps_t0 = time.time()
    live_fps = 0.0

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
                            conn = c
                            with state.lock:
                                state.connected = True
                                state.active_conn = c
                                state.client_addr = f"{host_ip}:{host_port}"
                            print(f"[PocketVR Worker] Connected to Phone LAN Host: {host_ip}:{host_port}")
                            threading.Thread(target=rx_loop, args=(conn, state), daemon=True).start()
                            break
                        except OSError:
                            pass
                    if conn is not None:
                        continue
                    if show_preview:
                        idle = np.zeros((360, 640, 3), dtype=np.uint8)
                        cv2.putText(idle, "PocketVR Worker (Connect to Phone LAN Host)", (24, 145),
                                    cv2.FONT_HERSHEY_SIMPLEX, 0.72, (140, 255, 180), 2, cv2.LINE_AA)
                        msg = "Searching for Phone LAN Host on Wi-Fi..." if not host_ip else f"Connecting to {host_ip}:{host_port}..."
                        cv2.putText(idle, msg, (24, 195),
                                    cv2.FONT_HERSHEY_SIMPLEX, 0.6, (210, 210, 210), 1, cv2.LINE_AA)
                        cv2.imshow("PocketVR PC Worker", idle)
                        k = cv2.waitKey(300) & 0xFF
                        if k in (ord('q'), 27):
                            break
                    else:
                        time.sleep(0.5)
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
                        print(f"[PocketVR PC Server] Phone connected: {addr[0]}")
                        threading.Thread(target=rx_loop, args=(conn, state), daemon=True).start()
                    except socket.timeout:
                        if show_preview:
                            idle = np.zeros((360, 640, 3), dtype=np.uint8)
                            cv2.putText(idle, f"PocketVR PC Server (port {port})", (30, 150),
                                        cv2.FONT_HERSHEY_SIMPLEX, 0.8, (255, 220, 100), 2, cv2.LINE_AA)
                            cv2.putText(idle, "Waiting for PocketVR Android app...", (30, 200),
                                        cv2.FONT_HERSHEY_SIMPLEX, 0.65, (200, 200, 200), 1, cv2.LINE_AA)
                            cv2.imshow("PocketVR PC Worker", idle)
                            k = cv2.waitKey(100) & 0xFF
                            if k in (ord('q'), 27):
                                break
                        continue

            t0 = time.time()
            with state.lock:
                w, h = state.target_w, state.target_h
                rot = state.rot.copy()
                cam = state.cam_frame.copy() if state.cam_frame is not None else None
                fov = state.fov_deg
                mode = state.mode
                qual = state.jpeg_quality
                addr_str = state.client_addr or ""

            if mode == 3 and sct and monitor:
                raw = np.array(sct.grab(monitor))
                frame = cv2.cvtColor(raw, cv2.COLOR_BGRA2BGR)
                frame = cv2.resize(frame, (w, h), interpolation=cv2.INTER_AREA)
            elif mode == 2:
                frame = np.zeros((h, w, 3), dtype=np.uint8)
                frame[:, :] = (28, 16, 22)
                draw_3d_grid_and_cube(frame, rot, fov, t0 - t_start, draw_floor=True)
                if sct and monitor:
                    raw = np.array(sct.grab(monitor))
                    desk = cv2.cvtColor(raw, cv2.COLOR_BGRA2BGR)
                    desk = cv2.resize(desk, (1280, 720), interpolation=cv2.INTER_AREA)
                    warp_desktop_into_3d(frame, desk, rot, fov)
            else:
                # Mode 1 (MR+3D): render crisp 3D + optional PC hands on pure black overlay (PKT_OVERLAY)
                # so the phone composites it over its own native full-HD GPU camera with zero pixelation!
                frame = np.zeros((h, w, 3), dtype=np.uint8)
                if cam is not None and mp_hands is not None:
                    rgb = cv2.cvtColor(cam, cv2.COLOR_BGR2RGB)
                    res = mp_hands.process(rgb)
                    if res.multi_hand_landmarks:
                        for lm in res.multi_hand_landmarks:
                            mp_draw.draw_landmarks(frame, lm, mp.solutions.hands.HAND_CONNECTIONS)
                draw_3d_grid_and_cube(frame, rot, fov, t0 - t_start, draw_floor=False)

            mode_names = {1: "MR+3D (HD Cam)", 2: "VR+Desktop", 3: "Direct Desktop"}
            role_tag = "LAN-Worker" if connect_mode else "PC-Server"
            cv2.putText(frame, f"{role_tag} [{mode_names.get(mode, '')}] {w}x{h} {live_fps:.0f}fps Q={qual}",
                        (16, 28), cv2.FONT_HERSHEY_SIMPLEX, 0.6, (160, 255, 220), 2, cv2.LINE_AA)

            pkt_out = PKT_OVERLAY if mode == 1 else PKT_FRAME
            ok, enc = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), qual])
            if ok and conn is not None:
                data = enc.tobytes()
                try:
                    conn.sendall(struct.pack(">BI", pkt_out, len(data)) + data)
                except OSError as e:
                    print(f"[PocketVR] Send error ({type(e).__name__}: {e})")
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
                if mode == 1 and cam is not None:
                    bg = cv2.resize(cam, (640, 360), interpolation=cv2.INTER_LINEAR)
                    ov = cv2.resize(frame, (640, 360), interpolation=cv2.INTER_LINEAR)
                    prev = np.where(ov.max(axis=2, keepdims=True) > 20, ov, bg)
                else:
                    prev = cv2.resize(frame, (640, 360), interpolation=cv2.INTER_AREA)
                cv2.putText(prev, f"Peer: {addr_str} | [1]MR [2]VR+Desk [3]Desk [R]Res [+/-]Qual [Q]Quit",
                            (10, 348), cv2.FONT_HERSHEY_SIMPLEX, 0.42, (230, 230, 230), 1, cv2.LINE_AA)
                cv2.imshow("PocketVR PC Worker", prev)
                k = cv2.waitKey(1) & 0xFF
                if k in (ord('q'), 27):
                    break
                elif k == ord('1'):
                    state.mode = 1
                elif k == ord('2'):
                    state.mode = 2
                elif k == ord('3'):
                    state.mode = 3
                elif k in (ord('+'), ord('=')):
                    state.jpeg_quality = min(95, state.jpeg_quality + 5)
                elif k == ord('-'):
                    state.jpeg_quality = max(35, state.jpeg_quality - 5)
                elif k in (ord('r'), ord('R')):
                    with state.lock:
                        if state.target_w < 1500:
                            state.target_w, state.target_h = 1600, 900
                        elif state.target_w < 1800:
                            state.target_w, state.target_h = 1920, 1080
                        else:
                            state.target_w, state.target_h = 1280, 720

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


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description="PocketVR PC Offload Worker / Server")
    ap.add_argument("--port", type=int, default=9876, help="TCP stream port (default 9876)")
    ap.add_argument("--fps", type=int, default=45, help="Target stream FPS (default 45)")
    ap.add_argument("--connect", type=str, default="", help="Connect to Phone LAN Host ('auto' or phone IP)")
    ap.add_argument("--no-preview", action="store_true", help="Disable PC preview window")
    args = ap.parse_args()
    run_worker(args.port, args.fps, not args.no_preview, args.connect.strip())
