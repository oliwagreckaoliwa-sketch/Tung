# PROJECT_STATE

Project: Spin Overlay (Android, Kotlin, minSdk 26, targetSdk 34, Gradle Kotlin DSL)

## Status
- All source files, resources, manifest and Gradle files are written.
- v2.0: manual positioning kept; optional auto-tracking added (MediaProjection + OpenCV 4.9.0).
- CI (GitHub Actions) ran `testDebugUnitTest` + `assembleDebug` successfully for commit 2da1abf; APK in Release build-5.
- NOT yet tested on a real device: tracking quality, Share-one-app behaviour on the user's phone, rotation, notification actions.

## Architecture
- `MainActivity` - UI, permissions flow (overlay + notifications), image picking, settings sliders.
- `OverlayService` - foreground service (specialUse), WindowManager overlay, drag in calibration
  mode, notification with Hide/Show and Stop actions.
- `SpinningImageView` - Camera + Matrix rotateY, Choreographer loop, no per-frame allocation.
- `SettingsRepository` - SharedPreferences; position stored as % of screen width/height.
- `ScreenCaptureSession` - MediaProjection + VirtualDisplay + ImageReader on a `SpinCapture` HandlerThread; latest-frame only; single-slot mailbox to the main thread.
- `BrawlerTracker` - OpenCV TM_CCOEFF_NORMED inside a Kalman-predicted window; base + adaptive template; TRACKING / SEARCHING / LOST states; real match score as confidence.
- `AxisKalman` - allocation-free constant-velocity filter (unit tested).
- `TargetSelectionOverlay` - full-screen picker on a captured frame.
- `ImageStorage` - copies the chosen image to filesDir as PNG (alpha kept), downsampled to <= 1024 px.

## Source of truth
Code in `app/src/main/java/com/example/spinoverlay/`. Verify this document against the code when
starting a new session.
