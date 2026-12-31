#!/usr/bin/env python3
"""
PocketVR v5.0 — PC Offload Spatial OS (Liquid Glass UI + MR Desktop + Frosted Glass Hands)

Runs the PocketVR spatial OS, MR Desktop, and AI Hand Tracking on your PC, and streams
crisp HD/FHD frames + transparent MR overlays back to PocketVR on Android over Wi-Fi / Hotspot / USB.

Two connection roles (same low-latency TCP 9876 protocol):
  1) LAN Worker Mode (--connect auto|<phone_ip>)  [Recommended — wireless, bypasses PC Firewall]:
       Connects to Phone LAN Host (:9876), auto-discovering via UDP 9878 or Hotspot Default Gateway.
  2) PC Server Mode (default):
       Listens on TCP 9876 and broadcasts on UDP 9877 for the phone to connect.

Live Hotkeys (click the PC preview window):
  [1] MR Desktop (Floating Liquid Glass PC screen over phone's native 1080p HD camera)
  [2] VR Space   (Dark spatial grid room + Floating Liquid Glass PC Desktop)
  [3] Full Desk  (Direct full-screen PC Desktop mirror)
  [4] MR 3D      (Interactive 3D cube in real room)
  [H] Hand Style (Glass Rim -> Real Hand Cutout -> Off)
  [C] Recenter   (Snap floating windows in front of your current head view)
  [S] Desk Size  (Medium -> Large -> Cinema)
  [D] Toggle Liquid Glass Dock
  [R] Resolution (1280x720 -> 1600x900 -> 1920x1080)
  [+/-] Quality  (35..95)
  [Q] Quit
"""

import argparse
import ctypes
import json
import math
import re
import socket
import struct
import subprocess
import sys
import threading
import time
from typing import List, Optional, Tuple

import cv2
import numpy as np

try:
    import mss
    HAS_MSS = True
except Exception:
    HAS_MSS = False

try:
    import mediapipe as mp
    HAS_MP = hasattr(mp, "solutions") and hasattr(mp.solutions, "hands")
except Exception:
    HAS_MP = False

PKT_POSE = 0x01
PKT_CAM = 0x02
PKT_META = 0x03
PKT_FRAME = 0x10
PKT_OVERLAY = 0x11
PKT_HANDS = 0x12

PC_DISCOVERY_PORT = 9877
PHONE_HOST_DISCOVERY_PORT = 9878

# Windows mouse control via ctypes (zero extra deps)
IS_WIN = sys.platform.startswith("win")
if IS_WIN:
    _user32 = ctypes.windll.user32
    _MOUSEEVENTF_LEFTDOWN = 0x0002
    _MOUSEEVENTF_LEFTUP = 0x0004
else:
    _user32 = None


def win_move_mouse(nx: float, ny: float, mon: dict):
    if not IS_WIN or _user32 is None or mon is None:
        return
    x = int(mon["left"] + max(0.0, min(1.0, nx)) * mon["width"])
    y = int(mon["top"] + max(0.0, min(1.0, ny)) * mon["height"])
    _user32.SetCursorPos(x, y)


def win_click_mouse():
    if not IS_WIN or _user32 is None:
        return
    _user32.mouse_event(_MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
    _user32.mouse_event(_MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)


class SharedState:
    def __init__(self):
        self.lock = threading.Lock()
        self.rot = np.eye(4, dtype=np.float32)
        self.yaw_offset = 0.0
        self.recenter_req = False
        self.pose_ts = 0.0

        self.cam_frame: Optional[np.ndarray] = None
        self.cam_seq = 0
        self.cam_ts = 0.0

        # Async PC MediaPipe hand results: list of (21, 3) float32 arrays in [0..1]
        self.hands_lm: List[np.ndarray] = []
        self.hands_ts = 0.0
        self.pinch_active = False
        self.pinch_prev = False
        self.pointer_uv: Optional[Tuple[float, float]] = None  # normalized screen [0..1, 0..1]

        self.target_w = 1600
        self.target_h = 900
        self.fov_deg = 80.0
        self.mode = 1               # 1=MR Desktop, 2=VR Space+Desk, 3=Full Desk, 4=MR 3D
        self.hand_style = 1         # 1=Liquid Glass Rim, 2=Real Hand Cutout, 0=Off
        self.desk_size_idx = 1      # 0=Medium, 1=Large, 2=Cinema
        self.show_dock = True
        self.jpeg_quality = 88

        self.connected = False
        self.client_addr = None
        self.active_conn = None
        self.discovered_phone_ip = ""
        self.discovered_phone_port = 9876
        self.running = True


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
    """Return candidate Default Gateway IPv4s (e.g. Android Mobile Hotspot IP) when UDP broadcast is blocked."""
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
    """Dedicated background thread for PC MediaPipe Hands so render loop stays 45-60 fps."""
    if not HAS_MP:
        return
    try:
        mp_hands = mp.solutions.hands.Hands(
            static_image_mode=False,
            max_num_hands=2,
            model_complexity=0,
            min_detection_confidence=0.5,
            min_tracking_confidence=0.5,
        )
    except Exception:
        return

    last_seq = -1
    try:
        while state.running:
            with state.lock:
                seq = state.cam_seq
                cam = state.cam_frame.copy() if (state.cam_frame is not None and seq != last_seq and state.hand_style != 0) else None
            if cam is None:
                time.sleep(0.012)
                continue
            last_seq = seq
            rgb = cv2.cvtColor(cam, cv2.COLOR_BGR2RGB)
            res = mp_hands.process(rgb)
            lms = []
            pinch = False
            ptr = None
            if res.multi_hand_landmarks:
                for hlm in res.multi_hand_landmarks:
                    arr = np.array([[lm.x, lm.y, lm.z] for lm in hlm.landmark], dtype=np.float32)
                    lms.append(arr)
                # Use first hand index tip (8) & thumb tip (4) for pointer + pinch click
                h0 = lms[0]
                ix, iy = float(h0[8, 0]), float(h0[8, 1])
                tx, ty = float(h0[4, 0]), float(h0[4, 1])
                wx, wy = float(h0[0, 0]), float(h0[0, 1])
                mx, my = float(h0[9, 0]), float(h0[9, 1])
                hand_sz = max(0.05, math.hypot(mx - wx, my - wy))
                dist = math.hypot(ix - tx, iy - ty)
                pinch = (dist / hand_sz) < 0.34
                ptr = (0.65 * ix + 0.35 * tx, 0.65 * iy + 0.35 * ty)
            with state.lock:
                state.hands_lm = lms
                state.hands_ts = time.time()
                state.pinch_active = pinch
                state.pointer_uv = ptr
    finally:
        mp_hands.close()


# ---- 3D Projection & Camera Helpers ----

def apply_yaw_offset(rot4: np.ndarray, yaw_rad: float) -> np.ndarray:
    if abs(yaw_rad) < 1e-5:
        return rot4
    c, s = math.cos(yaw_rad), math.sin(yaw_rad)
    ry = np.array([
        [c, 0, s, 0],
        [0, 1, 0, 0],
        [-s, 0, c, 0],
        [0, 0, 0, 1],
    ], dtype=np.float32)
    return ry @ rot4


def extract_current_yaw(rot4: np.ndarray) -> float:
    # Forward camera axis in world space
    R = rot4[:3, :3]
    fwd = np.array([0.0, 0.0, -1.0], dtype=np.float32) @ R.T
    return math.atan2(float(fwd[0]), float(-fwd[2]))


def project_3d(pts_world: np.ndarray, rot4: np.ndarray, w: int, h: int, fov_deg: float):
    R = rot4[:3, :3]
    cam = pts_world @ R
    f = (w * 0.5) / math.tan(math.radians(max(40.0, min(120.0, fov_deg)) * 0.5))
    z = cam[:, 2]
    valid = z < -0.15
    u = (cam[:, 0] / np.where(valid, -z, 1.0)) * f + w * 0.5
    v = (-cam[:, 1] / np.where(valid, -z, 1.0)) * f + h * 0.5
    return u, v, valid


# ---- Liquid Glass UI Drawing Helpers (Fast & Crisp) ----

def make_rounded_mask(w: int, h: int, r: int) -> np.ndarray:
    mask = np.zeros((h, w), dtype=np.uint8)
    r = max(1, min(r, w // 2, h // 2))
    cv2.rectangle(mask, (r, 0), (w - r, h), 255, -1)
    cv2.rectangle(mask, (0, r), (w, h - r), 255, -1)
    cv2.circle(mask, (r, r), r, 255, -1, cv2.LINE_AA)
    cv2.circle(mask, (w - r - 1, r), r, 255, -1, cv2.LINE_AA)
    cv2.circle(mask, (r, h - r - 1), r, 255, -1, cv2.LINE_AA)
    cv2.circle(mask, (w - r - 1, h - r - 1), r, 255, -1, cv2.LINE_AA)
    return mask


def draw_rounded_rect_border(img: np.ndarray, x0: int, y0: int, x1: int, y1: int, r: int, color, thickness: int = 2):
    r = max(1, min(r, (x1 - x0) // 2, (y1 - y0) // 2))
    cv2.line(img, (x0 + r, y0), (x1 - r, y0), color, thickness, cv2.LINE_AA)
    cv2.line(img, (x0 + r, y1), (x1 - r, y1), color, thickness, cv2.LINE_AA)
    cv2.line(img, (x0, y0 + r), (x0, y1 - r), color, thickness, cv2.LINE_AA)
    cv2.line(img, (x1, y0 + r), (x1, y1 - r), color, thickness, cv2.LINE_AA)
    cv2.ellipse(img, (x0 + r, y0 + r), (r, r), 180, 0, 90, color, thickness, cv2.LINE_AA)
    cv2.ellipse(img, (x1 - r, y0 + r), (r, r), 270, 0, 90, color, thickness, cv2.LINE_AA)
    cv2.ellipse(img, (x0 + r, y1 - r), (r, r), 90, 0, 90, color, thickness, cv2.LINE_AA)
    cv2.ellipse(img, (x1 - r, y1 - r), (r, r), 0, 0, 90, color, thickness, cv2.LINE_AA)


def build_liquid_glass_desktop_card(desktop_bgr: np.ndarray, title_text: str) -> np.ndarray:
    """Wrap raw PC desktop capture inside an Apple VisionOS / Liquid Glass rounded bezel."""
    dh, dw = desktop_bgr.shape[:2]
    pad_top = 42
    pad_side = 12
    pad_bot = 24
    cw = dw + pad_side * 2
    ch = dh + pad_top + pad_bot

    card = np.zeros((ch, cw, 3), dtype=np.uint8)
    # Frosted dark-slate glass base (RGB >= 22 so PKT_OVERLAY never keys it out!)
    card[:, :] = (36, 28, 24)
    # Subtle top specular gradient sheen
    grad = np.linspace(26, 0, pad_top, dtype=np.uint8)[:, None, None]
    card[:pad_top, :] = np.clip(card[:pad_top, :].astype(np.int16) + grad, 0, 255).astype(np.uint8)

    # Clamp dark pixels inside desktop to >= (14, 16, 20) so dark-mode apps stay 100% opaque in MR Overlay!
    desk_safe = np.maximum(desktop_bgr, np.array([20, 16, 14], dtype=np.uint8))
    card[pad_top:pad_top + dh, pad_side:pad_side + dw] = desk_safe

    # Top glass window controls (macOS/VisionOS dots + crisp title)
    cv2.circle(card, (28, 21), 6, (95, 95, 245), -1, cv2.LINE_AA)
    cv2.circle(card, (48, 21), 6, (85, 205, 250), -1, cv2.LINE_AA)
    cv2.circle(card, (68, 21), 6, (115, 225, 130), -1, cv2.LINE_AA)
    cv2.putText(card, title_text, (92, 27), cv2.FONT_HERSHEY_SIMPLEX, 0.56, (235, 242, 255), 1, cv2.LINE_AA)

    # Bottom VisionOS-style pill grab handle
    hx0, hx1 = cw // 2 - 70, cw // 2 + 70
    hy = ch - 11
    cv2.line(card, (hx0, hy), (hx1, hy), (200, 215, 235), 5, cv2.LINE_AA)

    # Rounded mask & crisp specular Liquid Glass rim
    mask = make_rounded_mask(cw, ch, 24)
    card[mask == 0] = (0, 0, 0)
    draw_rounded_rect_border(card, 1, 1, cw - 2, ch - 2, 24, (235, 245, 255), 2)
    draw_rounded_rect_border(card, 3, 3, cw - 4, ch - 4, 22, (125, 155, 185), 1)
    return card


def warp_card_into_3d(canvas: np.ndarray, card: np.ndarray, rot4: np.ndarray, fov_deg: float,
                      half_w: float, half_h: float, dist_z: float, y_off: float = 0.08):
    """Project a Liquid Glass card into 3D space and return its screen-space quad + inverse homography."""
    h, w = canvas.shape[:2]
    corners = np.array([
        [-half_w, y_off + half_h, -dist_z],
        [half_w, y_off + half_h, -dist_z],
        [half_w, y_off - half_h, -dist_z],
        [-half_w, y_off - half_h, -dist_z],
    ], dtype=np.float32)
    u, v, valid = project_3d(corners, rot4, w, h, fov_deg)
    if not np.all(valid):
        return None
    dst = np.stack([u, v], axis=1).astype(np.float32)
    ch, cw = card.shape[:2]
    src = np.array([[0, 0], [cw, 0], [cw, ch], [0, ch]], dtype=np.float32)
    H_mat = cv2.getPerspectiveTransform(src, dst)
    warped = cv2.warpPerspective(card, H_mat, (w, h), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=(0, 0, 0))
    # Composite non-black pixels from warped rounded card
    nz = warped.max(axis=2) > 4
    canvas[nz] = warped[nz]
    return dst, np.linalg.inv(H_mat), (cw, ch)


def render_liquid_glass_dock(w: int, h: int, state: SharedState, hover_idx: int) -> Tuple[np.ndarray, List[Tuple[int, int, int, int]]]:
    """Render a sleek VisionOS Liquid Glass floating dock bar at bottom-center."""
    hand_labels = {1: "Hand:Glass", 2: "Hand:Real", 0: "Hand:Off"}
    items = [
        ("MR Desk", state.mode == 1),
        ("VR Space", state.mode == 2),
        ("Full Desk", state.mode == 3),
        (hand_labels.get(state.hand_style, "Hand"), state.hand_style != 0),
        ("Recenter", False),
    ]
    btn_w, btn_h, gap = 128, 44, 10
    pad_x, pad_y = 14, 10
    dock_w = len(items) * btn_w + (len(items) - 1) * gap + pad_x * 2
    dock_h = btn_h + pad_y * 2

    dock = np.zeros((dock_h, dock_w, 3), dtype=np.uint8)
    dock[:, :] = (46, 36, 30)  # frosted dark glass (safe above overlay key)
    # Subtle top glass reflection bar
    dock[:dock_h // 2, :] = np.clip(dock[:dock_h // 2, :].astype(np.int16) + 12, 0, 255).astype(np.uint8)

    rects = []
    dx0 = (w - dock_w) // 2
    dy0 = h - dock_h - 22

    for i, (label, active) in enumerate(items):
        bx0 = pad_x + i * (btn_w + gap)
        by0 = pad_y
        bx1 = bx0 + btn_w
        by1 = by0 + btn_h
        is_hov = (i == hover_idx)

        bmask = make_rounded_mask(btn_w, btn_h, 18)
        sub = dock[by0:by1, bx0:bx1]
        if active:
            fill = np.array([150, 95, 45], dtype=np.uint8)  # luminous liquid-blue pill
        elif is_hov:
            fill = np.array([92, 76, 62], dtype=np.uint8)
        else:
            fill = np.array([62, 50, 44], dtype=np.uint8)
        sub[bmask > 0] = fill
        border_col = (255, 250, 240) if (active or is_hov) else (155, 175, 200)
        draw_rounded_rect_border(dock, bx0, by0, bx1 - 1, by1 - 1, 18, border_col, 2 if (active or is_hov) else 1)

        (tw, th), _ = cv2.getTextSize(label, cv2.FONT_HERSHEY_SIMPLEX, 0.52, 1)
        tx = bx0 + (btn_w - tw) // 2
        ty = by0 + (btn_h + th) // 2 - 2
        cv2.putText(dock, label, (tx, ty), cv2.FONT_HERSHEY_SIMPLEX, 0.52, (245, 250, 255), 1, cv2.LINE_AA)
        rects.append((dx0 + bx0, dy0 + by0, dx0 + bx1, dy0 + by1))

    dmask = make_rounded_mask(dock_w, dock_h, 28)
    dock[dmask == 0] = (0, 0, 0)
    draw_rounded_rect_border(dock, 1, 1, dock_w - 2, dock_h - 2, 28, (230, 242, 255), 2)
    return dock, rects


# ---- Liquid Glass Hand Silhouette Renderer (Matches Ref Images 1000485140 & 1000486578) ----

FINGER_CHAINS = [
    (0, 1, 2, 3, 4),      # thumb
    (5, 6, 7, 8),         # index
    (9, 10, 11, 12),      # middle
    (13, 14, 15, 16),     # ring
    (17, 18, 19, 20),     # pinky
]


def build_smooth_hand_mask(lm: np.ndarray, w: int, h: int) -> Tuple[np.ndarray, Tuple[int, int, int, int]]:
    """Build an organic smooth hand silhouette mask from 21 MediaPipe landmarks."""
    pts = np.stack([lm[:, 0] * w, lm[:, 1] * h], axis=1).astype(np.float32)
    hand_px = max(24.0, float(np.linalg.norm(pts[9] - pts[0])))
    r_finger = max(5, int(hand_px * 0.115))
    r_thumb = max(6, int(hand_px * 0.135))

    pad = int(hand_px * 0.45)
    x0 = max(0, int(np.min(pts[:, 0])) - pad)
    y0 = max(0, int(np.min(pts[:, 1])) - pad)
    x1 = min(w, int(np.max(pts[:, 0])) + pad)
    y1 = min(h, int(np.max(pts[:, 1])) + pad)
    bw, bh = max(8, x1 - x0), max(8, y1 - y0)

    mask = np.zeros((bh, bw), dtype=np.uint8)
    lpts = pts - np.array([x0, y0], dtype=np.float32)

    # Palm polygon (wrist -> thumb CMC/MCP -> index/middle/ring/pinky MCP)
    palm_idx = [0, 1, 2, 5, 9, 13, 17]
    palm_poly = lpts[palm_idx].astype(np.int32)
    cv2.fillConvexPoly(mask, palm_poly, 255, cv2.LINE_AA)

    # Thumb web fill
    web_poly = lpts[[1, 2, 5, 0]].astype(np.int32)
    cv2.fillConvexPoly(mask, web_poly, 255, cv2.LINE_AA)

    # Smooth tapered finger capsules
    for fi, chain in enumerate(FINGER_CHAINS):
        base_r = r_thumb if fi == 0 else r_finger
        for j in range(len(chain) - 1):
            p0 = tuple(lpts[chain[j]].astype(int))
            p1 = tuple(lpts[chain[j + 1]].astype(int))
            t = j / max(1, len(chain) - 1)
            thick = max(4, int(base_r * 2.0 * (1.0 - 0.25 * t)))
            cv2.line(mask, p0, p1, 255, thick, cv2.LINE_AA)
            cv2.circle(mask, p1, max(3, thick // 2), 255, -1, cv2.LINE_AA)

    # Smooth organic silhouette (morphological close + light Gaussian)
    k = max(3, int(hand_px * 0.08) | 1)
    kern = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k))
    mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kern)
    mask = cv2.GaussianBlur(mask, (7, 7), 0)
    _, mask_bin = cv2.threshold(mask, 110, 255, cv2.THRESH_BINARY)
    return mask_bin, (x0, y0, x1, y1)


def draw_liquid_glass_hands(canvas: np.ndarray, hands_lm: List[np.ndarray], hand_style: int,
                            cam_frame: Optional[np.ndarray], pinch_active: bool):
    """Draw Frosted Liquid Glass Rim Hands (style 1) or Real Hand Cutout (style 2) ON TOP of floating windows."""
    if hand_style == 0 or not hands_lm:
        return
    h, w = canvas.shape[:2]
    cam_resized = None
    if hand_style == 2 and cam_frame is not None:
        cam_resized = cv2.resize(cam_frame, (w, h), interpolation=cv2.INTER_LINEAR)

    for lm in hands_lm:
        mask_bin, (x0, y0, x1, y1) = build_smooth_hand_mask(lm, w, h)
        roi = canvas[y0:y1, x0:x1]
        if roi.size == 0:
            continue

        # Soft wrist fade gradient so the hand dissolves cleanly at the bottom wrist like the reference images
        bh, bw = mask_bin.shape[:2]
        wrist_y = int(lm[0, 1] * h) - y0
        mid_y = int(lm[9, 1] * h) - y0
        fade = np.ones((bh, bw), dtype=np.float32)
        if wrist_y > mid_y + 10:
            yy = np.arange(bh, dtype=np.float32)[:, None]
            fade = np.clip((wrist_y + 18.0 - yy) / max(24.0, (wrist_y - mid_y) * 0.45), 0.15, 1.0)
            fade = np.broadcast_to(fade, (bh, bw))

        if hand_style == 2 and cam_resized is not None:
            # Style 2: Real Hand Cutout in front of MR Desktop (matches ref 1000485141.png)
            cam_roi = np.maximum(cam_resized[y0:y1, x0:x1], np.array([20, 16, 14], dtype=np.uint8))
            alpha = (cv2.GaussianBlur(mask_bin, (5, 5), 0).astype(np.float32) / 255.0) * fade
            a3 = alpha[:, :, None]
            roi[:] = np.clip(cam_roi * a3 + roi * (1.0 - a3), 0, 255).astype(np.uint8)
        else:
            # Style 1: Liquid Glass Frosted Rim Hand (matches refs 1000485140.png & 1000486578.png)
            # 1) Translucent frosted glass interior over the window underneath
            fill_a = (mask_bin.astype(np.float32) / 255.0) * 0.24 * fade
            glass_tint = np.array([225, 212, 198], dtype=np.float32)  # cool silver-white glass
            # Keep slight floor where canvas is empty so frosted hand stays visible over native HD camera too
            base_bg = np.maximum(roi.astype(np.float32), np.array([24.0, 22.0, 20.0], dtype=np.float32))
            blended = base_bg * (1.0 - fill_a[:, :, None]) + glass_tint * fill_a[:, :, None]
            inside = mask_bin > 0
            roi[inside] = np.clip(blended[inside], 0, 255).astype(np.uint8)

            # 2) Crisp glowing white-frost rim outline + soft outer Fresnel halo
            contours, _ = cv2.findContours(mask_bin, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
            if contours:
                glow = np.zeros((bh, bw), dtype=np.uint8)
                cv2.drawContours(glow, contours, -1, 255, 4, cv2.LINE_AA)
                glow_blur = cv2.GaussianBlur(glow, (9, 9), 0).astype(np.float32) / 255.0
                rim_a = glow_blur * 0.48 * fade
                rim_col = np.array([255, 248, 235], dtype=np.float32)
                roi[:] = np.clip(roi.astype(np.float32) * (1.0 - rim_a[:, :, None]) + rim_col * rim_a[:, :, None], 0, 255).astype(np.uint8)
                # Razor-crisp 2px white liquid-glass contour
                cv2.drawContours(roi, contours, -1, (250, 248, 245), 2, cv2.LINE_AA)

        # Subtle glowing pinch ring at index/thumb tip
        ix, iy = int(lm[8, 0] * w), int(lm[8, 1] * h)
        if pinch_active:
            cv2.circle(canvas, (ix, iy), 11, (255, 230, 120), 2, cv2.LINE_AA)
            cv2.circle(canvas, (ix, iy), 5, (255, 255, 255), -1, cv2.LINE_AA)
        else:
            cv2.circle(canvas, (ix, iy), 6, (235, 245, 255), 1, cv2.LINE_AA)


def draw_vr_grid(img: np.ndarray, rot4: np.ndarray, fov_deg: float):
    """Dark spatial VR grid room (matches reference 1000486578.png)."""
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


def draw_3d_cube(img: np.ndarray, rot4: np.ndarray, fov_deg: float, t_sec: float):
    h, w = img.shape[:2]
    s = 0.28
    verts = np.array([
        [-s, -s, -s], [s, -s, -s], [s, s, -s], [-s, s, -s],
        [-s, -s, s], [s, -s, s], [s, s, s], [-s, s, s],
    ], dtype=np.float32)
    ang = t_sec * 0.9
    ca, sa = math.cos(ang), math.sin(ang)
    ry = np.array([[ca, 0, sa], [0, 1, 0], [-sa, 0, ca]], dtype=np.float32)
    verts = verts @ ry.T + np.array([0.0, 0.05, -1.85], dtype=np.float32)
    u, v, ok = project_3d(verts, rot4, w, h, fov_deg)
    edges = [(0, 1), (1, 2), (2, 3), (3, 0), (4, 5), (5, 6), (6, 7), (7, 4), (0, 4), (1, 5), (2, 6), (3, 7)]
    for a, b in edges:
        if ok[a] and ok[b]:
            cv2.line(img, (int(u[a]), int(v[a])), (int(u[b]), int(v[b])), (255, 225, 110), 2, cv2.LINE_AA)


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
                        state.yaw_offset = -extract_current_yaw(mat)
                        state.recenter_req = False
            elif pkt_type == PKT_CAM:
                arr = np.frombuffer(payload, dtype=np.uint8)
                frame = cv2.imdecode(arr, cv2.IMREAD_COLOR)
                if frame is not None:
                    with state.lock:
                        state.cam_frame = frame
                        state.cam_seq += 1
                        state.cam_ts = time.time()
            elif pkt_type == PKT_META:
                try:
                    meta = json.loads(payload.decode("utf-8"))
                    with state.lock:
                        state.target_w = max(640, min(1920, int(meta.get("w", 1600))))
                        state.target_h = max(360, min(1080, int(meta.get("h", 900))))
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
        print(f"[PocketVR v5.0 Worker] Connect-to-Phone LAN Host (target={connect_target}, UDP {PHONE_HOST_DISCOVERY_PORT})")
    else:
        threading.Thread(target=pc_discovery_broadcaster, args=(state, port), daemon=True).start()
        print(f"[PocketVR v5.0 Server] Listening on TCP {port} (UDP {PC_DISCOVERY_PORT})")

    if HAS_MP:
        threading.Thread(target=hand_worker_loop, args=(state,), daemon=True).start()

    sct = (mss.MSS() if hasattr(mss, "MSS") else mss.mss()) if HAS_MSS else None
    monitor = sct.monitors[1] if sct and len(sct.monitors) > 1 else (sct.monitors[0] if sct else None)

    print(f"[PocketVR v5.0] MR Desktop (mss): {'ON' if HAS_MSS else 'OFF'} | Liquid Glass Hands (mediapipe): {'ON' if HAS_MP else 'OFF (run: python -m pip install mediapipe)'}")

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
    desk_sizes = [(0.92, 0.54, 1.95), (1.18, 0.68, 1.85), (1.50, 0.86, 1.80)]  # Medium / Large / Cinema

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
                            print(f"[PocketVR v5.0 Worker] Connected to Phone LAN Host: {host_ip}:{host_port}")
                            threading.Thread(target=rx_loop, args=(conn, state), daemon=True).start()
                            break
                        except OSError:
                            pass
                    if conn is not None:
                        continue
                    if show_preview:
                        idle = np.zeros((360, 640, 3), dtype=np.uint8)
                        cv2.putText(idle, "PocketVR v5.0 Liquid Glass OS (Worker)", (24, 145),
                                    cv2.FONT_HERSHEY_SIMPLEX, 0.76, (180, 235, 255), 2, cv2.LINE_AA)
                        msg = "Searching for Phone LAN Host (Wi-Fi / Hotspot)..." if not host_ip else f"Connecting to {host_ip}:{host_port}..."
                        cv2.putText(idle, msg, (24, 195),
                                    cv2.FONT_HERSHEY_SIMPLEX, 0.58, (210, 220, 235), 1, cv2.LINE_AA)
                        cv2.imshow("PocketVR v5.0 Liquid OS", idle)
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
                        print(f"[PocketVR v5.0 Server] Phone connected: {addr[0]}")
                        threading.Thread(target=rx_loop, args=(conn, state), daemon=True).start()
                    except socket.timeout:
                        if show_preview:
                            idle = np.zeros((360, 640, 3), dtype=np.uint8)
                            cv2.putText(idle, f"PocketVR v5.0 Liquid Glass Server (:{port})", (24, 150),
                                        cv2.FONT_HERSHEY_SIMPLEX, 0.75, (255, 225, 130), 2, cv2.LINE_AA)
                            cv2.putText(idle, "Waiting for PocketVR Android app...", (24, 200),
                                        cv2.FONT_HERSHEY_SIMPLEX, 0.62, (200, 210, 225), 1, cv2.LINE_AA)
                            cv2.imshow("PocketVR v5.0 Liquid OS", idle)
                            k = cv2.waitKey(100) & 0xFF
                            if k in (ord('q'), 27):
                                break
                        continue

            t0 = time.time()
            with state.lock:
                w, h = state.target_w, state.target_h
                rot_raw = state.rot.copy()
                yaw_off = state.yaw_offset
                cam = state.cam_frame.copy() if state.cam_frame is not None else None
                hands_lm = [a.copy() for a in state.hands_lm] if (time.time() - state.hands_ts < 0.35) else []
                pinch_now = state.pinch_active
                ptr_uv = state.pointer_uv
                fov = state.fov_deg
                mode = state.mode
                hand_style = state.hand_style
                desk_sz_idx = state.desk_size_idx
                show_dock = state.show_dock
                qual = state.jpeg_quality
                addr_str = state.client_addr or ""

            rot = apply_yaw_offset(rot_raw, yaw_off)
            pinch_click = pinch_now and not state.pinch_prev
            state.pinch_prev = pinch_now

            desk_hit_info = None
            if mode == 3 and sct and monitor:
                raw = np.array(sct.grab(monitor))
                frame = cv2.cvtColor(raw, cv2.COLOR_BGRA2BGR)
                frame = cv2.resize(frame, (w, h), interpolation=cv2.INTER_AREA)
            elif mode in (1, 2):
                frame = np.zeros((h, w, 3), dtype=np.uint8)
                if mode == 2:
                    frame[:, :] = (24, 22, 26)
                    draw_vr_grid(frame, rot, fov)
                if sct and monitor:
                    raw = np.array(sct.grab(monitor))
                    desk = cv2.cvtColor(raw, cv2.COLOR_BGRA2BGR)
                    desk = cv2.resize(desk, (1280, 720), interpolation=cv2.INTER_AREA)
                    title = f"MR Desktop  •  {w}x{h}  •  {live_fps:.0f} fps"
                    card = build_liquid_glass_desktop_card(desk, title)
                    hw, hh, dz = desk_sizes[desk_sz_idx % len(desk_sizes)]
                    desk_hit_info = warp_card_into_3d(frame, card, rot, fov, hw, hh, dz, y_off=0.06)
            else:
                # Mode 4: MR 3D Cube over native HD camera
                frame = np.zeros((h, w, 3), dtype=np.uint8)
                draw_3d_cube(frame, rot, fov, t0 - t_start)

            # Pointer interaction with Liquid Glass Dock & MR Desktop
            hover_dock = -1
            ptr_px = (int(ptr_uv[0] * w), int(ptr_uv[1] * h)) if ptr_uv is not None else None

            if show_dock and mode != 3:
                dock_img, dock_rects = render_liquid_glass_dock(w, h, state, -1)
                if ptr_px is not None:
                    for idx, (rx0, ry0, rx1, ry1) in enumerate(dock_rects):
                        if rx0 <= ptr_px[0] <= rx1 and ry0 <= ptr_px[1] <= ry1:
                            hover_dock = idx
                            break
                    if hover_dock >= 0:
                        dock_img, dock_rects = render_liquid_glass_dock(w, h, state, hover_dock)
                        if pinch_click:
                            with state.lock:
                                if hover_dock == 0:
                                    state.mode = 1
                                elif hover_dock == 1:
                                    state.mode = 2
                                elif hover_dock == 2:
                                    state.mode = 3
                                elif hover_dock == 3:
                                    state.hand_style = (state.hand_style + 1) % 3
                                elif hover_dock == 4:
                                    state.recenter_req = True
                dh, dw = dock_img.shape[:2]
                dx0 = (w - dw) // 2
                dy0 = h - dh - 22
                roi_d = frame[dy0:dy0 + dh, dx0:dx0 + dw]
                nz_d = dock_img.max(axis=2) > 4
                roi_d[nz_d] = dock_img[nz_d]

            # If pointing at MR Desktop (and not hovering dock), control Windows mouse!
            if ptr_px is not None and hover_dock < 0 and desk_hit_info is not None and monitor is not None:
                _, H_inv, (cw, ch) = desk_hit_info
                pt_h = H_inv @ np.array([ptr_px[0], ptr_px[1], 1.0], dtype=np.float32)
                if abs(pt_h[2]) > 1e-5:
                    cx, cy = pt_h[0] / pt_h[2], pt_h[1] / pt_h[2]
                    if 12 <= cx <= cw - 12 and 42 <= cy <= ch - 24:
                        nx = (cx - 12.0) / max(1.0, cw - 24.0)
                        ny = (cy - 42.0) / max(1.0, ch - 66.0)
                        win_move_mouse(nx, ny, monitor)
                        if pinch_click:
                            win_click_mouse()

            # Render Liquid Glass / Real Hand Silhouette ON TOP of floating windows (hand occlusion!)
            draw_liquid_glass_hands(frame, hands_lm, hand_style, cam, pinch_now)

            pkt_out = PKT_OVERLAY if mode in (1, 4) else PKT_FRAME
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
                if mode in (1, 4) and cam is not None:
                    bg = cv2.resize(cam, (640, 360), interpolation=cv2.INTER_LINEAR)
                    ov = cv2.resize(frame, (640, 360), interpolation=cv2.INTER_AREA)
                    prev = np.where(ov.max(axis=2, keepdims=True) > 12, ov, bg)
                else:
                    prev = cv2.resize(frame, (640, 360), interpolation=cv2.INTER_AREA)
                cv2.putText(prev, f"v5.0 {w}x{h} {live_fps:.0f}fps Q={qual} | [1]MR-Desk [2]VR [3]Full [H]Hand [C]Center [S]Size [R]Res",
                            (8, 350), cv2.FONT_HERSHEY_SIMPLEX, 0.36, (235, 245, 255), 1, cv2.LINE_AA)
                cv2.imshow("PocketVR v5.0 Liquid OS", prev)
                k = cv2.waitKey(1) & 0xFF
                if k in (ord('q'), 27):
                    break
                elif k == ord('1'):
                    state.mode = 1
                elif k == ord('2'):
                    state.mode = 2
                elif k == ord('3'):
                    state.mode = 3
                elif k == ord('4'):
                    state.mode = 4
                elif k in (ord('h'), ord('H')):
                    state.hand_style = (state.hand_style + 1) % 3
                elif k in (ord('c'), ord('C')):
                    state.recenter_req = True
                elif k in (ord('s'), ord('S')):
                    state.desk_size_idx = (state.desk_size_idx + 1) % 3
                elif k in (ord('d'), ord('D')):
                    state.show_dock = not state.show_dock
                elif k in (ord('+'), ord('=')):
                    state.jpeg_quality = min(95, state.jpeg_quality + 5)
                elif k == ord('-'):
                    state.jpeg_quality = max(40, state.jpeg_quality - 5)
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


def main():
    ap = argparse.ArgumentParser(description="PocketVR v5.0 Liquid Glass Spatial OS & MR Desktop")
    ap.add_argument("--port", type=int, default=9876, help="TCP port (default 9876)")
    ap.add_argument("--fps", type=int, default=45, help="Target stream FPS (default 45)")
    ap.add_argument("--connect", type=str, default="", help="LAN Worker mode: 'auto' or phone IP")
    ap.add_argument("--no-preview", action="store_true", help="Headless mode")
    args = ap.parse_args()
    run_worker(args.port, args.fps, not args.no_preview, args.connect.strip())


if __name__ == "__main__":
    main()
