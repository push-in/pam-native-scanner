# Changelog

## Unreleased

### Fixed

- `ScannerView`: a scanner with an `onError` handler and no `onResult` (or a `<QrScanner>` with
  `@failure` and no `@detected`) got every successful read as an error,
  `onError(ScannerEventKind::Detected, 'Scanner failure')`. A detection now goes to `onResult`
  only and is ignored without one; `onError` receives permission and camera failures only.

### Changed

- Android: CameraX 1.6.1 → 1.7.0 (`camera-camera2`, `camera-lifecycle`, `camera-view`), together
  with `pushinbr/pam-native-camera` and `pushinbr/pam-native-media`, so an app that installs more
  than one of them runs the CameraX version each was tested with. No code change.

### Tests

- Android: the rotation contract also turns the display 180 degrees (landscape to upside-down
  landscape) and checks that the analysis' `targetRotation` follows it. Such a turn changes only
  the window configuration: the Activity gets no `onConfigurationChanged`, but its views do, and
  the scanner view already followed it there since 0.5.2. The source comment that said otherwise
  is corrected. No behaviour change.

### Documentation

- README: the PAM Native row of the requirements table says 1.53.0 to < 2.0.0, the range of
  `pam-native.plugin.json`. It said 0.8.0 to < 2.0.0, so a project on an older core read that the
  plugin was compatible and Composer and `pam` refused it (push-in/pam-team#147).

## 0.5.2 - 2026-12-10

- Android: the scanner's frames follow a rotation made while it is open. PAM's Activity handles
  rotation in place, so the CameraX `ImageAnalysis` outlived the rotation and kept the one it was
  bound with: ML Kit got each frame with the `rotationDegrees` of bind time, not of now. CameraX
  expects the app to update it when configChanges are overridden. While the scanner is in a
  window, a turn of the display (the configuration change, or a `DisplayListener` for a
  180-degree turn) and the device's rotation (`OrientationEventListener`, for a locked
  orientation) update the analysis' `targetRotation`; each source moves it only when its own
  value changes, so a display callback for refresh rate or HDR does not undo the device's
  rotation. A rebind starts with the current one, and nothing listens while the scanner is
  detached. `AnalysisRotation` maps the device's degrees with the 45/135/225/315 boundaries of
  CameraX's orientation guide (JVM tests). Google Play's adaptive app quality, tier 3.

## 0.5.1 - 2026-11-17

- Android 7.0/7.1 support: the plugin declares minSdk 24 and every newer Android API it uses has a version check and fallback. Requires PAM Native 1.53.1 or later.

## 0.5.0 - 2026-11-15

- Android uses the unbundled ML Kit barcode scanner from Google Play
  services: apps no longer ship `libbarhopper_v3.so` and its models (~5 MB
  per ABI installed, 4.9 MB on arm64). Play installs the model with the app
  (`com.google.mlkit.vision.DEPENDENCIES`); a sideloaded app requests it
  when a scanner opens, and camera frames analysed before it arrives are
  skipped without failure events. Devices without Google Play services
  cannot scan.

## 0.4.0 - 2026-10-13

- Add offline QR PNG generation and scoped temporary-file release for Android and iOS. Enforce payload/dimension limits, bounded cache cleanup and roundtrip contract tests.


## 0.3.2 - 2026-09-06

- Decode QR images selected with PAM Native `Files::pick()` through bounded,
  traversal-safe `pam-file:///...` references on Android and iOS.

## 0.3.1 - 2026-09-06

- Add the declarative `<QrScanner>` template tag with detected and failure events.

## 0.3.0 - 2026-09-06

- Add lifecycle-safe native camera scanning with bounded duplicate retention.
- Add `QrImages::decode()` for bounded local QR image recognition on Android and iOS.
- Certify Android image recognition and camera lifecycle on a physical device.

## 0.2.0 - 2026-09-05

- Support PAM Native 0.8 through 1.x on PHP 8.5.

## 0.1.0 - 2026-08-01

- Initial public release of the documented PAM Native package contract.
- Add bounded input validation, sequential integer protocol enums, automated
  package tests, and PHP 8.4/8.5 continuous integration.
