# TODO

- [x] `assembleDebug` builds in GitHub Actions (verified).
- [x] Kalman unit tests run in CI (4 tests).
- [ ] Test auto-tracking on a real device in a real game: consent flow, Share one app (does the phone offer it?), selection overlay, following accuracy, loss/recovery, rotation, notification Select action.
- [ ] If whole-screen capture is the only option on the phone, consider a different approach to keep the overlay out of the captured picture.
- [ ] Test on a real device: overlay permission flow, touch-through, drag in calibration mode,
      rotation to landscape, notification Hide/Show and Stop.
- [ ] Optional: add a `gradlew` wrapper script and `gradle-wrapper.jar` (generate with
      `gradle wrapper --gradle-version 8.7`).
- [ ] User must uninstall the old app once; after that, updates install over the previous version (fixed debug key).
