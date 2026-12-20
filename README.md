# Spin Overlay

A purely cosmetic Android app that floats a transparent PNG of your choice over other apps (for
example a mobile game), spinning in pseudo-3D around its vertical axis. The back side is shown as a
mirrored copy of the image.

Screen capture is **optional** and used only for the auto-tracking feature (see below), after
Android's own consent dialog. The app does not use accessibility services, does not read other
apps' memory or data, does not detect or automate anything in the game, has no `INTERNET`
permission (nothing leaves the device) and contains no analytics. No image is bundled: you pick
your own.

- Kotlin, minSdk 26, targetSdk / compileSdk 34, Gradle Kotlin DSL (AGP 8.5.2, Gradle 8.7, JDK 17)
- OpenCV 4.9.0 (Maven Central) for the tracker; the APK is about 40 MB because of its native libraries

## Open the project

1. Install **Android Studio** (Koala or newer; it bundles JDK 17).
2. `File > Open...` and select the `SpinOverlay` folder (the one containing `settings.gradle.kts`).
3. Wait for the Gradle sync to finish. Android Studio downloads Gradle 8.7 and the Android SDK 34
   platform if they are missing (accept the licence prompts).

## Build a debug APK

- In Android Studio: `Build > Build Bundle(s) / APK(s) > Build APK(s)`.
- Or from a terminal in the project folder (needs the Android SDK; set `sdk.dir` in
  `local.properties` or the `ANDROID_HOME` variable):

  ```
  gradle wrapper --gradle-version 8.7   # once, only if the ./gradlew script is missing
  ./gradlew assembleDebug               # Windows: gradlew.bat assembleDebug
  ```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Install

- With a phone connected over USB (USB debugging on): press **Run** in Android Studio, or
  `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
- Or copy the APK to the phone and open it (allow "install unknown apps" for your file manager).

## First run

1. **Choose image**: pick a PNG with a transparent background. It is copied into the app's private
   storage and downsampled to at most 1024 px on its longest side; alpha is preserved.
2. Tap **Start overlay**.
3. The app explains why it needs "Display over other apps" and opens the system screen. Enable it
   for *Spin Overlay* and press back; the overlay then starts automatically.
4. On Android 13+ you are also asked for the notification permission. It is only used for the
   service notification (Hide/Show and Stop buttons). If you refuse, the overlay still works and you
   can stop it from the app.

## Calibrate the position over your brawler

1. Open your game, then pull down the notification shade, or just start in the app: turn on
   **Calibration mode** (Position section) while the overlay is running.
2. A dashed outline appears around the overlay. **Drag it** with one finger over the spot you want
   (touches on the outline are captured only while calibration is on).
3. Fine-tune with the **Horizontal / Vertical position** sliders in the app (0.5 % steps), or reset
   to the screen centre.
4. Turn **Calibration mode** off. The overlay is now fully touch-through: all taps and swipes go
   to the game underneath.

Position is stored as a percentage of the screen width and height, so it survives rotation and also
works on other phones. Landscape is supported; if the game runs in landscape, calibrate once in
landscape (the percentage is the same in both orientations, so a spot that is "centre-left" stays
centre-left).

## Other controls

- **Size** (percentage of the shorter screen side), **Spin speed** (negative = reverse, 100 % = one
  turn per second), **Opacity**, **Bobbing** (small up/down motion).
- **Notification**: *Hide/Show* toggles the overlay without opening the app; *Stop* ends the
  service and removes the overlay.

## Automatic tracking (optional)

Instead of placing the image by hand, the app can follow your character. You still choose the
target manually once; after that, computer vision keeps the image centred on it.

1. Start the overlay as usual.
2. Tap **Start auto-tracking**. Read the explanation, then in **Android's** dialog choose
   **Share one app** and pick your game. Android 14 or newer is needed for this option.
3. Switch to your game and pull down the notification shade. Tap **Select brawler**.
4. The screen shows a frozen picture of the game. Drag a box around **your own character**
   (tight around the body, with some detail inside) and tap **Confirm**.
5. The image now follows the character. Use **Tracking offset X/Y** (or Calibration mode and
   drag) to shift the image onto the character's body.

Status line in the app: *following the target (confidence NN%)* is the real match score of the
last frame; *searching* means the character is briefly not found and the position is
extrapolated; *lost* hides the image until the character is found again or you select it again.

How it works (all on-device, in memory): MediaProjection -> VirtualDisplay -> ImageReader on a
dedicated `SpinCapture` thread (always the newest frame, old frames are dropped) -> OpenCV
normalised template matching inside a small window predicted by a Kalman filter -> position sent
to the main thread (one pending update at a time) -> the overlay window is moved. The tracker
follows only the box you selected; a similar-looking character elsewhere does not take over.

### Limitations (please read)

- **Share one app matters.** If you share the *entire screen*, the spinning image is part of the
  captured picture and covers the character, so the tracker keeps losing it. The app warns you
  when this pattern appears. On Android 13 or older only the entire screen can be shared, so
  tracking is unreliable there. Some phone makers may not offer "Share one app" at all.
- Tracking is template based: it follows the character's look. Heavy visual effects, the
  character leaving the screen, a very different pose or a long loss can require selecting the
  target again. Rotating the phone also requires selecting again.
- The image is drawn about 70 ms ahead of the measured position to hide capture delay; a fast
  character can still slightly lag behind.
- Android asks for consent each time you start tracking, and shows a "recording/casting"
  indicator while it runs. Stopping from the app, the notification or Android's indicator
  ends capture immediately.
- This feature was verified to build and pass its unit tests in CI, but it has **not** been
  tested on a real device or in a real game yet.

## Project layout

```
SpinOverlay/
  settings.gradle.kts, build.gradle.kts, gradle.properties
  gradle/wrapper/gradle-wrapper.properties
  app/build.gradle.kts
  app/src/main/AndroidManifest.xml
  app/src/main/java/com/example/spinoverlay/
    MainActivity.kt         UI, permissions flow, image picking, tracking controls
    OverlayService.kt       foreground service, WindowManager overlay, drag, notification,
                            capture/tracking lifecycle
    SpinningImageView.kt    Camera + Matrix Y-axis spin, Choreographer loop, no per-frame allocation
    SettingsRepository.kt   SharedPreferences-backed settings (position as % of screen)
    ImageStorage.kt         safe import / downsampled loading of the chosen image
    ScreenCaptureSession.kt MediaProjection + ImageReader + HandlerThread capture pipeline
    BrawlerTracker.kt       OpenCV template tracker with loss handling
    AxisKalman.kt           allocation-free Kalman filter (position + velocity)
    TargetSelectionOverlay.kt  full-screen picker to draw the box around your character
    TrackingModels.kt       TrackingStatus and TrackSample
  app/src/main/res/...      layout, strings, theme, launcher + notification icons
```

## Notes

- Some phone makers add extra battery or "pop-up window" restrictions. If the overlay disappears
  after a while, exempt *Spin Overlay* from battery optimisation in system settings.
- Some games or devices hide overlays on top of secure windows; that is a system rule and cannot be
  bypassed by this app.
