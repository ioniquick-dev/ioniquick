# Ioniquick

> **Europe only · unofficial · beta.** Works with European Hyundai (Bluelink) accounts only;
> US and Canadian accounts use a different service and won't work. Not affiliated with or
> endorsed by Hyundai. Tested on one car so far. See [Disclaimer](#disclaimer).

A lightweight Android app for European Hyundai EVs: one-tap cabin climate, phone-based
departures, and the charging basics. It talks directly to Hyundai's European Bluelink
service. There's no proxy, Home Assistant or cloud intermediary.

Based on the European backend of [BlueDeck](https://github.com/tracer99/BlueDeck)
(Apache-2.0, see `LICENSE` and `NOTICE`).

| Climate | Departures | New departure | Charging | About |
|---|---|---|---|---|
| ![Climate](docs/screenshots/1-climate.png) | ![Departures](docs/screenshots/2-departures.png) | ![New departure](docs/screenshots/3-new-departure.png) | ![Charging](docs/screenshots/4-charging.png) | ![About](docs/screenshots/5-about.png) |

*Screenshots are from the app's demo mode, which needs no car or account.*

## Tested with

**Europe: 2022 Hyundai Ioniq 5, UK, European Hyundai (Bluelink) account, Pixel 10.**
No other models, regions or phones have been tried.

| Feature | Status |
|---|---|
| Sign-in (European account) | ✅ Works on the car |
| Status refresh (battery, range, plug, lock, climate) | ✅ Works on the car |
| Climate start / stop (15 minutes) | ✅ Works on the car |
| Charging start / stop | ✅ Works on the car |
| Charge limits (AC / DC), confirmed by a live reading | ✅ Works on the car |
| Check with the car after each command | ⏳ Not yet tried on the car |
| Rear window & mirror heating | ⏳ Not yet confirmed on the car |
| Lock / unlock | ⏳ Not yet confirmed on the car |
| Scheduled departures (alarm, checks, start) | ⏳ Not yet confirmed on the car |
| Daily connection check | ⏳ Not yet confirmed on the car |
| Quick Settings tile | ⏳ Not yet confirmed on the phone |
| Automatic sign-in renewal | ⏳ Not yet confirmed (needs a session more than an hour old) |
| Everything above in demo mode (emulator) | ✅ Tested |

Known quirks of Hyundai's European service, seen on the car:
- A live reading sent while the car is still busy with a previous command gets HTTP 400. A
  retry a few seconds later works, and the app retries automatically after commands.
- Hyundai's saved status lags behind the car and sometimes leaves out charge limits or the
  charging section. The app keeps the last known values and checks with the car after changes.
- The car's Bluelink connection sometimes drops while Hyundai keeps serving its saved status.
  Readings and commands then fail until you use Settings > Bluelink > Reconfigure in the car.
  The app says so after 10 minutes without an answer, and Export diagnostics lists the dates.
- Remote climate always runs for 15 minutes on this car.
- A start sent while climate is already running changes its temperature and defrost, but not
  the heated wheel, rear window or mirrors, and doesn't restart the 15 minutes. So the app
  reads the car before starting and leaves climate started elsewhere alone; a departure that
  finds climate running stops it and starts again, unless the car is plugged in and the app
  didn't start it (most likely the car's own schedule).
- Hyundai's command-records endpoint doesn't confirm completion for this car, so the app
  confirms with a live reading instead.

## What it does

- **Climate:** one button to start or stop climate, with temperature, defrost, wheel heat
  and rear window/mirror heating. Also available from a Quick Settings tile (phone must be unlocked).
- **Departures:** one-off or repeating ready-by times. Two minutes before climate is due,
  the app checks the traction battery against your minimum, that the car has been driven
  (repeating departures only: within 24 or 36 hours, or since that departure's previous
  scheduled time, so Monday works after a weekend at home), and optionally the 12V battery.
  A skipped departure still reads the mileage, without starting climate.
  It never catches up on a missed departure and never retries automatically.
- **Charging:** battery, range, plug and charging state, finish estimate, start/stop and charge limits.
- **Daily connection check:** at 20:00 by default, reads the car once if it hasn't answered in
  the last 12 hours. If it doesn't answer, the app tries again 15 minutes later, then notifies you
  that its Bluelink connection may have dropped. On while a departure is set; change the time or
  turn it off in Settings.
- **Polling:** none beyond that. The car is read when you tap Refresh, after a command and
  before each departure.

## Install

Download the APK from [Releases](../../releases) and open it on the phone. Release builds
are signed with one key, so each version installs as an update over the previous one.

After the first install: sign in, tap **Allow** on the alarms banner in Departures, and
allow notifications. Don't force-stop the app (Settings > Apps > Force stop), as that
cancels departure alarms until it's opened again. Swiping it away is fine.

## Privacy

- Passwords, PINs and tokens are never logged or committed.
- Your email and password are stored on the phone, encrypted (AES-GCM) with an Android
  Keystore key that can't be exported, so the app can sign in again by itself when Hyundai
  ends a session. Signing out deletes them. App backups are disabled.
- The activity log and **Export diagnostics** contain fixed messages only: a category and an
  HTTP code on failure, never server text, email, VIN or tokens.

## Reporting problems

Open an issue using the bug report template. Include your model, year and country, the app
version (Settings > About) and the relevant activity-log lines (Settings > Export diagnostics).
**Never post your email, password, PIN, VIN or tokens.** The diagnostics export doesn't contain them.

This is a hobby project, so there's no promise of support or fixes.

## Disclaimer

Ioniquick is an unofficial, independent project. It is not affiliated with, endorsed by or
supported by Hyundai Motor Company or any of its subsidiaries. "Hyundai", "Ioniq" and
"Bluelink" are trademarks of their respective owners and are used here only to describe
compatibility.

The app uses Hyundai's European Bluelink service in ways Hyundai doesn't document. That
service can change or stop working without notice, and using it outside Hyundai's own apps
may be against Hyundai's terms. Remote commands (climate, locks, charging, departures) can
fail, be delayed or be refused. Check the car yourself before relying on it, especially for
locking and unlocking. Don't rely on the app where safety is involved.

The software is provided "as is", without warranty of any kind, under the Apache License 2.0
(see `LICENSE`). You use it entirely at your own risk.

This app was developed with the help of AI coding assistants.

## Build

JDK 21 (Android Studio's JBR works) and Android SDK platform 35.

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug     # debug build: com.ioniqquick.debug
.\gradlew.bat assembleRelease                     # release build: com.ioniqquick, R8-shrunk
```

Release signing is read from `~/.android/ioniquick-release/signing.properties`, which
contains `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. Override the location
with `-PioniquickSigning=<path>`. The keystore and passwords are never stored in this repository.
