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

## 2.0
- Optional automatic tracking: MediaProjection screen capture (explicit consent), ImageReader on a
  dedicated HandlerThread, OpenCV template matching, Kalman smoothing, tracking-loss recovery.
- Manual target selection on a frozen frame (notification action "Select brawler").
- Tracking offset X/Y sliders; calibration drag sets the offset while tracking.
- Foreground service type mediaProjection (Android 14); OpenCV 4.9.0 dependency.
- Kalman filter unit tests; CI now runs them.
- Existing rotation, size, opacity, bobbing, calibration and notification controls unchanged.

## 2.0.1
- Fixed install failure "conflicts with an existing package": debug APKs are now signed with a fixed debug keystore (app/debug.keystore), so every CI build can update the previous one in place.
  Note: the first install after this change needs the old app uninstalled once (it was signed with a different random key).
