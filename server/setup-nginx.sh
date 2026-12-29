#!/bin/sh
# Setup of TwoPin behind an nginx that already serves other sites (needs certbot).
# Run on the server:  sudo sh setup-nginx.sh loc.example.com [other-site.example.com]
# Run it again to update an existing installation. The access token stays the same.
# Expects nginx's default site in /var/www/html, which certbot uses to prove the domain is yours.
# Adds one nginx file and edits no others. If the other site stops answering as before, it is undone.
set -eu
D=${1:-}
OTHER=${2:-}
CONF=/etc/nginx/conf.d/$D.conf
fail() { echo "STOPPED: $1"; exit 1; }
other() {
  [ -n "$OTHER" ] || { echo "not checked"; return; }
  curl -sk -o /dev/null -m 15 -w '%{http_code}' --resolve "$OTHER:443:127.0.0.1" "https://$OTHER/" || true
}

[ "$(id -u)" = 0 ] || fail "please run with sudo"
case "$D" in ""|*[!a-z0-9.-]*) fail "give the domain, for example: sudo sh setup-nginx.sh loc.example.com" ;; esac
cd "$(dirname "$0")"
nginx -t 2>/dev/null || fail "the existing nginx configuration already has an error; nothing was changed"
if ! systemctl is-active --quiet twopin && ss -tln | grep -q ':8787 '; then fail "port 8787 is in use by another program; nothing was changed"; fi
BEFORE=$(other)
echo "Other site before the setup: $BEFORE"

echo "== 1/3 TwoPin service"
sh install.sh >/dev/null || fail "the TwoPin service did not start (see: journalctl -u twopin)"
curl -fsS -m 5 http://127.0.0.1:8787/health >/dev/null || fail "the TwoPin service does not answer"

echo "== 2/3 Certificate"
certbot certonly --webroot -w /var/www/html -d "$D" --non-interactive --keep-until-expiring \
  --deploy-hook "systemctl reload nginx" || fail "no certificate; nginx was not changed"

echo "== 3/3 nginx"
NEW=yes
[ ! -e "$CONF" ] || NEW=no
[ ! -e "$CONF" ] || cp -p "$CONF" /root/twopin-nginx.bak
# certbot's own TLS settings are used if they are there.
TLS=/etc/letsencrypt/options-ssl-nginx.conf
DH=/etc/letsencrypt/ssl-dhparams.pem
SKIP=
[ -e "$TLS" ] || SKIP="$SKIP;\\#$TLS#d"
[ -e "$DH" ] || SKIP="$SKIP;\\#$DH#d"
sed "s/@DOMAIN@/$D/g$SKIP" > "$CONF" <<'N'
# TwoPin location relay
server {
    listen 443 ssl http2;
    listen [::]:443 ssl http2;
    server_name @DOMAIN@;
    ssl_certificate /etc/letsencrypt/live/@DOMAIN@/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/@DOMAIN@/privkey.pem;
    include /etc/letsencrypt/options-ssl-nginx.conf;
    ssl_dhparam /etc/letsencrypt/ssl-dhparams.pem;
    access_log off;
    client_max_body_size 8k;
    location / {
        proxy_pass http://127.0.0.1:8787;
    }
    # Encrypted photos. They are passed on directly, so that nginx does not park them on the disk.
    location /v1/file/ {
        client_max_body_size 9m;
        proxy_request_buffering off;
        proxy_buffering off;
        proxy_pass http://127.0.0.1:8787;
    }
}
server {
    listen 80;
    listen [::]:80;
    server_name @DOMAIN@;
    access_log off;
    location /.well-known/acme-challenge/ {
        root /var/www/html;
    }
    location / {
        return 301 https://$host$request_uri;
    }
}
N
undo() {
  if [ -e /root/twopin-nginx.bak ]; then mv /root/twopin-nginx.bak "$CONF"; else rm -f "$CONF"; fi
  nginx -t 2>/dev/null && systemctl reload nginx
  fail "$1; the nginx change was undone"
}
nginx -t || undo "nginx rejected the new file"
systemctl reload nginx || undo "nginx could not reload"
sleep 2
AFTER=$(other)
[ "$AFTER" = "$BEFORE" ] || undo "$OTHER answered $AFTER instead of $BEFORE"
curl -fsS -m 10 --resolve "$D:443:127.0.0.1" "https://$D/health" >/dev/null || undo "https://$D does not answer"
rm -f /root/twopin-nginx.bak

echo
echo "DONE. https://$D works. Other site after the setup: $AFTER"
[ "$NEW" = yes ] || exit 0
echo "Access token for the first phone (keep it private):"
cat /etc/twopin/token
