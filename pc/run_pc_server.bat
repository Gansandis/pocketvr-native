@echo off
title PocketVR PC Server (Wi-Fi LAN)
pushd "%~dp0"
python pocketvr_pc_server.py --fps 45
popd
pause
