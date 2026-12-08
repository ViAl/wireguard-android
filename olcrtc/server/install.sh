#!/bin/bash
# Installs Jazz room rotation, the in-tunnel subscription and the canary watchdog on an olcrtc
# exit node. Run as root from this directory. Expects /etc/olcrtc/olcrtc.env with CLIENT_ID, KEY,
# DNS (and optionally JAZZ_ROOM to keep the current room) and the olcrtc binary in /usr/local/bin.
set -euo pipefail
cd "$(dirname "$0")"

[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }
[ -f /etc/olcrtc/olcrtc.env ] || { echo "/etc/olcrtc/olcrtc.env is missing" >&2; exit 1; }
[ -x /usr/local/bin/olcrtc ] || { echo "/usr/local/bin/olcrtc is missing" >&2; exit 1; }

install -m 755 olcrtc-rotate olcrtc-watchdog /usr/local/sbin/
install -m 644 systemd/*.service systemd/*.timer /etc/systemd/system/

if [ ! -f /etc/olcrtc/rotate.conf ]; then
	install -m 600 /dev/null /etc/olcrtc/rotate.conf
	cat > /etc/olcrtc/rotate.conf <<EOF
# olcrtc-rotate / olcrtc-watchdog settings
BIN=/usr/local/bin/olcrtc
# How long a replaced room stays up so connected phones can move to the new one
# (keep it below the 1 h minimum rotation interval: only two slots exist).
GRACE=40m
# Rotations closer together than this are skipped (timer reloads, reboots, manual runs).
MIN_INTERVAL=50m
# How often connected phones re-read the subscription (through the tunnel).
REFRESH=5m
# Uploads the encrypted beacon (path as \$1) to public mirrors for phones that were offline.
BEACON_PUSH=
# Public URLs of the beacon, "|"-separated, put into the link printed by "olcrtc-rotate share".
BEACON_URLS=
SUB_PORT=8899
SUB_TOKEN=$(head -c 18 /dev/urandom | base64 | tr '+/' '-_')
SUB_NAME=olcrtc
CANARY_PORT=18808
EOF
fi

systemctl daemon-reload
# The single-room unit from the first deployment is replaced by the rotation slots.
systemctl disable --now olcrtc-jazz-srv 2>/dev/null || true

systemctl enable --now olcrtc-sub
/usr/local/sbin/olcrtc-rotate init
systemctl enable olcrtc-jazz@a olcrtc-jazz@b
systemctl enable --now olcrtc-canary olcrtc-watchdog.timer olcrtc-rotate.timer

/usr/local/sbin/olcrtc-rotate status
echo
echo "Import this link in the app (it carries the in-tunnel subscription URL):"
/usr/local/sbin/olcrtc-rotate share
