#!/usr/bin/env bash
# Dump the Supabase database into ./backups, keeping 14 days of dumps.
# Optionally copies each dump to gs://$BACKUP_GCS_BUCKET/backups/.
#
# Runs nightly from the Droplet's crontab (crontab -e):
#   30 3 * * * /opt/movie-omnibus/backup.sh >> /opt/movie-omnibus/backups/backup.log 2>&1
#
# Restore a dump with:
#   pg_restore --no-owner --no-privileges --clean --if-exists -d "<connection URI>" backups/<file>.dump

set -euo pipefail

cd "$(dirname "$0")"
mkdir -p backups

echo "$(date -Is) Starting backup"
output="$(docker compose --profile backup run --rm -T --user "$(id -u):$(id -g)" backup)"
echo "$output"
dump="$(echo "$output" | sed -n 's|^Saved /backups/||p' | tail -n 1)"

bucket="$(sed -n "s/^BACKUP_GCS_BUCKET=//p" .env | tr -d "'\"" | tail -n 1)"
if [ -n "$bucket" ] && [ -n "$dump" ]; then
    docker run --rm \
        -v "$PWD/backups:/backups:ro" \
        -v "$PWD/secrets/gcs-key.json:/key.json:ro" \
        gcr.io/google.com/cloudsdktool/google-cloud-cli:slim \
        sh -c "gcloud auth activate-service-account --key-file=/key.json --quiet \
            && gcloud storage cp /backups/$dump gs://$bucket/backups/$dump"
    echo "Copied $dump to gs://$bucket/backups/"
fi

echo "$(date -Is) Backup finished"
