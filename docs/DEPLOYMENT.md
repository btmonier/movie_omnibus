# Deployment

How Movie Omnibus runs at https://movies.btmonier.org, and how to set it up
from scratch.

```
Browser ──HTTPS──> Caddy ──http──> app (Ktor) ──> Supabase Postgres
                   └─ DigitalOcean Droplet ─┘ └──> Google Cloud Storage (image URLs)
```

* **Droplet** (DigitalOcean): Docker Compose runs two containers. `caddy` is the
  only thing listening on ports 80 and 443 and gets the HTTPS certificate from
  Let's Encrypt on its own. `app` is the server image, reachable only by Caddy.
* **Supabase** (free tier): only the PostgreSQL database. Its Data API is
  switched off.
* **Google Cloud Storage**: images, as before. The server signs URLs with the
  service account key.
* **GitHub Actions**: every push to `master` runs the tests, builds the image,
  and publishes it as `ghcr.io/btmonier/movie_omnibus`.
  [`deploy/deploy.sh`](../deploy/deploy.sh) pulls it onto the Droplet.
* **Login**: one account, set in the environment. The session is an encrypted,
  signed, `HttpOnly`/`Secure`/`SameSite=Lax` cookie that lasts 30 days. Five
  failed sign-ins from one address lock it out for 15 minutes. `/health` and
  `/login` are the only pages open without signing in.

The files that go on the Droplet are in [`deploy/`](../deploy).

## 1. Make the login secrets

On your Mac, in the repo:

```bash
./gradlew -q hashPassword          # prints the bcrypt hash for AUTH_PASSWORD_HASH
openssl rand -hex 32               # SESSION_SIGN_KEY
openssl rand -hex 16               # SESSION_ENCRYPT_KEY (must be exactly 16 bytes)
```

`hashPassword` can't hide what you type when run through Gradle. To keep the
password off the screen, use `htpasswd -nBC 12 ""`, which is built into macOS,
and drop the leading `:` from its output.

Pick a long password (12 characters minimum). Changing either session key later
signs out every browser.

## 2. Supabase database

1. Create a project in the region nearest the Droplet. For a New York or
   Atlanta Droplet, pick an East US region. Save the database password.
2. **Switch off the Data API** (Project Settings > Data API, or Integrations >
   Data API). The app creates its tables in the `public` schema without
   row-level security. With the Data API on, anyone with the project's anon key
   could read and write them over REST.
3. Open **Connect** and copy the **Session pooler** details. The direct
   connection is IPv6-only, and the Droplet connects over IPv4.
   * host: `aws-0-<region>.pooler.supabase.com`, port `5432`, database `postgres`
   * user: `postgres.<project-ref>`, not plain `postgres`
4. Check the Postgres major version (Project Settings > Infrastructure) and use
   client tools of that version below, for example `brew install postgresql@17`.
5. Copy the data over **before the server connects to Supabase for the first
   time**. Otherwise the server creates empty tables first. On the machine with
   your current database:

   ```bash
   pg_dump --format=custom --no-owner --no-privileges \
     --host=localhost --username=postgres --dbname=moviedb --file=moviedb.dump

   PGSSLMODE=require PGPASSWORD='<supabase db password>' pg_restore \
     --no-owner --no-privileges \
     --host=aws-0-<region>.pooler.supabase.com --port=5432 \
     --username=postgres.<project-ref> --dbname=postgres moviedb.dump
   ```

6. Compare row counts between the two databases:

   ```bash
   psql -h localhost -U postgres -d moviedb -c \
     "select (select count(*) from movies) movies, (select count(*) from releases) releases,
             (select count(*) from watched_entries) watched, (select count(*) from wishlist_items) wishlist"
   # then the same query against Supabase, with the host and user from step 3
   ```

7. Optional: point a local `database.properties` at Supabase (see
   [`database.properties.example`](../database.properties.example)) and run
   `./gradlew runServer` once. The startup migrations should finish without
   errors.

The free tier pauses a project after 7 days without activity and has no
downloadable backups. The server's 12-hour wishlist price refresh and the
nightly backup (step 7) both connect regularly. If the project ever does pause,
resume it from the dashboard.

## 3. Droplet

Ubuntu 24.04. Log in as root the first time, then switch to your own user.

```bash
# As root: a sudo user that logs in with your SSH key
adduser brand
usermod -aG sudo brand
rsync --archive --chown=brand:brand ~/.ssh /home/brand
```

Check that `ssh brand@<droplet-ip>` works before going on. Then, as `brand`:

```bash
# No passwords or root over SSH
sudo tee /etc/ssh/sshd_config.d/99-hardening.conf > /dev/null <<'EOF'
PasswordAuthentication no
PermitRootLogin no
EOF
sudo systemctl restart ssh

# Firewall: SSH and the web only
sudo ufw allow OpenSSH
sudo ufw allow 80/tcp
sudo ufw allow 443
sudo ufw enable

# Security updates install themselves
sudo apt update && sudo apt full-upgrade -y
sudo apt install -y unattended-upgrades
sudo dpkg-reconfigure -plow unattended-upgrades

# 2 GB of swap as headroom for the JVM
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# Docker Engine and the Compose plugin (Docker's official install script)
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker brand    # then log out and back in

# Where the app lives
sudo mkdir -p /opt/movie-omnibus/secrets /opt/movie-omnibus/backups
sudo chown -R brand:brand /opt/movie-omnibus
```

In the DigitalOcean control panel, assign a **Reserved IP** to the Droplet
(Networking > Reserved IPs). It's free while assigned, and it keeps the address
the same if the Droplet is ever rebuilt. Use it in the DNS step.

### Check that scraping works from here

Letterboxd and blu-ray.com sometimes block data-center addresses. From the
Droplet:

```bash
UA="Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
curl -s -o /dev/null -w "letterboxd %{http_code}\n" -A "$UA" https://letterboxd.com/film/the-thing/
curl -s -o /dev/null -w "blu-ray.com %{http_code}\n" -A "$UA" https://www.blu-ray.com/
```

A `200` means scraping works. A `403` or `503` means the site is turning the
Droplet away. Everything else in the app still works. You can still add
movies and refresh prices by running the Gradle tasks (`scrapeLetterboxd`,
`refreshWishlistPrices`, and so on) on your Mac with `database.properties`
pointed at Supabase.

## 4. DNS

`btmonier.org` uses Google's nameservers (`ns-cloud-e*.googledomains.com`). It's
managed wherever you registered it: Squarespace Domains (formerly Google
Domains) or Google Cloud DNS. Add one record:

| Type | Host     | Value         | TTL |
|------|----------|---------------|-----|
| A    | `movies` | `<reserved IP>` | 300 |

The GitHub Pages site on `btmonier.org` and `www` is unaffected. Wait until
`dig +short movies.btmonier.org` prints the IP before the first start, so
Caddy can get its certificate.

## 5. Configure and start

From the repo on your Mac:

```bash
scp deploy/docker-compose.yml deploy/Caddyfile deploy/backup.sh deploy/.env.example \
  brand@<ip>:/opt/movie-omnibus/
scp path/to/service-account-key.json brand@<ip>:/opt/movie-omnibus/secrets/gcs-key.json
```

On the Droplet:

```bash
cd /opt/movie-omnibus
cp .env.example .env && chmod 600 .env
nano .env    # database, login secrets from step 1, GCS bucket
chmod +x backup.sh

# The app runs as UID 10001 inside the container
sudo chown 10001:10001 secrets/gcs-key.json && sudo chmod 400 secrets/gcs-key.json
```

In `.env`, wrap any value containing `$` in single quotes. That always includes
the password hash, and may include the database password.

The first push to `master` after these changes publishes the image. GHCR
images start out private, so either:

* sign the Droplet in with a classic personal access token that has only
  `read:packages`: `docker login ghcr.io -u btmonier`, or
* make the package public (GitHub > your profile > Packages >
  movie_omnibus > Package settings). The image contains no secrets.

Then start it up:

```bash
docker compose up -d
docker compose logs -f app   # wait for "Database initialized successfully!" and "Server is running"
```

Open https://movies.btmonier.org. You should land on the sign-in page.

## 6. Deploying changes

1. Push to `master`.
2. Wait for the **Docker image** action to go green.
3. Run `deploy/deploy.sh brand@<ip>`, or set `OMNIBUS_HOST=brand@<ip>` and
   run it without arguments. It copies the Compose file, Caddyfile and backup
   script, pulls the new image, restarts, and waits for `/health` to answer.

## 7. Backups

`backup.sh` writes a `pg_dump` of the Supabase database to
`/opt/movie-omnibus/backups` and deletes dumps older than 14 days. Run it once
by hand, then schedule it with `crontab -e`:

```
30 3 * * * /opt/movie-omnibus/backup.sh >> /opt/movie-omnibus/backups/backup.log 2>&1
```

A copy off the Droplet is worth keeping. Either pull the dumps to your Mac now
and then:

```bash
rsync -av brand@<ip>:/opt/movie-omnibus/backups/ ~/movie-omnibus-backups/
```

or set `BACKUP_GCS_BUCKET` in `.env`, and give the service account the
**Storage Object Creator** role on that bucket. Each dump is then also copied to
`gs://<bucket>/backups/`.

To restore:

```bash
pg_restore --no-owner --no-privileges --clean --if-exists \
  --host=aws-0-<region>.pooler.supabase.com --username=postgres.<project-ref> \
  --dbname=postgres backups/moviedb_<timestamp>.dump
```

If Supabase moves to a newer Postgres major version, bump the `backup` service's
`postgres:17` image in `docker-compose.yml` to match.

## 8. Checks after deploying

```bash
curl -s https://movies.btmonier.org/health                       # {"status": "OK", ...}
curl -s -o /dev/null -w "%{http_code}\n" https://movies.btmonier.org/api/movies   # 401
curl -s -o /dev/null -w "%{http_code} %{redirect_url}\n" https://movies.btmonier.org/   # 302 .../login
nc -vz -w 3 <ip> 8080                                            # must fail: the app port is closed
```

In the browser, check that:

* signing in works, and a wrong password shows an error,
* the movie list loads with its cover images,
* adding a movie from a Letterboxd URL works,
* a wishlist price refresh works,
* Sign out (top right) returns you to the sign-in page.

## Local development

`./gradlew runServer` and the `start-server` scripts still open without a login
when none is configured. The task sets `AUTH_DISABLED=true` unless `auth.*`
settings or `AUTH_*` variables are present. Running the server any other way
without login settings stops it with `Login settings missing`, rather than
starting it open.

To try the login locally, put the `auth.*` and `session.*` settings in
`database.properties`, plus `session.cookieSecure=false`, since plain
`http://localhost` can't carry a secure cookie.

## Troubleshooting

* **`Login settings missing`** in the app logs: a login variable is missing or
  empty in `.env`.
* **`Tenant or user not found`**: `DB_USER` must be `postgres.<project-ref>`
  when using the pooler.
* **Connection timeouts to Supabase**: use the Session pooler host. The direct
  `db.<ref>.supabase.co` host is IPv6-only. Also check whether the project is
  paused.
* **No certificate / browser warning**: `movies.btmonier.org` must resolve to
  the Droplet, and ports 80 and 443 must be open. See
  `docker compose logs caddy`.
* **Images missing**: `docker compose logs app | grep -i gcs`. The key must be
  at `secrets/gcs-key.json`, owned by `10001`.
* **Sign out every browser**: change `SESSION_SIGN_KEY` in `.env`, then
  `docker compose up -d`.
