# Privacy

**English** | [Українська](PRIVACY.uk.md)

BYD Collector is local-first. It does not automatically send vehicle telemetry, databases, diagnostics, screenshots, crash reports, or usage analytics to the developer.

## Data stored on the device

Main collection stores raw vehicle readings, Chinese field names and descriptions, timestamps, quality and failure metadata, and derived vehicle-state history in app-private SQLite databases.

**Stopping both collectors still allows enabled features to read vehicle data.** The status cards can refresh while the car is on. Trip history and Telegram use a separate private database, `bydcollector_business.db`, to process vehicle readings, timestamps, data quality, energy calculations and pending events. Records can include precise location when available. Use `Options` → `Shutdown` to stop background work until you reopen the app.

The private `bydcollector_telegram.db` stores notification state, outgoing messages and delivery records. For accepted bot commands it also stores the command type, update ID, time, a hashed reference to the token and chat, and any saved template or prepared reply. Archiving either telemetry database preserves pending messages. If Collector cannot verify a migration from older storage, it pauses delivery and retries recovery.

When trip history is enabled (the default), a separate app-private `bydcollector_trips.db` stores session times, SOC/distance/energy summaries, received Android GPS route points, speed/consumption values, trust/quality metadata, and explicit location gaps. Location collection starts only after Android location permission is granted. Rejected fixes can remain as local diagnostics, but they are excluded from derived routes, current location, MQTT/InfluxDB location export, and Telegram.

To recover interrupted reports, Collector can retain the power-off time, available trip metrics and last trusted position even with trip history disabled. It keeps pending trip records until the next processing step accepts them. Telegram settings determine which events can produce notifications. Older events for which Collector cannot establish whether Telegram was enabled are kept separately and do not trigger automatic messages.

At the start of a main session, the collector can read BYD's `/storage/emulated/0/energydata/EC_database.db` (or its `/sdcard` equivalent) when that file and Android all-files access are available. It opens only those known paths read-only and imports energy-consumption rows such as trip timestamps, duration, distance, electricity, and fuel fields into its private database. It does not modify the BYD-owned source database.

The optional `All data` collector reads a much broader read-only FID catalogue. Successful values can include vehicle identifiers, configuration and state fields, precise location coordinates, and other values whose meaning has not been confirmed. A field name does not prove that a returned value is valid or correctly decoded.

Operational events and retry or delivery state for enabled integrations are also stored locally. Existing application events are continuously mirrored—not telemetry samples—to an app-private JSONL journal with one active file plus three 2 MiB rotations (8 MiB maximum). There is no separate Journal UI. Full-system logcat recording starts only when the user explicitly starts it under `Options -> Keep alive`; it uses authorized local ADB, is capped at eight 16 MiB segments (128 MiB total), and can contain system messages and data from unrelated processes, not only BYD Collector.

## Network connections

### GitHub updates

Automatic update checking is enabled by default and can be disabled in `Options`. A check requests the latest release metadata from `api.github.com` with the `BYDCollector-UpdateCheck` user agent. It does not attach vehicle telemetry, databases, logs, credentials, or screenshots. GitHub still receives normal connection metadata such as the public IP address and request headers.

An APK is downloaded from the project's GitHub Releases only after the user accepts an available update.

### MQTT and Home Assistant

MQTT is disabled until configured and enabled by the user. It sends selected normalized current-state fields and Home Assistant discovery messages to the broker specified by the user.

Precise location is excluded unless the ordinary MQTT `location` category is enabled; that category is off by default.

The direct MQTT transport uses plain `tcp://` without TLS. MQTT credentials and payloads can therefore be visible to the local network or intermediaries; use a trusted network/broker or the optional Tailscale transport described below.

### InfluxDB

InfluxDB export is disabled until configured and enabled by the user. It sends selected normalized history, timestamps, field names, values, and tags to the endpoint specified by the user.

Precise location history is excluded unless the ordinary InfluxDB `location` category is enabled; that category is off by default.

The direct InfluxDB v1 transport uses plain `http://` without TLS. InfluxDB credentials and telemetry can therefore be visible to the local network or intermediaries; use a trusted network/endpoint or the optional Tailscale transport described below.

### Optional Tailscale transport

`Use Tailscale Serve` is off by default. When enabled, Collector runs an outgoing Tailscale node for MQTT/InfluxDB only. Tailscale coordination/relay infrastructure receives the connection and node/account metadata needed for this service. The tailnet connection encrypts integration traffic; the receiving server still receives its ordinary credentials and telemetry. An onward subnet-router-to-server connection is outside that encryption. Collector does not publish an incoming Serve/Funnel endpoint or change Android VPN routing.

Node authorization is stored encrypted in the runtime application's private, backup-excluded directory, with its key protected by Android Keystore. Turning the switch off keeps authorization; clearing runtime app data or uninstalling removes the local copy, while removing the node from Tailscale is managed in your account. Login links and transport credentials are not added to diagnostics. The embedded client's automatic diagnostic log upload is disabled.

### Telegram

Telegram and `Bot commands` are off by default. Collector uses the Telegram Bot API over HTTPS for messages you choose to send, including connection tests, automatic notifications and replies to enabled commands. Depending on your settings and templates, reports can include vehicle status, trip times, distances, energy use and location.

With `Bot commands` enabled, Collector retrieves incoming messages for your bot through `getUpdates`. Telegram can return messages from other chats. Collector checks the text, sender, chat and message time. It accepts enabled commands only from a person whose sender ID and private chat ID both match the configured Chat ID. It ignores other requests and leaves existing webhooks unchanged. Commands read available data and cannot control the car.

`Send location` is off by default for automatic trip summaries. If enabled, navigation links contain the last trusted coordinates. The separate `/location` command can return that position and its observation time even if automatic location sharing is off. It uses Google Maps if you have selected no navigator. The last trusted point may be older than the current parking location.

**Changing the recipient also affects queued automatic notifications.** From v3.7.1, the next attempt uses the current bot and Chat ID, even for reports prepared before the change. The new recipient can receive earlier trip details and location links. Pending command replies stay tied to the original bot token and chat.

### OpenStreetMap

Opening a recorded route requests online map tiles from OpenStreetMap. The tile server receives ordinary connection metadata such as the public IP address, user agent, requested tile coordinates, and time. Tiles are cached in the app cache with a 64 MiB cap; no offline map package is downloaded.

Each configured destination is operated by its respective provider or by the user. Its own privacy and retention rules apply after data leaves the device. BYD Collector does not relay MQTT, InfluxDB, or Telegram data through a developer-operated server.

## Credentials and local files

The Telegram bot token and MQTT/InfluxDB usernames and passwords are stored as encrypted payloads backed by Android Keystore. Connection addresses, ports, database names, Telegram chat ID, message templates, and ordinary preferences remain in app-private preferences. The persistent local ADB key is stored in the app's private files.

The detached read-only helper and keep-alive component can write operational logs to `/data/local/tmp/bydcollector_helper.log` and `/data/local/tmp/bydcollector_keepalive.log`. These files are outside the app-private directory and can remain after the app is uninstalled until they are removed or the device clears them. `Share logs` attempts to include only the last 512 KiB of the keep-alive log and records a controlled unavailable/error status when it cannot be read. `Clear logs` attempts to truncate that keep-alive file in place; an ADB/helper failure does not block cleanup of app-private diagnostics.

## Access used for startup

After ADB authorization, Collector enables notification access and an accessibility service for itself. Android uses them to start the app after a reboot or when it has been stopped. Collector does not read or store notifications. The accessibility service requests no events, has no access to screen content and performs no actions for you. `Options` → `Shutdown` turns both services off until you reopen the app.

## Archives and sharing

Database archives can contain raw and normalized telemetry, timestamps, trip and charging history, location, quality and error information, and integration queues. Current telemetry archives exclude the separate live databases for trip processing, trip history and Telegram. Older Main archives may contain saved Telegram messages and event data from before the migration.

A diagnostic ZIP contains summaries and logs. It excludes database files. It can include app and system logs, up to 200 recent app events, part of the background service log, and diagnostic data from the telemetry helper. `business_runtime.txt` can include recent vehicle readings, processing times, errors, pending work, database size and cleanup statistics. `trips_telegram_evidence.txt` (up to 64 KiB) summarizes trip and energy data, route quality, pending Telegram work and command reception. That summary omits coordinates, message text and credentials.

The ZIP also includes up to 128 KiB of Influx evidence: nonsecret configured/current connection state, passive Android network flags, cursor metadata and up to 200 recent export events. The rotating journal records cycle/skip reasons, retry/work state, Test/export endpoint profiles and request outcomes, without telemetry payloads or credentials. Database evidence is read-only and may be partial when maintenance is active or a table is unavailable; missing data is reported rather than recovered or initialized by Share.

Before ZIP creation, the app filters only temporary diagnostic Share copies using recognized sensitive contexts: credential and authentication/cookie fields, URL credentials, explicit coordinate formats, named Wi-Fi SSID/BSSID properties and private VIN/chat/account fields and VIN API results. Private identifiers receive bundle-local aliases so repeated occurrences remain comparable. This is not a general number or IP filter: app/firmware versions, vehicle names, hosts/IP addresses, ports, timing, technical identifiers and existing hashed trip references remain intact. Invalid or oversized records/components are omitted with safe status metadata; valid surrounding JSONL records are retained. `privacy_status.txt` reports omissions and warns that arbitrary full-system logcat is best-effort, not guaranteed anonymous. Original recordings, database archives and integration exports are not rewritten by this filter.

The app shares selected archives only after an explicit user action through Android's system share chooser. Each `Share logs` action creates a fresh app-private diagnostic snapshot and opens that chooser with only the ZIP attachment, without a prefilled subject or message; it does not upload automatically or provide a `Send to developer` endpoint. The selected receiving application's privacy policy applies once an archive is shared. Source archives are not automatically deleted after sharing.

Review every archive before sending it. Do not publish precise location or trip history, bot tokens, passwords, private network addresses, personal identifiers, or unrelated logcat data.

## Retention and deletion

- **Telemetry and trips.** Main history and saved trips have no automatic expiry. The archive size limit applies to completed telemetry archives. Collector can remove older eligible archives when the limit is reached. You can also delete archives in `Storage`.
- **Temporary processing records.** From v3.7.1, selected vehicle readings and timer records in `bydcollector_business.db` become eligible for cleanup 48 hours after successful processing. Active sessions, recalculations and pending deliveries can delay cleanup. Recovery records, uncertain events, errors and location history can remain longer. SQLite can reuse the space without shrinking the file.
- **Telegram.** The outgoing queue has a 1,000-message limit. Older messages may be removed under capacity pressure. Undelivered messages do not expire by age. After confirmed delivery, Collector removes the outgoing entry and clears the saved template and reply text for that command. It keeps identifiers and status to prevent duplicate processing. Delivery receipts can be removed after 30 days if no delivery attempt still needs them. `Clear logs` leaves pending messages intact.
- **Diagnostics.** `Clear logs` removes completed captures and generated bundles, resets the operational journal and attempts to clear the background service log. Active system log recording continues. A copy selected for sharing is protected from cleanup for 10 minutes. The next share or cleanup operation, or Android cache cleanup, can then remove it.

Clearing BYD Collector's app data or uninstalling the app removes its app-private databases, preferences, encrypted secret payloads, and ADB key, subject to Android device behavior. Files under `/data/local/tmp` may require separate removal. Data already sent to MQTT, InfluxDB, Telegram, or another receiving application must be managed at that destination; normal GitHub request metadata follows GitHub's own retention rules.
