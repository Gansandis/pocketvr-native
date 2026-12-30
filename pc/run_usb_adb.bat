@echo off
title PocketVR PC Server (USB Low-Latency via ADB)
pushd "%~dp0"
echo Setting up USB tunnel (adb reverse tcp:9876 tcp:9876)...
adb reverse tcp:9876 tcp:9876
python pocketvr_pc_server.py --fps 60
popd
pause
