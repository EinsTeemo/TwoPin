#!/bin/sh
# Run on the Linux server, from this folder:  sudo sh install.sh
set -eu
[ "$(id -u)" = 0 ] || { echo "Please run with sudo."; exit 1; }
command -v python3 >/dev/null || { echo "python3 is missing: apt install python3"; exit 1; }
cd "$(dirname "$0")"
install -d -m 755 /opt/twopin
install -m 644 twopin_server.py /opt/twopin/twopin_server.py
install -d -m 700 /etc/twopin
if [ ! -s /etc/twopin/token ]; then
  (umask 077; python3 -c 'import secrets; print(secrets.token_urlsafe(32))' > /etc/twopin/token)
fi
install -m 644 twopin.service /etc/systemd/system/twopin.service
systemctl daemon-reload
systemctl enable twopin.service
systemctl restart twopin.service
sleep 1
systemctl is-active --quiet twopin.service || { journalctl -u twopin -n 20 --no-pager; exit 1; }
echo "TwoPin is running on 127.0.0.1:8787."
echo "Access token for the first phone:"
cat /etc/twopin/token
