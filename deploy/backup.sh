#!/usr/bin/env bash
# Dump the database into ./backups, keeping 14 days of dumps, and copy each one
# to gs://$BACKUP_GCS_BUCKET/backups/ when that is set in .env. Exits non-zero
# if either part fails.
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
trap 'rm -f "$partial"' EXIT

echo "$(date -Is) Starting backup"
docker compose exec -T db pg_dump --format=custom --no-owner --no-privileges \
    --username=omnibus --dbname=moviedb > "$partial"
# Read it all the way through, so a dump that was cut short is never kept
docker compose exec -T db pg_restore --file=/dev/null < "$partial"
mv "$partial" "backups/$dump"
echo "Saved backups/$dump ($(du -h "backups/$dump" | cut -f1))"

# Only after a good dump, so failing backups never age out the last good one
find backups -name 'moviedb_*.dump' -mtime +14 -delete

bucket="$(sed -n "s/^BACKUP_GCS_BUCKET=//p" .env | tr -d "'\"\r" | tail -n 1)"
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

echo "$(date -Is) Backup finished"
