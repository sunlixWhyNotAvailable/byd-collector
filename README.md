# BYD Collector

**English** | [Українська](README.uk.md)

<img align="right" src="app/src/main/res/drawable-nodpi/collector_apk_icon.png" alt="BYD Collector icon" width="112">

BYD Collector shows vehicle status, records telemetry and trips, and can send data to Home Assistant, InfluxDB, and Telegram. Data is stored locally; external integrations are optional.

**Vehicle access is read-only. The app does not send vehicle-control commands.**

- **Compatibility:** primarily tested on the Chinese-market BYD Sea Lion 07 EV 2025 with DiLink 5.0. Other models and firmware may provide different data.
- **Download:** [latest GitHub release](https://github.com/sunlixWhyNotAvailable/byd-collector/releases/latest).
- **Help:** [Troubleshooting](#troubleshooting) · [Report a problem](#report-a-problem) · [Privacy](PRIVACY.md).
- **Donate:** [Support the project by card number](#support-the-project).

## Contents

- [Installation and first start](#installation-and-first-start)
- [Everyday use](#everyday-use)
  - [Main collection and vehicle status](#main-collection-and-vehicle-status)
  - [Secondary collection — All data](#secondary-collection--all-data)
  - [Trips and routes](#trips-and-routes)
    - [Route details and current trip](#route-details-and-current-trip)
- [Optional integrations](#optional-integrations)
  - [MQTT, Home Assistant, and InfluxDB](#mqtt-home-assistant-and-influxdb)
  - [Telegram notifications](#telegram-notifications)
    - [Bot commands](#bot-commands)
    - [Automatic notifications](#automatic-notifications)
    - [Example: trip summary template](#example-trip-summary-template)
- [Storage and archives](#storage-and-archives)
  - [Archive confirmation and progress](#archive-confirmation-and-progress)
- [Background operation and updates](#background-operation-and-updates)
  - [Update hint widget](#update-hint-widget)
- [Troubleshooting](#troubleshooting)
  - [Report a problem](#report-a-problem)
- [ADB diagnostics API](#adb-diagnostics-api)
- [Support the project](#support-the-project)
- [License](#license)

## Installation and first start

The APK requires **Android 8.0 or newer with ARM64 support (`arm64-v8a`)**. You also need a compatible DiLink system, permission to install APKs and local ADB access. Collector uses ADB to read vehicle data.

1. Download the APK from the release page and compare its SHA-256 checksum with the published value when available.
2. Install and open **BYD Collector** while parked.
3. Follow the background-work prompt: set `Disable background Apps -> BYD Collector` to `OFF` for the main app in DiLink settings. This setting is optional for the separate `BYD Collector UI` component. Check the main app's setting after each install or update.
4. Accept Android's ADB authorization prompt when it appears. Use `Grant ADB` in the app to check access.
5. Allow Android location access if you want GPS routes. If you declined it, you can grant it later in Android settings.
6. If you want to record telemetry history, start collection on `Main` and check its status. Enable automatic start if needed. **Trips, Telegram and the vehicle status cards (KPIs) work with both collectors stopped.**
7. Configure only the integrations you need and test each connection before using it.

On first launch, Collector installs its bundled interface over local ADB. There is one launcher icon. The main app keeps your databases, credentials and background services. Swiping the interface away from Recents closes the window. `Stop` on a collection tab stops that recording. To stop all background work until you reopen Collector, use `Options` → `Shutdown`.

After the interface is installed, stored data and settings remain accessible without ADB authorization, but fresh telemetry cannot be collected. After ADB authorization, the app enables notification access and its accessibility service for itself. They only start it after a reboot; [Collector does not read notifications or screen content](PRIVACY.md#access-used-for-startup). Authorization and background permissions may need restoring after a tablet reset or firmware update. Uninstalling the original app deletes its data; uninstalling only the interface does not.

## Everyday use

The interface supports English and Ukrainian, with dark and light themes.

Screenshots show the Preview interface in the dark theme with demonstration data; values and statuses are illustrative. Long pages and dialogs are stitched from scrolling captures, without repeating fixed controls.

<!--
Screenshots refreshed on 2026-12-06: 22 views per locale, dark theme,
com.bydcollector.uipreview, demonstration data only. Includes all seven tabs,
bot commands and the previously documented dialogs/widget. System bars are cropped.
Update dialogs, background-work prompts, log clearing, donation and HA menus are excluded.
-->

### Main collection and vehicle status

Use `Main` for regular collection. Its Start/Stop controls and automatic-start setting are independent of the secondary collector.

- Vehicle-state cards on `All data` show battery charge and health, remaining energy, range, average consumption, temperatures, battery power/current/voltage, cell voltages, 12 V voltage, compressor power, and fragrance levels.
- These cards can update while the vehicle is on even when both collectors are stopped.
- Collection status shows recent success and errors. Missing or unknown values are not treated as valid zeroes.
- Main telemetry history has no automatic expiry. Check available storage regularly.
- Range in the cards and Telegram is an estimate based on consumption when available and may differ from the vehicle's range exported to MQTT/InfluxDB.

<p align="center"><img src="docs/screenshots/en/main.png" alt="BYD Collector Main tab" width="100%"></p>

### Secondary collection — All data

In **All data → Controls**, select **12V battery** (default) or **12V supply** for the 12 V card, Telegram reports and low-voltage alerts. Both readings are shown side by side with their switches. Exactly one source stays selected, even after a restart. If its reading is unavailable, the card shows `-`. The app keeps your selection and alert threshold.

Main records both readings independently. With the Battery category enabled, MQTT and InfluxDB export `aux_voltage_v` (battery) and `aux_supply_voltage_v` (supply). You can leave secondary collection off.

`All data` records a broader set of additional vehicle parameters in a separate database. It is optional and mainly useful for diagnostics or investigating readings not included in Main.

Start and stop it independently. It can use substantial storage, so stop it when no longer needed and archive its database when appropriate. Not every parameter is available or has a confirmed meaning on every vehicle.

<p align="center"><img src="docs/screenshots/en/parameters.png" alt="BYD Collector All data tab" width="100%"></p>

### Trips and routes

With trip history enabled, `Trips` records sessions from vehicle power-on to power-off, even when both collectors are stopped. Each entry shows distance, time, battery information and the available GPS route. Sessions without movement are hidden from the ordinary list.

- Routes use OpenStreetMap and can be coloured by speed or consumption; colour thresholds are configurable. Gray consumption sections mean missing data, not zero.
- Energy used, recovered energy, and battery net are shown separately. Average consumption uses the net balance and can be negative.
- GPS interference, poor reception, or rejected position jumps can leave gaps. Maps need internet access.
- Route compression reduces storage without removing trips or route points. It is not deletion or database archiving.

<p align="center"><img src="docs/screenshots/en/trips.png" alt="BYD Collector trip history" width="100%"></p>

#### Route details and current trip

Open a trip to view its metrics and route, or use `Current trip` for the active session. The flag on a current trip marks the latest trusted coordinate. `Last known position` means it may no longer be the vehicle's current location.

<details>
<summary>Route, current trip, and compression screenshots</summary>

The maps below are synthetic Preview illustrations, not real OpenStreetMap routes or vehicle recordings.

Completed trip, coloured by consumption:

<p align="center"><a href="docs/screenshots/en/trip-route.png"><img src="docs/screenshots/en/trip-route.png" alt="Completed demo trip with consumption colours and endpoint legend" width="100%"></a></p>

Current trip, coloured by speed, with metrics and the current-position flag:

<p align="center"><a href="docs/screenshots/en/current-trip.png"><img src="docs/screenshots/en/current-trip.png" alt="Current demo trip with metrics and current-position flag" width="100%"></a></p>

Route compression confirmation:

<p align="center"><a href="docs/screenshots/en/trips-compress.png"><img src="docs/screenshots/en/trips-compress.png" alt="Trips database compression confirmation" width="840"></a></p>

</details>

## Optional integrations

### MQTT, Home Assistant, and InfluxDB

Configure these independent channels on `HA integration`. Connection failures do not stop local collection.

On `Main` and `HA integration`, each channel shows **exporting** during transmission and for two seconds after the last acknowledgement. An idle channel shows **waiting**, even when enabled. Stopping a channel or encountering an error ends the two-second hold immediately.

| Channel | Purpose | Settings |
| --- | --- | --- |
| MQTT / Home Assistant | Current vehicle state and automatic Home Assistant entity discovery | Broker host/port, credentials if required, client ID, topic and discovery prefixes, categories |
| InfluxDB v1 | Historical data for charts and Grafana | Server host/port, database, measurement, credentials if required, categories |

1. Enter the server settings and select the categories to send.
2. If needed, configure an alternative address for the **same server**, such as a VPN address.
3. Use `Test connection` for the selected profile, then start the channel and enable its automatic start if wanted.
4. Stop the channel before editing connection settings. The selected profile and the connection currently in use are shown separately.

MQTT identity fields:

- **Device ID** sets the discovery-topic segment and entity unique-ID prefix. Use letters, digits, `_` or `-`.
- **Device identifier** groups entities into a Home Assistant device.
- **Device name / model** are display labels; changing them does not change IDs.

Existing Sea Lion 07 defaults remain compatible; blank identity fields use their defaults. For multiple cars, use distinct device identities, state-topic prefixes and MQTT client IDs. Changing identity may create new entities or a device, not rename existing HA `entity_id` values. Old entities are not removed automatically; automation references may need updating.

`MQTT IDs and cleanup` shows the current **Device ID** and recorded IDs, not individual parameter topics. The current ID is protected and remains visible even without recorded history. Select another ID's red trash button and confirm to clear its recorded discovery configurations; state and availability topics are unchanged. The list covers the currently configured primary/alternative addresses and account only; history on other brokers is untouched. Publications from older versions without known broker history cannot be reconstructed. Unconfirmed attempts are marked as outcome unknown.

An ID disappears from the list only after the broker acknowledges its entire group. On partial failure, correct the connection and retry; other IDs are untouched. Cancel/Back before confirmation changes nothing. After confirmation, cleanup continues if the app window closes. Removing discovery may remove HA entities and break automation references; it does not migrate their history or prove that HA has already applied the change.

InfluxDB has a separate **Vehicle ID**, used as the `vehicle` tag (`sea_lion_07` by default, also for blank input). It is independent of MQTT identity. Changing it affects subsequent export, not data already stored in InfluxDB. There is no InfluxDB cleanup action.

Location export is **off by default** for each channel and is separate from local route recording. Enable it only if you want precise coordinates sent to that destination.

MQTT sends current state, so updates can be missed while offline. InfluxDB saves export progress and resumes history after reconnection; a successful connection test does not mean all pending history has been sent.

`Use Tailscale Serve` optionally connects both channels through Collector's own Tailscale node, without requiring an Android VPN. It starts off. Turn it on and follow the sign-in link or scan the QR code; authorize the node in the same tailnet as your broker/InfluxDB. Use their reachable tailnet host/address and service port. Existing exports keep their previous connection during sign-in, then switch after in-flight work finishes. Turning it off retains authorization for the next activation. If the selected Tailscale connection is unavailable, Collector retries through it instead of silently falling back to the ordinary network.

Despite the switch's name, this is an outgoing connection: it does not publish a Serve/Funnel listener or expose HA to the public internet. HA's Tailscale add-on must allow access to the broker/InfluxDB ports; exposing only the HA web interface is insufficient. A separate Android VPN can remain enabled; its routing and exit-node settings remain under your control.

**Direct MQTT/InfluxDB connections do not use TLS; use a trusted network or VPN.** The optional embedded Tailscale connection encrypts the tailnet leg; any onward subnet-router-to-server leg needs its own protection. See [Privacy](PRIVACY.md).

<p align="center"><img src="docs/screenshots/en/home-assistant.png" alt="BYD Collector Home Assistant and InfluxDB settings" width="100%"></p>

### Telegram notifications

Telegram is optional and off by default. It sends text notifications and can answer report commands through your own bot.

1. Enter your bot token and Chat ID on `Telegram`. Collector saves valid entries when you finish editing a field or press `Test`.
2. Press `Test` and check that the test message arrives in the intended chat.
3. Turn on `Enable Telegram` and select the events you want, such as charging, cable changes, low 12 V battery voltage, missing telemetry or trip summaries.
4. Adjust delays, thresholds and message templates if needed. Collector keeps your custom templates.

**Before changing the bot or Chat ID**, check the queue size with `/collector` if you have enabled that command. Starting with v3.7.1, Collector uses the current bot and Chat ID when it retries queued automatic notifications. A new recipient can receive earlier reports, including any location links already in them. Replies to commands stay tied to the original token and chat.

#### Bot commands

To request reports, enable Telegram and then `Bot commands`. On the `Bot commands` tab, enable the commands you need. Each command name and message template can be edited; command replies and automatic notifications have separate settings. Commands are off by default.

| Default command | Reply |
| --- | --- |
| /status | Vehicle status and battery overview |
| /status_detailed | All dashboard KPI values, charging state and observation time |
| /battery | Battery voltage/current, temperature and cells |
| /charging | Current charging and cable state |
| /trip | Current trip, otherwise the last completed trip |
| /location | Last trusted location and its observation time |
| /collector | Collectors, exports, version and Telegram queue |
| /help | Enabled commands and their current names |

Commands work only in the configured private chat, using the same token and Chat ID. They read existing data and do not wake or query the vehicle. Reports retain their observation times; unavailable data is shown as unavailable. A location request uses the selected navigators, or Google Maps when none is selected. It does not depend on automatic location notifications being enabled.

Status and battery reports include charging state and power. Charging types are shown as `AC (slow)` or `DC (fast)`; the charging report omits unavailable step, session and forecast sections. Updates preserve edited command names and custom templates; only exact built-in templates follow the updated defaults and app language.

Commands sent while reception is enabled can be processed after connectivity or Collector recovers. Telegram retains unreceived updates for at most 24 hours. Explicitly disabled intervals are excluded; already accepted work is retained. A fully sleeping/offline tablet cannot be awakened by a Telegram command. Use one update receiver per bot; an existing webhook must be handled by its owner, and Collector will not remove it.

When Android reports that the network has returned or changed, Collector resumes command reception without waiting for the remaining network-error retry pause. Telegram-imposed retry delays still apply. If connectivity returns without an Android network notification, reception resumes on the next scheduled retry.

<p align="center"><a href="docs/screenshots/en/telegram-commands.png"><img src="docs/screenshots/en/telegram-commands.png" alt="Telegram bot commands, editable command names and report templates" width="100%"></a></p>

#### Automatic notifications

Automatic notifications work with both collectors stopped. Charging reports cover the part of the session Collector observed while Telegram was enabled.

Collector can send a trip summary after the configured delay in `P`. At power-off it tries to send immediately, subject to network availability. The first standard summary since power-on shows totals only. After another drive, the next summary can show both the latest leg and the totals.

From v3.7.1, the standard trip summary and `/trip` mark gaps in energy readings with **⚠️ Partial data**. When some energy was measured and the full distance is known and greater than zero, **≈** marks an estimated average consumption. It uses the measured net energy over the full distance, without estimating energy for the missing intervals. Otherwise the average is omitted. Current and total statistics are evaluated separately.

`Send location` is off by default. Enable it and select Google, Waze, Apple, and/or OSM links to receive a location at vehicle power-off. If a trip summary was already sent, the location can arrive separately.

**When GPS is unavailable, the link uses the last trusted point, which may not be the final parking spot.** Without a trusted point, no location link is sent.

Pending messages survive app restarts, telemetry database archiving and `Clear logs`. Failed deliveries retry automatically. Pending messages have no age limit. The outgoing queue has a 1,000-message limit. At capacity, some work waits for space and older messages may be removed.

<p align="center"><img src="docs/screenshots/en/telegram.png" alt="BYD Collector Telegram notification settings" width="100%"></p>

#### Example: trip summary template

Use the `{}` button beside the trip summary template to choose a variable to insert into the message. Open `Send location` in the same section to choose whether to include a location and which navigator links to use.

<details>
<summary>Trip summary: variables and location settings</summary>

The complete variable picker for the trip summary template:

<p align="center"><a href="docs/screenshots/en/telegram-variables.png"><img src="docs/screenshots/en/telegram-variables.png" alt="Complete trip summary template variable list, stitched from scrolling captures" width="840"></a></p>

Location and navigator settings. Enable the navigators whose links you want to receive:

<p align="center"><a href="docs/screenshots/en/telegram-location.png"><img src="docs/screenshots/en/telegram-location.png" alt="Trip summary location and navigator settings" width="780"></a></p>

</details>

## Storage and archives

Telemetry and trips are stored locally. `Storage` shows database sizes, existing archives and the archive-size limit.

Trips and Telegram use a separate local database even when both collectors are stopped. From v3.7.1, Collector can clear temporary records **at least 48 hours after successful processing**, once pending work no longer needs them. This leaves trip history, recorded telemetry and pending messages intact. The database can reuse space without immediately shrinking on disk.

- **Archive Main:** use `Archive database` on Main.
- **Archive secondary collection:** use `Archive secondary database` on All data.
- **Share or delete an existing archive:** select it in Storage. Deletion requires confirmation.
- **Reduce route storage:** use compression on Trips; it preserves the route points.

The archive limit applies to completed Main/All data archives, **not active databases or trip history**. Automatic cleanup removes older eligible archives while protecting the newest archive of each type. Main and trip history can continue growing.

Only finalized ZIP sizes count toward that limit. Raw databases and temporary ZIPs are shown separately as `In progress`; they occupy physical disk space but cannot trigger deletion of older archives. Compression checks free disk space separately and retains the source database on failure, without deleting old archives to make room.

<p align="center"><img src="docs/screenshots/en/storage.png" alt="BYD Collector storage and database archives" width="100%"></p>

### Archive confirmation and progress

Archiving preserves the selected database and starts a fresh one. It temporarily pauses that collector and its related exports; the other collector continues. Read the confirmation and pending-export warnings, keep enough free space, and do not interrupt the operation. Progress or errors appear with the archive.

<p align="center">
  <a href="docs/screenshots/en/archive.png"><img src="docs/screenshots/en/archive.png" alt="BYD Collector database archive confirmation" width="49%"></a>
  <a href="docs/screenshots/en/archive-done.png"><img src="docs/screenshots/en/archive-done.png" alt="BYD Collector completed database archive" width="49%"></a>
</p>

<details>
<summary>Archive progress, secondary database, and deletion</summary>

An intermediate step of Main database archiving:

<p align="center"><a href="docs/screenshots/en/archive-progress.png"><img src="docs/screenshots/en/archive-progress.png" alt="Main database archiving progress" width="840"></a></p>

Secondary database archive confirmation:

<p align="center"><a href="docs/screenshots/en/archive-secondary.png"><img src="docs/screenshots/en/archive-secondary.png" alt="Secondary database archive confirmation" width="840"></a></p>

Confirmation and progress when deleting selected archives:

<p align="center"><a href="docs/screenshots/en/archive-delete.png"><img src="docs/screenshots/en/archive-delete.png" alt="Selected archive deletion confirmation" width="660"></a></p>
<p align="center"><a href="docs/screenshots/en/archive-delete-progress.png"><img src="docs/screenshots/en/archive-delete-progress.png" alt="Selected archive deletion progress" width="660"></a></p>

</details>

## Background operation and updates

In `Options`, configure service recovery and, if needed, Wi-Fi/cellular recovery, Bluetooth recovery, or optional Tailscale activation. These restore Android services and connections, not vehicle controls. Notification access used for service recovery is not used to read notification contents.

Wi-Fi/cellular recovery only enables connections when the vehicle is confirmed off. With the vehicle on, it leaves your manual Wi-Fi and cellular choices unchanged; if vehicle power cannot be determined, automatic enabling is skipped.

`Restore USB` is optional and off by default. On supported SL07 firmware it makes one attempt to enable the data-labelled USB port after shutdown, including after a tablet kernel reboot. Restarting the app or toggling the option does not repeat an already-used attempt in the same confirmed cycle. It does not enable the charging-only USB-C. The app never sends USB OFF: disabling the option or using Shutdown does not undo an existing USB hold. USB and Wi-Fi/cellular recovery may increase parked power consumption; long-duration USB retention and energy cost have not been measured.

Automatic-start switches on the collection and integration tabs control their respective functions. Use `Shutdown` to stop operation until you open the app again.

The app appears in Android's recent apps. Swiping away its card closes only the interface, not already-started collection or exports, even with automatic start disabled. If Android also kills the process, recovery can resume the work retained at card removal within the same tablet boot; this does not enable automatic start after a reboot or override Stop/Shutdown. Firmware restrictions can still interrupt background work.

Collection can continue with the vehicle off on supported firmware, but uninterrupted recording is not guaranteed. Android may stop processes, and a tablet reboot interrupts collection. Recovery depends on the vehicle and firmware.

Update checks can run in the background and retry when the network returns. Use Options for a manual check. The optional update hint appears above other apps and requires Android's display-over-other-apps permission. Without it, ordinary in-app update offers and collection still work.

During an update download, `Close` hides the dialog without stopping the download; `Check updates` reopens its progress and release notes. `Cancel` stops the download and preparation while keeping the dialog open, so you can retry with `Update`. After the APK has been handed to Android's installer, installation is controlled by that system window.

<p align="center"><img src="docs/screenshots/en/options.png" alt="BYD Collector options and runtime settings" width="100%"></p>

### Update hint widget

The gear beside `New version hint widget` opens its appearance settings with a 1:1 preview: transparency, corner rounding, border width and colour, and widget size. The border-colour button opens a separate colour picker. The on-screen hint itself is a separate overlay; tapping it opens the update details.

<details>
<summary>Widget appearance, colour picker, and on-screen hint</summary>

All appearance controls and the 1:1 sample; the controls have been scroll-stitched into one image:

<p align="center"><a href="docs/screenshots/en/update-hint-settings.png"><img src="docs/screenshots/en/update-hint-settings.png" alt="Complete update hint widget appearance settings with sample" width="100%"></a></p>

Border-colour picker:

<p align="center"><a href="docs/screenshots/en/update-hint-color.png"><img src="docs/screenshots/en/update-hint-color.png" alt="Widget border-colour picker" width="560"></a></p>

The actual on-screen hint, cropped from an emulator capture (demonstration version number):

<p align="center"><a href="docs/screenshots/en/update-hint-overlay.png"><img src="docs/screenshots/en/update-hint-overlay.png" alt="Actual update hint overlay" width="660"></a></p>

</details>

## Troubleshooting

| Problem | What to check |
| --- | --- |
| Collection waits for ADB or reports a permission error | Keep the tablet awake, use `Grant ADB`, accept Android's authorization prompt, and check that `Disable background Apps -> BYD Collector` is `OFF`. |
| A reading is blank, stale, or unknown | The vehicle may not provide it or its meaning may be unconfirmed. Availability varies by model and firmware. |
| Storage grows quickly | Stop secondary collection when not needed, archive the relevant database, and compress routes. Deleting old archives does not shrink active databases. |
| MQTT/HA or InfluxDB cannot connect | Check the selected host/port, credentials, categories, and network/VPN, then test that profile. An alternative address does not fix wrong credentials. |
| InfluxDB is behind | Compare export progress over time. A successful test only proves connectivity, not completion of the export. |
| Telegram messages are missing | Check `Enable Telegram`, the event switch and the network. Use `Test` to confirm the destination. Automatic location links also require `Send location`, a navigator and a trusted GPS point. |
| The bot does not reply | Check `Bot commands` and the individual command. Send it from the configured private chat. Check whether another receiver or a webhook is using the bot. |
| Archiving is delayed or fails | Read the displayed stage/error and warnings, check free space, and allow pending processing/export to finish when possible. Do not interrupt an active archive. |

### Report a problem

1. For a reproducible issue, start system-log recording under `Options -> Keep alive`, reproduce it, then stop recording. This requires authorized ADB.
2. Press `Share logs` to prepare a diagnostic ZIP and choose where to share it.
3. Open [Report a bug](https://github.com/sunlixWhyNotAvailable/byd-collector/issues/new?template=bug_report.yml). Include the app version, vehicle/model year, DiLink/firmware version, approximate local time, and expected versus actual behaviour.

The diagnostic ZIP includes available app/system logs and troubleshooting summaries, **not telemetry databases**. If a database is requested, share the relevant archive separately through Storage. ZIP creation needs additional free space.

`Clear logs` removes diagnostic history and completed captures after confirmation. It does **not** delete telemetry databases, database archives, trips, or pending Telegram messages, and does not stop active system-log recording.

With an authorized laptop, you can also [collect and clear logs through the ADB API](#adb-diagnostics-api) without interacting with the tablet UI.

**Review files before sharing.** Recognized sensitive values are masked in diagnostic copies, but full-system logs are not guaranteed anonymous and can contain data from other apps. Database archives may contain location and vehicle identifiers. Share only what is needed; never publish tokens or passwords.

Telemetry and logs are not automatically sent to the developer. External integrations are destinations you choose. Read the full [privacy policy](PRIVACY.md).

For other feedback, [suggest an improvement](https://github.com/sunlixWhyNotAvailable/byd-collector/issues/new?template=suggestion.yml) or use the [issue chooser](https://github.com/sunlixWhyNotAvailable/byd-collector/issues/new/choose).

## ADB diagnostics API

An authorized ADB connection can collect a diagnostic ZIP and separately clear logs without opening Collector's UI. Access is limited to Android shell/root. These are the same archive and cleanup operations as the app buttons: telemetry databases, trips, database archives and pending Telegram messages are not deleted, and active logcat recording continues. No HTTP server is started.

### 1. Collect logs

The ZIP includes the last 10 closed trips, newest first, with start and end times, discharged, regenerated and net battery energy, covered and uncovered time, and quality flags. Missing readings appear as `null`. These rows contain no coordinates.

Available summaries cover trip boundaries, energy readings, reasons for missing values, pending Telegram work, recovery and bot commands. The ZIP can also include `business_runtime.txt` with recent readings, processing errors, queue sizes and database growth. It excludes database files. Review the full archive before sharing, as described above.

```powershell
adb shell content call --uri content://com.bydcollector.collector.diagnostics --method collect
```

Copy the returned `id` and replace `JOB_ID` in the following commands.

### 2. Check the operation

```powershell
adb shell content call --uri content://com.bydcollector.collector.diagnostics --method status --arg JOB_ID
```

Wait for `status=complete`. The other states are `queued`, `running` and `error`. Errors retain details in `diagnostic` and the operational journal; an error does not mean an empty archive. Repeating a pending request returns its existing ID. Closing the UI does not cancel a job; process interruptions use the existing background-job recovery.

### 3. Download the ZIP

After collection completes, save the archive to the current laptop directory:

```powershell
cmd /d /c "adb exec-out content read --uri content://com.bydcollector.collector.diagnostics/archive/JOB_ID > collector-logs.zip"
```

The `cmd /d /c` wrapper preserves binary output also in PowerShell versions before 7.4. Download promptly: the archive has the same temporary retention as Share logs. Verify that `collector-logs.zip` opens before clearing any logs.

### 4. Clear logs separately

This is an explicit cleanup request with no on-screen confirmation:

```powershell
adb shell content call --uri content://com.bydcollector.collector.diagnostics --method clear
```

Check the returned cleanup ID with `status`. Its `result` contains `removed` and `warnings`; warnings indicate partial cleanup. Collector's explicit Shutdown is respected: open the app normally before requesting jobs after Shutdown.

## Support the project

Donations voluntarily support the development and improvement of BYD Collector and apps for BYD cars.

**Jar card number — primary donation method:**

```text
4874 1000 3354 3078
```

Copy this number and use your bank's card-to-card transfer feature. You do not need the mono app for this method; availability, limits, and fees depend on your bank or transfer provider. Check the recipient details before confirming.

<details>
<summary>Alternative: monobank Jar link and QR code</summary>

[Open the donation Jar](https://send.monobank.ua/jar/bKFV15i9e), or scan the QR code:

<p><a href="https://send.monobank.ua/jar/bKFV15i9e"><img src="app/src/main/res/drawable-nodpi/mono_support_qr.jpg" alt="QR code for the Support BYD app donation Jar" width="240"></a></p>

</details>

**Alternative: PayPal.** In PayPal, choose Send and use `opriva1@gmail.com` as the recipient.

Both methods and the source repository are available under `Project and support` beside the app title. Donations are optional; the app never makes a payment automatically.

## License

BYD Collector is licensed under the [GNU Affero General Public License v3.0](LICENSE). It is an independent project, not affiliated with or endorsed by BYD or the services mentioned here. Trademarks belong to their respective owners.

Generative AI tools are used for development, testing, diagnostic analysis, and documentation.

Use the app at your own risk. Readings can be incomplete, delayed, or incorrect; this is not a safety system or an authoritative diagnostic tool. Install, configure, and troubleshoot only while parked.
