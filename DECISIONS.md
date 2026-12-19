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
