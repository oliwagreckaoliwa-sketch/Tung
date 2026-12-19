# CHANGELOG

## 1.0 (initial)
- Foreground overlay service with TYPE_APPLICATION_OVERLAY, touch-through by default.
- Spinning pseudo-3D image view (Camera + Matrix), mirrored back side, bobbing option.
- Main screen: start/stop, image picker with preview, size / speed (reverse) / opacity sliders,
  bobbing, calibration mode, X/Y position sliders, reset to centre, visibility switch.
- Position stored as percentages of screen size; landscape supported.
- Notification actions: Hide/Show and Stop.
- Overlay and notification permission flow.

## 1.0.1
- Added GitHub Actions workflow (.github/workflows/build.yml) that builds the debug APK.
- CI: removed redundant setup-android step; debug APK is published as a GitHub Release.
