# Freewheel

An open-source Android companion app for iGPSPORT bike computers – a replacement
for the vendor app, reduced to what matters:

- **Import rides** from the device as FIT files (over Bluetooth LE, no cloud account)
- **Send routes** to the device: any GPX file (e.g. exported from Komoot and shared
  to the app) or your Strava routes
- **Receive GPX from a computer**: *Routes → Receive from computer* starts a small web
  server in the local Wi-Fi; open the shown address in a browser and drop GPX files there,
  or `curl -T route.gpx http://<phone>:8765/<token>/`. Stops after 10 minutes without a file.
- **Bike lights** (VS1200S and TL50 verified; other models of the same generation
  should work): battery, switch the mode, and the light's own settings such as light
  sensor, auto standby with waiting time or "off with the bike computer"
- **Upload rides** to Strava, using your own Strava API application, and/or to a
  self-hosted [Rydr](https://github.com/mindphluxnet/Rydr)
- **Automatic sync**: Android wakes the app when the paired bike computer is
  nearby; new rides are imported and uploaded, also right after a ride ends
- **Weather** on the device (optional): forecast from [Open-Meteo](https://open-meteo.com)
  for your approximate location. Only the coordinates, rounded to about 1 km,
  are sent to open-meteo.com; no account or API key is needed.

Developed and tested with a **BSC300T**. Other iGPSPORT models (BSC100/200/300/500,
iGS630/800, BiNavi) use the same protocol family and may work.

Not affiliated with iGPSPORT, Strava or Komoot.

## Status

Early but working: device sync (manual and automatic), FIT download, route
upload/delete, Strava OAuth/upload/routes, Rydr upload, time sync, weather. Uploads go through an
`UploadTarget` interface; Strava and Rydr share one client (`StravaApiClient`), since Rydr speaks Strava's API.

## Building

Requirements: Android SDK (compileSdk 37.1), JDK 17+.

```sh
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Strava

Create your own API application at <https://www.strava.com/settings/api> with
*Authorization Callback Domain* `localhost`, then enter Client ID and Secret in the
app's settings. Optionally put them into a git-ignored `strava.json`
(`{"client_id": "…", "client_secret": "…"}`) in the repository root to have them
prefilled in debug builds.

## Rydr

[Rydr](https://github.com/mindphluxnet/Rydr) is a self-hosted Strava alternative
with a Strava-compatible API. In Rydr, register Freewheel under *Settings → Apps*
(callback domain `localhost`), then enter the server address, Client ID and Secret
in the app's settings. Rides are uploaded to every connected service; Rydr
recognises rides it already has (e.g. from a Strava export).

## Translations

The app is available in English (default) and German and follows the system
language; on Android 13+ it can also be set per app under *Settings → Apps →
Freewheel → Language*. To add a language, copy
`android/app/src/main/res/values/strings.xml` to `values-<code>/strings.xml`
(e.g. `values-fr`), translate the texts and leave out entries marked
`translatable="false"`. The language picker updates itself at build time.

## Repository layout

| path | content |
|------|---------|
| `android/` | the app (Kotlin, Jetpack Compose, Nordic BLE library) |
| `android/app/src/main/java/org/freewheel/protocol` | pure-Kotlin protocol code, unit tested |
| `docs/PROTOCOL.md` | protocol notes |
| `poc/` | Python proof of concept (bleak) used to verify the protocol from a computer |

## Credits & license

The BLE protocol knowledge builds on the iGPSPORT support in
[Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) by Vitaliy Tomin,
Thomas Kuehne and contributors. Freewheel is licensed under the
[GNU Affero General Public License v3.0](LICENSE).
