#!/usr/bin/env bash
# Dump the database into ./backups, keeping 14 days of dumps, and copy each one
# to gs://$BACKUP_GCS_BUCKET/backups/ when that is set in .env. Exits non-zero
# if either part fails, and reports each run to $BACKUP_PING_URL when that is set,
# so a run that fails or never happens sends an alert.
#
# Runs nightly from the Droplet's crontab (crontab -e):
#   30 3 * * * /opt/movie-omnibus/backup.sh >> /opt/movie-omnibus/backups/backup.log 2>&1
#
# To restore a dump, see "Restoring" in docs/DEPLOYMENT.md.

set -euo pipefail
umask 077

cd "$(dirname "$0")"
mkdir -p backups

dump="moviedb_$(date +%Y%m%d_%H%M%S).dump"
partial="backups/$dump.partial"
finished=""

# The value of a line in .env, without quotes or a CR
setting() {
    sed -n "s/^$1=//p" .env | tr -d "'\"\r" | tail -n 1
}

ping_url="$(setting BACKUP_PING_URL)"

# Pings only say whether the backup worked; one that can't be sent doesn't fail it
on_exit() {
    rm -f "$partial"
    if [ -n "$ping_url" ]; then
        local url="${ping_url%/}"
        [ -n "$finished" ] || url="$url/fail"
        curl -fsS -m 10 --retry 3 -o /dev/null "$url" \
            || echo "Could not report this run to BACKUP_PING_URL" >&2
    fi
}
trap on_exit EXIT

echo "$(date -Is) Starting backup"
docker compose exec -T db pg_dump --format=custom --no-owner --no-privileges \
    --username=omnibus --dbname=moviedb > "$partial"
# Read it all the way through, so a dump that was cut short is never kept
docker compose exec -T db pg_restore --file=/dev/null < "$partial"
mv "$partial" "backups/$dump"
echo "Saved backups/$dump ($(du -h "backups/$dump" | cut -f1))"

# Only after a good dump, so failing backups never age out the last good one
find backups -name 'moviedb_*.dump' -mtime +14 -delete

bucket="$(setting BACKUP_GCS_BUCKET)"
if [ -n "$bucket" ]; then
    # Root because the key is readable only by the app's user, and stdin because a
    # streamed upload needs no permission beyond creating the object
    docker run --rm -i --user 0 \
        -v "$PWD/secrets/gcs-key.json:/key.json:ro" \
        gcr.io/google.com/cloudsdktool/google-cloud-cli:slim \
        sh -c "gcloud auth activate-service-account --key-file=/key.json --quiet \
            && gcloud storage cp - 'gs://$bucket/backups/$dump'" < "backups/$dump"
    echo "Copied $dump to gs://$bucket/backups/"
fi

finished=1
echo "$(date -Is) Backup finished"
