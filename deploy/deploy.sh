#!/usr/bin/env bash
# Deploy the newest image to the Droplet: copies the Compose file, Caddyfile and
# backup script, pulls ghcr.io/btmonier/movie_omnibus:latest, restarts, and
# waits for the site to answer.
#
# Usage: deploy/deploy.sh user@droplet-ip   (or set OMNIBUS_HOST)
# Run after the "Docker image" GitHub Action has finished for your commit.

set -euo pipefail

cd "$(dirname "$0")"

HOST="${1:-${OMNIBUS_HOST:-}}"
APP_DIR="/opt/movie-omnibus"
SITE_URL="https://movies.btmonier.org"

if [ -z "$HOST" ]; then
    echo "Usage: $0 user@droplet-ip (or set OMNIBUS_HOST)" >&2
    exit 1
fi

echo "[1/3] Copying config to $HOST:$APP_DIR"
scp -q docker-compose.yml Caddyfile backup.sh "$HOST:$APP_DIR/"

echo "[2/3] Pulling the image and restarting"
ssh "$HOST" "cd $APP_DIR && chmod +x backup.sh \
    && docker compose pull app caddy db \
    && docker compose up -d \
    && docker compose exec -T caddy caddy reload --config /etc/caddy/Caddyfile \
    && docker image prune -f > /dev/null"

echo "[3/3] Waiting for $SITE_URL/health"
for _ in $(seq 1 60); do
    if curl -fsS -m 5 "$SITE_URL/health" > /dev/null 2>&1; then
        echo "Deployed: $SITE_URL"
        exit 0
    fi
    sleep 2
done

echo "The site did not answer within 2 minutes. Check: ssh $HOST 'cd $APP_DIR && docker compose logs --tail 100 app'" >&2
exit 1
