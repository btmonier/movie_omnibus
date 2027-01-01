# Deployment

How Movie Omnibus runs at https://movies.btmonier.org, and how to set it up
from scratch from a Windows PC.

```
You ──HTTPS──> Caddy ──> app (login required) ──> Postgres 18
               └──── one DigitalOcean Droplet ────────┘
                                                   └─ nightly backup ──> Google Cloud Storage
```

* **Droplet** (DigitalOcean): Docker Compose runs three containers. `caddy` is
  the only one the internet can reach, on ports 80 and 443, and gets the HTTPS
  certificate from Let's Encrypt on its own. `app` is reachable only by Caddy.
  `db` is Postgres, published on the Droplet's own loopback address (port 5433)
  so it can be reached through an SSH tunnel and no other way.
* **Google Cloud Storage**: images, as before, and a copy of each backup.
* **GitHub Actions**: every push to `master` runs the tests, builds the image,
  and publishes it as `ghcr.io/btmonier/movie_omnibus`. The image is public and
  holds no secrets.
* **Login**: one account, needing a password and a code from an authenticator
  app. The session is an encrypted, signed, `HttpOnly`/`Secure`/`SameSite=Lax`
  cookie that lasts 30 days. Each code works once. Five failed sign-ins from one
  address lock it out for 15 minutes. `/health` and `/login` are the only pages
  open without signing in, and the server won't start if a login setting is
  missing.

The files that go on the Droplet are in [`deploy/`](../deploy). Commands marked
**PC** are for PowerShell in the repo folder; **Droplet** ones are for an SSH
session.

## 1. Droplet

In the DigitalOcean control panel, create a Droplet: Ubuntu 24.04, 2 GB of
memory, in New York or Atlanta, with your SSH key (**PC**:
`Get-Content ~\.ssh\id_ed25519.pub`). Then assign it a **Reserved IP**
(Networking > Reserved IPs), which stays the same if the Droplet is ever rebuilt.
It's free while assigned.

Connect as root (`ssh root@<ip>`) and make your own user:

```bash
adduser --disabled-password --gecos "" brand
usermod -aG sudo brand
echo 'brand ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/brand && chmod 440 /etc/sudoers.d/brand
rsync --archive --chown=brand:brand ~/.ssh /home/brand
```

`sudo` asks for no password because the SSH key is the only way in, and being in
the `docker` group below already amounts to root.

**Check that `ssh brand@<ip>` works before going on.** Then, as `brand`:

```bash
# No passwords or root over SSH
sudo tee /etc/ssh/sshd_config.d/00-hardening.conf > /dev/null <<'CONF'
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
CONF
sudo sshd -t && sudo systemctl restart ssh

# Firewall: SSH and the web only
sudo ufw allow OpenSSH
sudo ufw allow 80/tcp
sudo ufw allow 443
sudo ufw --force enable

# Updates, now and automatically from here on
sudo apt-get update && sudo DEBIAN_FRONTEND=noninteractive apt-get -y full-upgrade
sudo apt-get install -y unattended-upgrades
printf 'APT::Periodic::Update-Package-Lists "1";\nAPT::Periodic::Unattended-Upgrade "1";\n' \
  | sudo tee /etc/apt/apt.conf.d/20auto-upgrades > /dev/null

# 2 GB of swap as headroom
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# Docker Engine and the Compose plugin (Docker's official install script)
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker brand    # then log out and back in

# Where the app lives
sudo mkdir -p /opt/movie-omnibus/secrets /opt/movie-omnibus/backups
sudo chown -R brand:brand /opt/movie-omnibus
chmod 700 /opt/movie-omnibus/backups
```

`sshd` uses the first value it reads for a setting, so the file name has to sort
before any the image ships with. `sudo sshd -T | grep -E 'passwordauth|permitroot'`
shows what is in force.

### Check that scraping works from here

Letterboxd and blu-ray.com sometimes block data-center addresses. **Droplet**:

```bash
UA="Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
curl -s -o /dev/null -w "letterboxd %{http_code}\n" -A "$UA" https://letterboxd.com/film/the-thing/
curl -s -o /dev/null -w "blu-ray.com %{http_code}\n" -A "$UA" https://www.blu-ray.com/
```

A `200` means scraping works. A `403` or `503` means the site is turning the
Droplet away. The rest of the app still works, and price refreshes can run from
the PC instead (see [Reaching the live database](#reaching-the-live-database)).

## 2. DNS

`btmonier.org` uses Google's nameservers (`ns-cloud-e*.googledomains.com`), so
it's managed wherever it was registered: Squarespace Domains (formerly Google
Domains) or Google Cloud DNS. Add one record:

| Type | Host     | Value           | TTL |
|------|----------|-----------------|-----|
| A    | `movies` | `<reserved IP>` | 300 |

The GitHub Pages site on `btmonier.org` and `www` is unaffected. Wait until
`Resolve-DnsName movies.btmonier.org` (**PC**) shows the IP before starting
Caddy, so it can get its certificate.

## 3. Make the secrets

**PC**:

```powershell
.\gradlew.bat -q --console=plain setupLogin
```

It asks for a username and a password of at least 12 characters, shows a key to
add to your authenticator app, checks a code from the app, and writes
`deploy/.env` with those and the generated session keys and database password.
The password is visible as you type it. Save the password **and the
authenticator key** in your password manager.

`deploy/.env` is ignored by Git. Never commit or share it.

## 4. Copy the files over

**PC**:

```powershell
scp deploy/docker-compose.yml deploy/Caddyfile deploy/backup.sh deploy/.env brand@<ip>:/opt/movie-omnibus/
scp <path to the service account key>.json brand@<ip>:/opt/movie-omnibus/secrets/gcs-key.json
```

**Droplet**:

```bash
cd /opt/movie-omnibus
chmod 600 .env && chmod +x backup.sh
# The app runs as UID 10001 inside the container
sudo chown 10001:10001 secrets/gcs-key.json && sudo chmod 400 secrets/gcs-key.json
```

## 5. Copy the data over

Do this **before the app starts for the first time**, or it creates empty tables
that the restore then collides with. Stop using the local app first: from here
on, the live site holds the real copy.

**PC**:

```powershell
pg_dump --format=custom --no-owner --no-privileges -h localhost -U postgres -d moviedb -f backups/moviedb.dump
scp backups/moviedb.dump brand@<ip>:/opt/movie-omnibus/backups/
```

**Droplet**:

```bash
cd /opt/movie-omnibus
docker compose up -d --wait db
docker compose exec -T db pg_restore --username=omnibus --dbname=moviedb \
  --no-owner --no-privileges --exit-on-error < backups/moviedb.dump
docker compose exec -T db psql -U omnibus -d moviedb -c \
  "select (select count(*) from movies) movies, (select count(*) from releases) releases,
          (select count(*) from watched_entries) watched, (select count(*) from wishlist_items) wishlist"
```

Run the same query against the local database and compare.

## 6. Start it

**Droplet**:

```bash
docker compose up -d
docker compose logs -f app   # wait for "Database initialized successfully!" and "Server is running"
```

Then check it from outside. **PC**:

```powershell
curl.exe -s https://movies.btmonier.org/health                          # {"status": "OK", ...}
curl.exe -s -o NUL -w "%{http_code}\n" https://movies.btmonier.org/api/movies   # 401
5432, 5433, 8080 | ForEach-Object { Test-NetConnection <ip> -Port $_ | Select-Object RemotePort, TcpTestSucceeded }   # all False
```

In the browser, check that signing in works, covers load, an edit saves, adding
a movie from a Letterboxd URL works, and Sign out (top right) returns to the
sign-in page. Run `sudo reboot` once and check that the site comes back by itself.

## 7. Backups

`backup.sh` writes a dump to `/opt/movie-omnibus/backups`, checks that it's
readable, deletes dumps older than 14 days, and copies it to
`gs://<BACKUP_GCS_BUCKET>/backups/`. The database lives only on the Droplet, so
that copy is what survives losing the Droplet.

In the Google Cloud console, give the service account the **Storage Object
Creator** role on the bucket. It lets the Droplet add backups but not delete or
overwrite them. A lifecycle rule on the `backups/` prefix can clear out old ones.

Run `./backup.sh` once by hand, then schedule it with `crontab -e`:

```
30 3 * * * /opt/movie-omnibus/backup.sh >> /opt/movie-omnibus/backups/backup.log 2>&1
```

### Alerts when a backup fails

`backup.sh` can report each run to [Healthchecks.io](https://healthchecks.io),
which emails you when a run fails, or when none has reported in, as when the
Droplet is down. Only the result is sent, nothing from the database or the log.

1. Make a free account there and add a check with the **Cron** schedule
   `30 3 * * *`, time zone **UTC**, and a grace time of 1 hour.
2. Copy its ping URL (`https://hc-ping.com/...`) into the Droplet's `.env`, and
   into `deploy/.env` on the PC so that copying that file over later keeps it:

   ```
   BACKUP_PING_URL=https://hc-ping.com/<id>
   ```

3. Run `./backup.sh` on the Droplet. The check should turn green.
4. To try the alert itself, open the ping URL with `/fail` on the end. An email
   should arrive. Run `./backup.sh` again to turn the check green.

With `BACKUP_PING_URL` empty there are no alerts, so look at `backup.log` or the
bucket now and then.

### Restoring

Try a dump in a scratch database first. This is also how to test backups:

```bash
cd /opt/movie-omnibus
docker compose exec -T db createdb -U omnibus restore_test
docker compose exec -T db pg_restore -U omnibus -d restore_test --no-owner --exit-on-error < backups/<file>.dump
docker compose exec -T db psql -U omnibus -d restore_test -c "select count(*) from movies"
docker compose exec -T db dropdb -U omnibus restore_test
```

To replace the live data with it. **This discards everything entered since the
dump**, so run `./backup.sh` first:

```bash
docker compose stop app
docker compose exec -T db dropdb -U omnibus moviedb
docker compose exec -T db createdb -U omnibus moviedb
docker compose exec -T db pg_restore -U omnibus -d moviedb --no-owner --exit-on-error < backups/<file>.dump
docker compose start app
```

For a lost Droplet, make a new one with steps 1 to 6, using a dump from the
bucket in step 5.

## 8. Deploying changes

1. Push to `master` and wait for the **Docker image** action to go green.
2. In Git Bash, run `deploy/deploy.sh brand@movies.btmonier.org`. It copies the
   Compose file, Caddyfile and backup script, pulls the images, restarts, and
   waits for `/health` to answer. It never touches `.env`.

**Rolling back:** every build is also tagged with its commit. Set
`OMNIBUS_TAG=sha-<first 7 characters of the commit>` in the Droplet's `.env` and
run `docker compose up -d`. Remove the line to go back to the newest. This
doesn't undo changes a newer version made to the database's tables.

## Lost phone or forgotten password

* **New phone, key saved:** add the saved key to the new authenticator app.
* **Otherwise** (**PC**), make a new login. It keeps the database password:

  ```powershell
  .\gradlew.bat -q --console=plain setupLogin --args="--replace-login"
  scp deploy/.env brand@movies.btmonier.org:/opt/movie-omnibus/
  ssh brand@movies.btmonier.org "cd /opt/movie-omnibus && docker compose up -d"
  ```

  This replaces the Droplet's `.env`, so first copy over anything you changed
  only there. It also signs out every browser.
* **Locked out by failed sign-ins:** wait 15 minutes, or run
  `docker compose restart app`.

If the SSH key is lost too, use the Droplet's web console and recovery options in
the DigitalOcean control panel.

## Reaching the live database

Leave a tunnel open in one PowerShell window. **PC**:

```powershell
ssh -N -L 5433:localhost:5433 brand@movies.btmonier.org
```

In another, point the Gradle tasks at it for that window only:

```powershell
$env:DATABASE_URL = "jdbc:postgresql://localhost:5433/moviedb"
$env:DB_USER = "omnibus"
$env:DB_PASSWORD = (Select-String '^DB_PASSWORD=(.*)' deploy/.env).Matches[0].Groups[1].Value
.\gradlew.bat refreshWishlistPrices
```

These change the live data. Never run `resetDatabase` in that window.

## Local development

`.\gradlew.bat runServer` and the `start-server` scripts still open without a
login when none is configured, against the local database. While it runs, other
devices on your network can reach it. The task sets `AUTH_DISABLED=true` unless
`auth.*` settings or `AUTH_*` variables are present. Running the server any other
way without login settings stops it with `Login settings missing`, rather than
starting it open.

To try the login locally, put the `auth.*` and `session.*` settings in
`database.properties`, plus `session.cookieSecure=false`, since plain
`http://localhost` can't carry a secure cookie.

## Troubleshooting

* **`Login settings missing`** in the app logs: that variable is missing or empty
  in `.env`.
* **Codes are always refused:** the Droplet's or phone's clock is off by more than
  30 seconds. `timedatectl` on the Droplet should say "synchronized: yes".
* **`password authentication failed`** in the app logs: `DB_PASSWORD` in `.env`
  no longer matches the database, which keeps the one it was first started with.
  To change it, run `docker compose exec db psql -U omnibus -d moviedb`, enter
  `\password`, and put the same value in `.env`.
* **No certificate / browser warning:** `movies.btmonier.org` must resolve to the
  Droplet, and ports 80 and 443 must be open. See `docker compose logs caddy`.
* **Images missing:** `docker compose logs app | grep -i gcs`. The key must be at
  `secrets/gcs-key.json`, owned by `10001`.
* **Sign out every browser:** change `SESSION_SIGN_KEY` in `.env`, then
  `docker compose up -d`.
