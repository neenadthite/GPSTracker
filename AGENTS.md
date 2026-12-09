# GpsTracker

## Current compatibility and mode (v1.2)

- minSdk is now 22 (Android 5.1 OPPO 1201); newer Android phones remain supported.
- Current app is SMS-only: server fields are hidden and position/event uploads are disabled. Firebase is deferred.
- API 22 permissions are installation-time; runtime permission controls appear on API 23+, background location on API 29+, notification permission on API 33+.
- Foreground-service startup and notification builders/channels are version-guarded. Android 5.1 uses startService followed by startForeground and legacy notifications.
- Verified assembleDebug and lintDebug; APK signature verification for API 22 confirms v1 signing. Physical OPPO GPS/background/SMS testing is still required.

Native Java Android app (minSdk 29, Android 10 Nokia 3.1 Plus) that turns a phone into a GPS tracker with geofencing, plus a zero-dependency Python server and a Leaflet/OpenStreetMap web dashboard. No third-party runtime dependencies in the app or server.

## Architecture

- App: foreground `TrackerService` (location type) registers GPS + network providers, ~60s/15m intervals. Each fix is POSTed as JSON to `<serverUrl>/api/location` with optional `X-Token` header.
- Geofence: computed on-device (`distanceTo` vs saved center+radius). Enter/exit -> local notification + SMS to configured number (rate-limited 5 min) + geofence event POST to the server.
- Server (`server/server.py`): stdlib-only HTTP server. POST /api/location ingests positions and geofence events; GET /api/latest, /api/track, /api/events, /api/state; serves `dashboard.html` at /. Persists to `data.json`. Optional shared secret via GPSTOKEN env var.
- Dashboard (`server/dashboard.html`): Leaflet map, live marker, track polyline, last-10 geofence events. Optional geofence circle overlay via URL params `?flat=<lat>&flon=<lon>&fradius=<m>`.

## Build and verification

- Open in Android Studio; build with `gradlew.bat assembleDebug lintDebug` (JAVA_HOME = Android Studio jbr, ANDROID_HOME = local SDK).
- Debug APK: app/build/outputs/apk/debug/app-debug.apk.
- Lint passes with 0 errors (warnings only: deprecated APIs, i18n, missing icon).

## Device setup

1. Install APK, open app, set server URL (http://host:port), optional token, alert SMS number.
2. Grant permissions in order: fine location -> background location ("Allow all the time") -> SMS -> notifications.
3. Set geofence center ("Use last GPS fix" or manual) + radius (min 20 m), enable the switch.
4. Start tracking. Persistent notification indicates the service is running.
5. Indoors, fixes come from the network provider and may be coarse; GPS needs sky view.

## Server deploy

- Local test: install Python 3, `cd server; python server.py`, open http://localhost:8080. Set `GPSTOKEN` env var to require the token.
- Free cloud (Render, PythonAnywhere, Railway etc.): deploy `server/` as a Python service; start command `python server.py`; set env `PORT`/`GPSTOKEN` as required by the host. Free tiers may sleep when idle - missed uploads during sleep are not retried (app uploads the latest fix only).
- Not yet verified end-to-end on device or cloud; no Python runtime was available on the dev PC.

## Security notes

- Set GPSTOKEN on the server and the same token in the app; without it anyone can POST positions to a public server.
- Use HTTPS in cloud deployments (most free hosts terminate TLS) - HTTP exposes location data in transit.
- Server GET endpoints are unauthenticated by default; add a front proxy or query token if the dashboard must be private.
- SMS alerts cost money and are rate-limited; sender number filtering is not used (no incoming SMS in this app).
