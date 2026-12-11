#!/usr/bin/env bash
# Sets up WiZ Screen Sync as an HDMI sync box on a Raspberry Pi (Raspberry Pi OS Lite, 64-bit).
#   HDMI source -> splitter -> (TV, HDMI-to-USB dongle) -> this Pi -> bulbs over Wi-Fi/LAN
# Run once from the repo checkout:  bash pi/install.sh
# Afterwards the WebUI is at http://<pi-hostname>.local:8000 from any device on your network.
set -euo pipefail
cd "$(dirname "$0")/.."
REPO="$(pwd)"
USER_NAME="$(id -un)"
PORT="${PORT:-8000}"

echo "==> System packages"
sudo apt-get update -qq
sudo apt-get install -y -qq python3 python3-venv python3-pip v4l-utils libgl1 libglib2.0-0

echo "==> Python environment"
[ -x .venv/bin/python ] || python3 -m venv .venv
.venv/bin/pip install -q --upgrade pip
.venv/bin/pip install -q -r requirements.txt

echo "==> Camera permissions"
sudo usermod -aG video "$USER_NAME"

echo "==> Capture devices found"
v4l2-ctl --list-devices 2>/dev/null || echo "   (none yet: plug the HDMI-to-USB dongle in and re-run, or check with v4l2-ctl --list-devices)"

echo "==> systemd service"
sudo tee /etc/systemd/system/wiz-screen-sync.service >/dev/null <<UNIT
[Unit]
Description=WiZ Screen Sync (HDMI sync box)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$USER_NAME
Group=video
WorkingDirectory=$REPO
Environment=WIZSYNC_SOURCE=camera
Environment=HOST=0.0.0.0
Environment=PORT=$PORT
# Environment=WIZSYNC_CAMERA_SIZE=640x480
# Environment=WIZSYNC_CAMERA_FOURCC=MJPG
ExecStart=$REPO/run.sh
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
UNIT
sudo systemctl daemon-reload
sudo systemctl enable --now wiz-screen-sync.service

echo
echo "Done. Open http://$(hostname).local:$PORT (or http://$(hostname -I | awk '{print $1}'):$PORT)"
echo "Logs:    journalctl -u wiz-screen-sync -f"
echo "Restart: sudo systemctl restart wiz-screen-sync"
echo "Note: the video group takes effect for your shell after you log out and in; the service already has it."
