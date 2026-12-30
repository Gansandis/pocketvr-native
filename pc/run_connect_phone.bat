@echo off
title PocketVR PC Worker (Connect to Phone LAN Host)
pushd "%~dp0"
echo Searching for Phone LAN Host on Wi-Fi / Hotspot (UDP 9878 + Gateway)...
python pocketvr_pc_server.py --connect auto --fps 45
popd
pause
