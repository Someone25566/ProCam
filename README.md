# ProCam

A camera app for Android built to replace the one that came with the phone — including everywhere
another app asks for a photo.

Version 1.0.2 (versionCode 33). Package `app.procam`. Android 8.0 (API 26) and up, built against
API 34. The signed APK is attached to the [latest release](../../releases/latest).

## What it does

- **Takes over the camera role.** It registers for the system camera intents —
  `STILL_IMAGE_CAMERA`, `STILL_IMAGE_CAMERA_SECURE`, `VIDEO_CAMERA`, `IMAGE_CAPTURE`,
  `VIDEO_CAPTURE` — so other apps that request a picture can be handed ProCam instead of the
  stock camera.
- **Frames generated up to 60 fps.** The preview is interpolated between the frames the camera
  actually delivers, with a clock that keeps the output rate steady even when the sensor does not.
- **Two cameras at once.** Front and back captured together, from the same shutter press.
- **Stabilisation, aspect ratio and flash control** while recording.
- **Processed photos.** Each capture is upscaled and colour-corrected after the shutter, with a
  small progress indicator while it runs.
- **Defect mapping.** Sensor defects are mapped and corrected so they do not repeat in every photo.
- **QR reading** with a frame drawn around the code in the style of the iPhone camera. The link is
  shown to tap; the frame is never burned into the saved photo.
- **Bluetooth flash** support for external BLE light units.
- **Themes**, an orientation tracker that keeps the frame upright, and a viewer for recent shots.

## Building it

Read this before you try: **the Gradle files in this repository describe the project, but the
builds shipped so far were not made with Gradle.** They were produced with a direct
`kotlinc` → `d8` → `aapt2` → `apksigner` pipeline, because the machine that built them had no
Gradle installation. The Gradle setup here (Android Gradle Plugin 8.2.2, Kotlin 1.9.22, JDK 17,
compileSdk 35) is the intended one, but it has not been run end to end, and there is no Gradle
wrapper checked in.

So: `./gradlew assembleRelease` will not work as-is. Either generate the wrapper with a local
Gradle 8.x (`gradle wrapper`) and try `./gradlew assembleRelease`, or build the way the shipped
APK was built. If you do get Gradle running, the app should behave exactly as the release does —
but that is a claim only a successful build would support, so treat it as untested.

Signing is optional and external: `app/build.gradle.kts` reads `keystore.properties` if it exists
(gitignored, see `keystore.properties.example`) and signs the release with it. Without the file
the release variant builds unsigned. The key the published APK is signed with is private and is
not in this repository.

## Where the code is

```
app/src/main/java/app/procam/
  MainActivity.kt        the screen, the shutter, the mode switches
  CameraController.kt    camera open/close, two-camera capture, flash
  FrameGen.kt, Interp.kt, FrameClock.java   frame generation and pacing
  PhotoProcessor.kt, Enhance.java           post-capture upscale and colour
  DefectMap.kt, DefectFix.kt                sensor defect mapping and correction
  QrScan.java, QrMap.java                   QR detection and the highlight frame
  BleFlash.kt            Bluetooth flash units
  OrientationTracker.kt  keeping the frame upright as the phone turns
  OverlayView.kt, PreviewFit.java, Theme.kt, Media.kt, Meta.kt, PhotoViewer.kt
```

## Tests

There are regression tests for the camera pipeline, the QR reader and the photo processing in the
builder's own harness. They are not in this repository, so a clone has no test suite of its own.

## Licence

No licence file is included: the code is published for reading and for building, and all rights
stay with the author. If you want to reuse it, ask.

---

Built by [Youssef Sameh Salah](https://youssefsalah.pythonanywhere.com/) in Cairo.
