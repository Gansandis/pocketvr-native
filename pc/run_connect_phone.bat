@echo off
title PocketVR PC Worker (Connect to Phone LAN Host)
cd /d "%~dp0"
echo Searching for Phone LAN Host on Wi-Fi (UDP 9878)...
python pocketvr_pc_server.py --connect auto --fps 45
pause
