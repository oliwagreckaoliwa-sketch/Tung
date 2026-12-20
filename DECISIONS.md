# DECISIONS

- **SharedPreferences instead of DataStore**: synchronous reads in the service and a simple change
  listener give live updates of the overlay with no extra dependency.
- **Foreground service type `specialUse`** (Android 14 requires a type; no standard type fits a
  cosmetic overlay), with the `FOREGROUND_SERVICE_SPECIAL_USE` permission and a subtype property.
- **Overlay window is 1.4x the image size** so perspective enlargement and bobbing are never clipped.
- **Touch-through** via FLAG_NOT_TOUCHABLE outside calibration; calibration removes that flag and
  installs a drag listener. FLAG_NOT_FOCUSABLE and FLAG_NOT_TOUCH_MODAL are always set.
- **Back side = mirrored image**: Camera rotateY past 90 degrees mirrors the bitmap naturally.
- **No INTERNET permission, no analytics, no screen capture or accessibility APIs.**
- **Image stored as PNG in filesDir**, longest side <= 1024 px (power-of-two inSampleSize + scale).
- **Gradle wrapper jar not shipped**: Android Studio uses `gradle-wrapper.properties` directly.
- **CI build via GitHub Actions** with `gradle-version: 8.7` (no wrapper jar needed), because the authoring sandbox has no Android SDK.
- **Auto-tracking is optional and consent-based**: MediaProjection needs Android's own dialog each session; frames stay in memory, nothing is stored or sent; manual mode still works without it.
- **Own template tracker instead of cv::Tracker*** (CSRT/KCF are in opencv_contrib and not in the Android AAR; TrackerMIL gives no confidence value). TM_CCOEFF_NORMED gives an honest 0..1 score used for acceptance and shown in the UI.
- **Own tiny Kalman filter** (per axis, no allocation) instead of org.opencv.video.KalmanFilter: no JNI per frame, trivially unit-testable on the JVM.
- **Self-capture problem**: the overlay is part of a whole-screen capture and would cover the target. Mitigation: ask the user to choose "Share one app" (Android 14+), which excludes other apps' overlays. Not verifiable without a device; a loss-pattern detector warns the user if the overlay seems to be in the picture.
- **Capture downscaled to 720 px long side**; search window limited to 35% of the frame; strict thresholds (accept 0.60, re-acquire 0.72, after loss 0.78) so another similar character cannot take over.
- **Position drawn ~70 ms ahead** (velocity * latency) to hide capture delay.
- **Rotation drops the target** (coordinates change); user selects again.
- **Docs-only commits use [skip ci]** so the Release link stays valid.
- **Fixed debug keystore committed to the repo** (standard debug credentials, debug builds only): GitHub runners are fresh machines, so the auto-generated debug key differed per build and updates failed with a package conflict. This is not a release key and protects nothing; a release/Play build would need its own private key kept out of the repo.
