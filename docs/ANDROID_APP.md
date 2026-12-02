# Android App Plan

## Platform and build

- Native Android app, Kotlin.
- APK output.
- GitHub Actions is the required build mechanism.
- Start with a debug APK artifact. Production signing and Play Store distribution are later concerns.
- Commit the Gradle wrapper; CI must use it rather than installing an arbitrary Gradle version.

## Camera API

Use Camera2 when fine-grained controls are a priority. CameraX can simplify preview and lifecycle management, but verify that it does not prevent access to required Camera2 controls.

Important Camera2 areas to investigate:
- `CameraManager` and `CameraCharacteristics`
- `SCALER_AVAILABLE_MAX_DIGITAL_ZOOM`
- `CONTROL_ZOOM_RATIO` where supported
- `LENS_INFO_MINIMUM_FOCUS_DISTANCE`
- `CONTROL_AF_MODE`
- `SENSOR_INFO_EXPOSURE_TIME_RANGE`
- `SENSOR_INFO_SENSITIVITY_RANGE`
- flash availability and torch control

The exact feature set depends on Android version, OEM implementation and active camera.

## App screens (v0.5.1)

Material 3 navigation shell with four dedicated bottom-navigation tabs so each area has full screen space instead of one long scrolling screen:

1. **Camera (`HomeFragment`)**
   - Status card: colored state dot (grey stopped, amber connecting, green online, red waiting), uptime, detail, active command, camera errors, quick **Connect / Disconnect / Settings** buttons, gateway, last contact, commands ok/failed, last command, stream state, and phone battery/thermal summary.
   - Battery optimization warning banner (only shown when battery optimization is enabled).
   - Spacious **Latest Capture** preview (tap to open in Operation Detail), **Test capture**, and **History** shortcut.
2. **History (`HistoryFragment` + `HistoryDetailActivity`)**
   - Persistent SQLite history (`databases/history.db`) + private JPEG storage (`files/history_images/`) recording AI captures, previews, ML Kit analyses, manual test captures, and hardware control commands.
   - Configurable retention limit (default **200** recent operations, configurable `10–2000` in Settings); older rows and their JPEG files are pruned automatically.
   - Filter chips (**All**, **Images**, **Controls**, **Errors**), storage summary, and **Clear** action.
   - Tapping any entry opens **Operation Detail**: full-resolution image viewer, structured metadata, **Share** (via `FileProvider`), **Save to Photos** (`MediaStore`), **Delete**, and **View in Logs** (deep-links to `LogActivity` filtered by `request_id`).
3. **Logs (`LogsFragment` + `LogActivity`)**
   - Full-height live SQLite log viewer with search, level filter chips (**All**, **Info+**, **Warn+**, **Errors**), **This run** toggle, **Pause/Resume**, tap row for full stack trace, and **Full view** (`LogActivity` with Share / Copy / Delete all).
4. **Settings (`SettingsFragment`)**
   - **Gateway Connection**: host & port (locked while connected), **Discover** (mDNS `_android-camera-mcp._tcp`), **Save**, and **Connect / Disconnect**.
   - **AI Capture & Action History**: enable/disable toggle, save preview/analyze frames toggle, preset chips (`50 / 100 / 200 / 500 / 1000`) + custom numeric limit (`10–2000`), storage readout, and **Clear**.
   - **Device & Permissions**: Device ID, camera permission status, battery optimization exemption (**Allow background running**).
   - **Cameras & Capabilities**: full per-lens zoom/resolution/control list.

The foreground notification shows the connection state and has a Disconnect action.

## Logs

All levels (DEBUG, INFO, WARN, ERROR) are stored in SQLite: `databases/logs.db`, table `logs`.

| Column | Meaning |
|---|---|
| `id` | autoincrement, also the upload order |
| `ts` | epoch ms |
| `level` | `android.util.Log` priority: 3 DEBUG, 4 INFO, 5 WARN, 6 ERROR |
| `tag`, `message`, `stack` | log line; `stack` holds the exception stack trace |
| `request_id` | `req-…` taken from the message, so one command can be traced |
| `session` | random id per app process run |
| `thread` | thread name |
| `synced` | 0 until uploaded (for the future server sync) |

- Lines are written in batches every ~300 ms on a background thread; a failed write never affects the app.
- Retention: 7 days, at most 100,000 rows (oldest deleted first, synced or not).
- `LogStore.unsynced(limit)` and `LogStore.markSynced(ids)` are ready for an uploader; nothing uploads yet.
- Crash: an uncaught exception is written to `files/logs/crash.txt` (a dying process cannot be trusted to finish a database write). The next launch imports it into the database (tag `Crash`, level ERROR, report in `stack`) and shows it once in a dialog.
- Logcat still gets every line, tags start with `CamAgent.` (`adb logcat -s 'CamAgent.*'`).
- Debug builds can pull the database: `adb exec-out run-as com.androidcameramcp.agent.debug cat databases/logs.db > logs.db` (close the app first, or also pull `logs.db-wal`).

## Permissions and lifecycle

- Request `CAMERA` at runtime.
- Request network access through manifest permissions.
- Keep camera inactive when idle.
- If the app must keep a camera session active while backgrounded, use a foreground service and comply with current Android foreground-service camera restrictions and notification requirements.
- A user-visible foreground notification should make active camera use clear.
- Handle permission revocation, camera privacy toggle, camera contention and thermal throttling.

## Network behavior

- User configures gateway address in MVP.
- Android initiates TCP connection.
- Retry with exponential backoff and jitter.
- Re-register after reconnect.
- Do not reconnect in a tight loop.
- Show actionable connection errors.

## GitHub Actions APK build

The included workflow is a template. It assumes a standard Gradle Android project will be added at repository root and that the Gradle wrapper is committed.

Expected artifact path:
`app/build/outputs/apk/debug/app-debug.apk`

When implementation begins, pin action versions and use a JDK compatible with the selected Android Gradle Plugin. Add Gradle caching after the first successful build if desired.


## Log upload

After registration the agent uploads batches of unsynced SQLite log rows (`type: logs`) every ~60 s. The gateway replies with `logs_ack` and the phone marks those ids synced.
