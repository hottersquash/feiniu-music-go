#!/usr/bin/env bash
# Run interactively as root after DNS is ready. Only this dedicated vhost is managed.
set -euo pipefail
[[ $EUID == 0 ]] || { echo 'Run using sudo.' >&2; exit 1; }
domain=fn-music.787877.xyz
base=/home/byan/feiniu-music-go
site="/etc/nginx/conf.d/$domain.conf"
web="/var/lib/acme/$domain"
marker="# Managed by feiniu-music-go ($domain)"
[[ -s $base/public/latest.json && -s $base/nginx/update.conf ]]
if [[ -e $site && $(head -n 1 "$site") != "$marker" ]]; then
    echo "Existing site $site is not managed by this script." >&2
    exit 1
fi
getent ahostsv4 "$domain" | awk '{print $1}' | sort -u | grep -Fxf <(hostname -I | tr ' ' '\n'; getent ahostsv4 787877.xyz | awk '{print $1}') >/dev/null ||
    { echo "Check DNS for $domain before retrying." >&2; exit 1; }
nginx -t
if ! command -v certbot >/dev/null; then
    apt-get update
    apt-get install certbot
fi
install -d -m 755 "$web/.well-known/acme-challenge"
work=$(mktemp -d /etc/nginx/feiniu.XXXXXXXX)
trap 'rm -rf -- "$work"' EXIT
if [[ -f $site ]]; then cp -p "$site" "$work/previous"; fi
rollback() {
    if [[ -f $work/previous ]]; then mv -f "$work/previous" "$site"; else rm -f "$site"; fi
    nginx -t && systemctl reload nginx
}
trap 'rollback' ERR
cat >"$work/http" <<HTTP
$marker
server {
    listen 80;
    server_name $domain;
    location ^~ /.well-known/acme-challenge/ { root $web; try_files \$uri =404; }
    location / { return 301 https://$domain\$request_uri; }
}
HTTP
if [[ ! -f $site ]]; then
    install -m 644 "$work/http" "$site"
    nginx -t
    systemctl reload nginx
fi
certbot certonly --webroot -w "$web" --cert-name "$domain" -d "$domain" --keep-until-expiring
cat "$work/http" "$base/nginx/update.conf" >"$work/site"
chmod 644 "$work/site"
mv -f "$work/site" "$site"
nginx -t
systemctl reload nginx
curl --noproxy '*' -fsS --max-time 10 --resolve "$domain:443:127.0.0.1" \
    "https://$domain/updates/feiniu-music-go/latest.json" | cmp - "$base/public/latest.json"
trap - ERR
install -d -m 755 /etc/letsencrypt/renewal-hooks/deploy
cat >/etc/letsencrypt/renewal-hooks/deploy/feiniu-music-go <<'HOOK'
#!/bin/sh
if [ "$RENEWED_LINEAGE" = /etc/letsencrypt/live/fn-music.787877.xyz ]; then
    nginx -t && systemctl reload nginx
fi
HOOK
chmod 755 /etc/letsencrypt/renewal-hooks/deploy/feiniu-music-go
if systemctl cat certbot.timer >/dev/null 2>&1; then systemctl enable --now certbot.timer; fi
echo "Ready: https://$domain/updates/feiniu-music-go/latest.json"
