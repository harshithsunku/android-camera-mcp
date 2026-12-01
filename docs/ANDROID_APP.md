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

## App screen (v0.3.0)

One scrolling Material 3 screen with four cards:

1. **Status**
   - Colored state dot: grey not connected, amber connecting, green online, red waiting for gateway
   - Online duration, connection detail, command in progress, camera errors
   - Device ID, gateway, last contact (seconds since the last frame from the gateway)
   - Commands ok/failed, last command with result and duration
   - Stream state, battery / temperature / thermal status
2. **Gateway**
   - Host and port (locked while connected), Connect / Discover / Disconnect
   - "Allow background running" when battery optimization is on
3. **Camera**
   - Last picture, including the ones the AI took, with size, camera and time
   - Test capture
   - Camera list with zoom range, max JPEG size, controls, and whether live frames work
4. **Activity log**
   - Last 200 INFO/WARN/ERROR lines of the current run (warnings orange, errors red)
   - *All logs* opens the log screen; *Clear* empties this card only

The notification shows the connection state and has a Disconnect action.

**Log screen** (*All logs*): every stored row, newest first.
- Filter by level (All / Info+ / Warn+ / Errors), *This run*, and free text (message, tag, request id).
- New rows appear live; *Pause* freezes the list. Older rows load while scrolling.
- Tap a row for full time, thread, session, request id, message and stack trace; *This request* shows every line of that command.
- Menu: *Share* / *Copy* (current filter, up to 5,000 rows), *Delete all logs*.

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
