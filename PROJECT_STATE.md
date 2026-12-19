# PROJECT_STATE

Project: Spin Overlay (Android, Kotlin, minSdk 26, targetSdk 34, Gradle Kotlin DSL)

## Status
- All source files, resources, manifest and Gradle files are written.
- Compiles: GitHub Actions `assembleDebug` succeeded (run for commit 92b406a); APK published as a GitHub Release.
- Not yet tested on a real device, see TODO.md.

## Architecture
- `MainActivity` - UI, permissions flow (overlay + notifications), image picking, settings sliders.
- `OverlayService` - foreground service (specialUse), WindowManager overlay, drag in calibration
  mode, notification with Hide/Show and Stop actions.
- `SpinningImageView` - Camera + Matrix rotateY, Choreographer loop, no per-frame allocation.
- `SettingsRepository` - SharedPreferences; position stored as % of screen width/height.
- `ImageStorage` - copies the chosen image to filesDir as PNG (alpha kept), downsampled to <= 1024 px.

## Source of truth
Code in `app/src/main/java/com/example/spinoverlay/`. Verify this document against the code when
starting a new session.
