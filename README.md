# Canabicultarr

Keep a journal for each plant. See what needs attention today, review photos and readings, and track supplies across sites.

- **Use a browser** to open an existing installation. To run your own, [install Desktop](https://github.com/kinouzero/canabicultarr/wiki/desktop) on a computer or [start the server with Docker](#quick-start).
- **Try the native apps** to keep a journal on one device or connect to a compatible server. [Compare the modes and see the screens](https://github.com/kinouzero/canabicultarr/wiki/native-start).

**[User handbook](https://github.com/kinouzero/canabicultarr/wiki/Home)** · **[Your first plant](https://github.com/kinouzero/canabicultarr/wiki/getting-started)** · **[Administration](https://github.com/kinouzero/canabicultarr/wiki/settings)** · **[Development](https://github.com/kinouzero/canabicultarr/wiki/local-development)**

![Canabicultarr dashboard with fictional demonstration data](https://raw.githubusercontent.com/wiki/kinouzero/canabicultarr/images/dashboard.png)

Desktop installers for macOS, Windows and Debian-family Linux are built for version tags and attached to [GitHub releases](https://github.com/kinouzero/canabicultarr/releases) with SHA-256 checksums.

## Features

The web app includes the following features. You can start with manual entries and add hardware later.

| Area | Capabilities |
| --- | --- |
| Plant tracking | Individual records, strain catalog, configurable lifecycle, care history, batch actions and daily planning |
| Locations | Multiple sites, rooms and zones, with scoped access and hardware assignments |
| Monitoring | Sensor readings, compatible-channel comparisons, charts, freshness indicators and alerts |
| Integrations | Home Assistant and Homebridge imports, MQTT subscriptions, authenticated HTTP ingestion and server-side standard BLE readings |
| Device controls | Supported pump, light, socket and fan bindings, manual controls, fixed schedules and a schedule overview |
| Inventory | Seeds, fertilizer, substrate and pots, independent storage locations, consumption analysis and low-stock thresholds |
| Files | Private folders, previews, attachments and photo galleries with strain-to-plant inheritance |
| Administration | Local accounts, verified OIDC, access profiles, individual permission exceptions and notification delivery |
| Interface | English/French, responsive cards and tables, light/dark themes and configurable colors |
| Exports | On-demand CSV/PDF exports from measurement history and the culture overview |

### Screenshots

| Plant record | Measurement history |
| --- | --- |
| ![Plant details with care actions and history](https://raw.githubusercontent.com/wiki/kinouzero/canabicultarr/images/plant-record.png) | ![Measurement history with statistics and a trend chart](https://raw.githubusercontent.com/wiki/kinouzero/canabicultarr/images/measurement-history.png) |

All screenshots use fictional demonstration data. Available actions depend on permissions, lifecycle settings and connected services.

## Quick start

These steps run the web server with Docker Compose. If you already have a server address, open it and [sign in](https://github.com/kinouzero/canabicultarr/wiki/accounts).

You need Docker with the Compose plugin. For sign-in, choose either SMTP for local account activation or an OIDC provider that supplies verified identities.

Run these commands from the checkout for the version you want to install. Compose pulls the exact version from GHCR by default.

```sh
cp .env.example .env
# Set DB_PASSWORD, the public APP_URL and frontend settings in this private file.
sh scripts/bootstrap.sh
docker compose up -d
```

The container waits for the database and applies pending migrations before starting its services. Set `APP_AUTO_MIGRATE=false` only when migrations are managed separately.

Open `http://localhost:8420` unless you changed the public port. Configure SMTP for local account activation, or configure verified OIDC, then issue the first-administrator setup token:

```sh
docker compose exec app php artisan app:setup-token
```

Follow the [installation guide](https://github.com/kinouzero/canabicultarr/wiki/installation) before exposing an instance. Keep the application key and private files out of Git.

## Documentation

The **[illustrated handbook](https://github.com/kinouzero/canabicultarr/wiki/Home)** covers the interface, daily workflows, administration and troubleshooting.

- [Plants and strains](https://github.com/kinouzero/canabicultarr/wiki/plants), [lifecycle](https://github.com/kinouzero/canabicultarr/wiki/lifecycle) and [dashboard](https://github.com/kinouzero/canabicultarr/wiki/application-navigation)
- [Hardware and measurements](https://github.com/kinouzero/canabicultarr/wiki/measurements), [integrations](https://github.com/kinouzero/canabicultarr/wiki/integrations) and [alerts](https://github.com/kinouzero/canabicultarr/wiki/notifications)
- [Inventory](https://github.com/kinouzero/canabicultarr/wiki/inventory), [files and photos](https://github.com/kinouzero/canabicultarr/wiki/documents) and [accounts](https://github.com/kinouzero/canabicultarr/wiki/accounts)
- [Settings](https://github.com/kinouzero/canabicultarr/wiki/settings), [operations and backups](https://github.com/kinouzero/canabicultarr/wiki/deployment)
- [Development](https://github.com/kinouzero/canabicultarr/wiki/local-development), [architecture](https://github.com/kinouzero/canabicultarr/wiki/architecture), [API](https://github.com/kinouzero/canabicultarr/wiki/api) and [OpenAPI](https://raw.githubusercontent.com/wiki/kinouzero/canabicultarr/openapi.yaml)

## Configuration and data

- The [environment-variable reference](https://github.com/kinouzero/canabicultarr/wiki/installation#required-and-optional-variables) distinguishes required settings, optional defaults and feature-specific credentials. `.env.example` annotates each variable.
- Configure optional connections in the administrator UI or through environment variables. Environment-provided values lock the corresponding UI fields.
- Use private local storage or an S3-compatible destination for uploads. Changing the default destination does not migrate existing files.
- Back up PostgreSQL, uploaded files and the original application key together. See the [operations guide](https://github.com/kinouzero/canabicultarr/wiki/deployment).
- When the server deploys a new app build, the PWA checks for it in the background. Use **Update app** on the dashboard to switch to it.
- A paired PWA can save an encrypted copy of authorized sites, plant summaries and selected files. It can queue journal notes, planned plants, care actions and photos to send when the server is reachable. Device commands require a live connection.

## Architecture

Laravel 13 / PHP 8.5, Vue 3 / TypeScript / Naive UI, PostgreSQL 18 with TimescaleDB, and Redis. A single supervised application container runs the web interface, API and background workers. Optional RustFS supplies S3-compatible storage.

## Native previews

The [native apps](https://github.com/kinouzero/canabicultarr/wiki/native-start) share a Kotlin engine in `native/`. Preview builds and the public Desktop installer are separate products. The **Desktop** installer starts a local server and opens the web app. **Native** apps have their own interface and local storage.

| I want to… | Start here |
| --- | --- |
| Keep a journal without a server | [Android walkthrough](https://github.com/kinouzero/canabicultarr/wiki/native-clients#start-on-android) · [iPhone and iPad via TestFlight invitation](https://github.com/kinouzero/canabicultarr/wiki/native-clients#install-on-iphone-or-ipad-with-testflight) |
| Work on a Mac, Windows PC or Linux computer | [Choose a build](https://github.com/kinouzero/canabicultarr/wiki/native-clients#choose-an-installer) · [Share one site](https://github.com/kinouzero/canabicultarr/wiki/native-clients#share-a-site-journal-from-a-computer) |
| Open an existing collection | [Connect to a compatible server](https://github.com/kinouzero/canabicultarr/wiki/accounts#connect-a-native-app) · [Prepare offline access](https://github.com/kinouzero/canabicultarr/wiki/native-clients#prepare-the-workspace-for-offline-use) |
| Protect local records | [Export, verify and restore a backup](https://github.com/kinouzero/canabicultarr/wiki/native-clients#move-a-local-profile-to-another-device) |

<img src="https://raw.githubusercontent.com/wiki/kinouzero/canabicultarr/images/native-android-local-dashboard.png" width="215" alt="An Android journal with one planned plant"> <img src="https://raw.githubusercontent.com/wiki/kinouzero/canabicultarr/images/native-apple-mac-linked-plants.png" width="490" alt="Mac plant cards grouped by location in dark mode">

In [version 0.3.0](https://github.com/kinouzero/canabicultarr/releases/tag/v0.3.0), choose a `Canabicultarr-Native-` installer for Android, macOS on Apple Silicon, Windows x64, or Linux. On iPhone and iPad, use your TestFlight invitation. The five `Canabicultarr-Desktop-` installers still provide the desktop server. For server pairing, check that **My account → Security** offers **Connect native app** at the server’s HTTPS address.

Standalone mobile profiles support [manual Bluetooth readings](https://github.com/kinouzero/canabicultarr/wiki/native-clients#read-a-nearby-bluetooth-sensor). Home automation requires a computer or server. [Light](https://github.com/kinouzero/canabicultarr/wiki/measurements#measure-light-live) needs an accessible ambient light sensor.

See the [native guide](https://github.com/kinouzero/canabicultarr/wiki/native-clients) for [plant records](https://github.com/kinouzero/canabicultarr/wiki/native-clients#find-and-organize-your-plants), [stock](https://github.com/kinouzero/canabicultarr/wiki/native-clients#manage-local-inventory-on-any-device), [PDF and CSV exports](https://github.com/kinouzero/canabicultarr/wiki/native-clients#save-the-site-overview-as-pdf-or-csv) and [build instructions](https://github.com/kinouzero/canabicultarr/wiki/native-clients#build-from-source).

## Development

Clone with `git clone --recurse-submodules https://github.com/kinouzero/canabicultarr.git` so the documentation wiki is available in `docs/`. For an existing checkout, run `git submodule update --init --recursive`.

For live source updates and development dependencies, prepare the local development image and start with the development override:

```sh
sh scripts/bootstrap.sh --dev
docker compose -f compose.yaml -f compose.dev.yaml up --build --watch
```

See the [development guide](https://github.com/kinouzero/canabicultarr/wiki/local-development) for focused test commands and the configured CI workflow. Never run database-refresh tests against an instance containing real data.

The [development guide](https://github.com/kinouzero/canabicultarr/wiki/local-development#native-release-signing) explains how the release workflow builds, signs, and verifies the installers for each platform. The [TestFlight job](https://github.com/kinouzero/canabicultarr/wiki/local-development#iphone-and-ipad-preview) is separate.

## Dependencies and licensing

Naive UI is MIT-licensed and requires no account, license key or annual renewal. No UI-library secret is needed in GitHub Actions or Docker builds. Keep application credentials and populated environment files out of Git. Third-party dependencies and bundled icon assets retain their respective licenses; notices are included under [frontend/public/licenses](frontend/public/licenses).
