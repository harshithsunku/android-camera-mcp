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

## App screens

1. **Connection**
   - Gateway host
   - Gateway TCP port
   - Connect/disconnect
   - Connection status and last error
2. **Camera**
   - Available camera list
   - Capability summary
   - Manual test capture
   - Preview while user is configuring
3. **Agent status**
   - Registered device ID/name
   - Current command / stream state
   - Last heartbeat
   - App version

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
