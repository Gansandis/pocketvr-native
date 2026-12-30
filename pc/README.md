# PocketVR (v4.0-pc)

Turn your Android phone into a mixed-reality headset — **runs standalone on the phone OR offloads VR/MR rendering to your PC and streams full-screen back to the phone**.

## Modes

### 1. Standalone Phone Mode (Native Android, OpenGL ES 2)
- Back-camera passthrough with floating visionOS/Quest-style glass windows.
- Offline MediaPipe hand tracking (`hand_landmarker.task`) + optical-flow tracking between frames.
- VR Box / Cardboard split-screen stereo with lens distortion, chromatic aberration fix, and eye shift.
- Floating Browser (up to 3 windows), Thai/English Keyboard, Gallery/360°/Cinema, Voice ("เฮ้ พ็อกเก็ต"), Shizuku real Android apps, and built-in 3D games (FPS Gun, Sword 3D, Fruit Slicing).

### 2. PC Offload VR Streaming Mode (`NvPcLink` + `pc/pocketvr_pc_server.py`)
- **Phone → PC:** Sends 60 Hz head-tracking rotation matrix (`POSE`) and optional rear-camera frames (`CAM`), while pausing heavy local MediaPipe inference so the phone stays cool.
- **PC → Phone:** Renders VR/MR frames on the PC and streams them full-screen back to PocketVR (stereo split & VR Box lens warp apply automatically on the phone).
- **3 Live PC Modes** (switch with `1`, `2`, `3` on the PC):
  1. `MR + 3D Room`: Phone camera passthrough + 3D objects + optional PC-side MediaPipe hand tracking.
  2. `3D VR Space + Floating PC Desktop`: Live PC screen floating in a 3D head-tracked VR room.
  3. `Direct PC Desktop Mirror`: Ultra-low-latency PC screen stream.

## Quick Start (PC Server)
```bash
cd pc
pip install -r requirements.txt
python pocketvr_pc_server.py
```
- **Wi-Fi LAN:** Start `pc/run_pc_server.bat` on Windows, then enable **PC Link** in PocketVR (Tools menu or Settings → PC Link). The phone auto-discovers the PC over UDP 9877.
- **USB Cable (Lowest Latency):** Run `pc/run_usb_adb.bat` (runs `adb reverse tcp:9876 tcp:9876`) and switch **วิธีเชื่อมคอม** to **สาย USB** in Settings → PC Link.

## Build (GitHub Actions)
Push changes to `main` and `.github/workflows/build.yml` builds `PocketVR.apk` automatically via Gradle 8.7.
