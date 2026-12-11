# Movie Omnibus

A Kotlin Multiplatform application for managing your movie collection with Letterboxd integration.

## Quick Start

**Requirements:** Java 21+, PostgreSQL

```bash
# Setup database (see docs/database_setup.md)
cp database.properties.example database.properties
# Edit database.properties with your credentials
```

If you prefer to not run from Gradle (`./gradlew`) directly, startup scripts are
available:

| Platform                    | Launcher              |
|-----------------------------|-----------------------|
| Windows                     | `start-server.bat` (double-click or run it) |
| macOS / Linux / Git Bash    | `./start-server.sh`   |

Each script builds the frontend bundle, starts the web server, and opens
http://localhost:8080 in your browser once the server is ready. Press Ctrl+C in the
window to stop the server. PostgreSQL must already be running.

To run the steps by hand instead:

```bash
./gradlew jsBrowserDevelopmentWebpack
./gradlew runServer
```

## Features

* Add, edit, delete movies with full metadata
* Auto-fetch movie data from Letterboxd URLs
* Track physical media - VHS, DVD, Blu-ray, 4K, and Digital
* Browse by release to see which films are on each box set, and enter a box set once instead of once per film
* Log viewings with dates, ratings, and notes
* Search and filter by title, genre, country, media type
* Get random unwatched movie suggestions with filters!
  + Heavily inspired by Goodbyte's [Watchlist Picker](https://watchlistpicker.com/)


## Gradle Tasks

| Task                                                   | Description                     |
|--------------------------------------------------------|---------------------------------|
| `./gradlew runServer`                                  | Start the web server            |
| `./gradlew jsBrowserDevelopmentWebpack`                | Build frontend                  |
| `./gradlew listMovies`                                 | List all movie titles           |
| `./gradlew compareData --args="--input file.json"`     | Compare database with JSON file |
| `./gradlew migrateData --args="--input file.json"`     | Import JSON to database         |
| `./gradlew scrapeLetterboxd --args="--input file.csv"` | Bulk scrape from CSV            |
| `./gradlew -q hashPassword`                            | Make the login password hash    |
| `./gradlew test`                                       | Run tests                       |

## Documentation

- [Database Setup](docs/database_setup.md): PostgreSQL setup, API reference
- [Web Viewer](docs/web_viewer.md): Frontend architecture
- [CLI Utilities](docs/cli_utilities.md): Command-line tools
- [Deployment](docs/DEPLOYMENT.md): Running online at movies.btmonier.org (DigitalOcean Droplet, Supabase, login)

## Tech Stack

* Kotlin Multiplatform
* Ktor
* Exposed
* PostgreSQL
* kotlinx.html
* JSoup

## Disclaimer

This is intended for educational and personal use only. I made this in order to get a better understanding
of PostgreSQL, REST APIs, and Kotlin Multiplatform
