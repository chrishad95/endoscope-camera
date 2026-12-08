# Endoscope Viewer: Android App Specification

## 1. Overview

A simple Android app that connects to a USB-C endoscope camera (camera on a cable, plugged directly into the phone) and lets the user:

1. See the live camera picture full screen.
2. Turn the endoscope's LED light on/off and adjust its brightness.
3. Capture still images and save them as JPG files.
4. (Stretch goal) Record video and save it as MP4.

The app is for personal use. It should be fast, reliable, and minimal: plug in, see the picture, take pictures.

## 2. Hardware and Platform

- **Camera:** endoscope/borescope on a cable, connected over USB-C (USB host mode / OTG). Assumed to be a USB Video Class (UVC) device, but this MUST be verified in Milestone 0.
- **Phone:** Android, min SDK 26 (Android 8.0), target the latest stable SDK.
- **Language/tooling:** Kotlin, Android Studio, Gradle (Kotlin DSL).
- **UI:** Jetpack Compose or XML views. Choose whichever integrates most easily with the camera preview surface.

## 3. Functional Requirements

### FR-1 Device detection and connection
- App detects when the endoscope is attached, including when the app is launched by plugging the device in (use a USB device-attached intent filter with a `device_filter.xml`).
- App requests USB permission for the device and shows a clear "Connect your endoscope" screen when nothing is attached.
- App handles hot-unplug gracefully: stops preview, releases resources, returns to the waiting screen with no crash.
- App handles reconnecting without needing a restart.

### FR-2 Live preview
- Show the live feed full screen, correct orientation (support both portrait and landscape; allow a manual rotate/flip control since endoscope images are often mirrored or rotated).
- Choose the highest supported resolution by default, with a settings option to pick another resolution/frame rate from those the camera reports.
- Target a smooth preview (at least 15 fps, ideally 30) with low latency.
- Pinch-to-zoom (digital) on the preview is a nice-to-have.

### FR-3 LED control
- A control to turn the LED on/off and, if supported, adjust brightness.
- **Important:** how LED control works on these cameras varies and cannot be assumed. See Section 6 (LED discovery). If the LED turns out to be hardware-only (a wheel or switch on the cable), the app must say so clearly rather than show a non-working control.
- LED state should persist between sessions (re-apply the last setting on connect, if the hardware allows it).

### FR-4 Still image capture
- A large capture button takes a still image from the current stream at the best available resolution.
- Save as JPG (quality about 95) into `Pictures/EndoscopeViewer/` using MediaStore (scoped storage, no legacy storage permission).
- File names: `endo_YYYYMMDD_HHMMSS.jpg`.
- Brief visual feedback (flash or toast) and a small thumbnail of the last capture that opens it in the system gallery.

### FR-5 Video recording (stretch goal)
- A record button toggles recording; show a recording indicator and elapsed time.
- Save as MP4 (H.264) into `Movies/EndoscopeViewer/` using MediaStore.
- Recording must not freeze the preview. Audio is not required.
- If the library offers built-in recording, prefer it. Otherwise use MediaCodec + MediaMuxer.

### FR-6 Settings (simple)
- Resolution / frame rate, rotation, mirror/flip, JPG quality, and a toggle to keep the screen on while connected.

## 4. Non-Functional Requirements

- No internet permission, no ads, no analytics, no accounts.
- Request only needed permissions: `CAMERA` (Android requires this for USB cameras to be opened by apps targeting recent SDKs), `FEATURE_USB_HOST` declared as required.
- Keep the screen awake during preview.
- Release the camera and USB resources correctly on pause/stop, background, and device unplug.
- No crashes on rapid plug/unplug, app backgrounding, or screen rotation.

## 5. Suggested Technical Approach

- Use an existing open-source Android UVC library rather than writing USB video from scratch. Candidates to evaluate, checking which is maintained and builds with current Gradle/NDK:
  - AUSBC (AndroidUSBCamera) by jiangdongguo
  - UVCCamera by saki4510t (and its maintained forks)
- Architecture: single-activity, simple MVVM. A `CameraManager` wrapper class isolates the library so it can be swapped later.
- Render preview to a `SurfaceView`/`TextureView` (or the library's own view).
- Capture stills by grabbing a frame from the stream (or the library's capture API) and encoding to JPG.
- Coroutines for background work (saving files, USB operations). Never block the main thread.

## 6. LED Control: Discovery Plan (Milestone 0)

On many endoscopes the LED is controlled through a vendor-specific command or a UVC extension unit, and on some it is only a physical dial. Before building the LED feature, determine which:

1. **Enumerate UVC controls.** Build a small test screen that lists every control the camera exposes (brightness, contrast, gain, etc.) and every USB interface/endpoint/extension unit. Log the full USB descriptors.
2. **Try the standard controls.** Some cameras wire the LED to a standard control such as backlight compensation, gain, or an exposure setting. Test each and watch the LED.
3. **Look for extension unit / vendor commands.** If nothing standard works, inspect the vendor's original app: decompile the APK (jadx) and search for `controlTransfer`, `UsbDeviceConnection`, `sendCommand`, `led`, `light`, `xu`, `extension`. Note the `bmRequestType`, `bRequest`, `wValue`, `wIndex`, and data bytes used for LED on/off and brightness.
4. **Optionally capture USB traffic** from the original app using a PC-side USB analyzer or Android developer tools, and compare on/off/brightness transfers.
5. **Implement** the discovered command in the app using `UsbDeviceConnection.controlTransfer` (or the library's extension-unit API).
6. **If the LED is hardware-only,** remove the LED control from the UI and document that in the README.

The output of this milestone is a short `LED_NOTES.md` recording the exact commands that work.

## 7. UI Layout

- Full-screen preview.
- Overlay controls (semi-transparent, auto-hide after a few seconds of inactivity, tap to show):
  - Bottom center: large capture (shutter) button.
  - Next to it: record button (if FR-5 is implemented).
  - Side or top: LED toggle with brightness slider, rotate/flip, settings.
  - Bottom corner: last-capture thumbnail.
- Waiting screen when no device is attached, with a short instruction and a troubleshooting hint (cable, OTG support, permission).
- Light and dark theme follows system.

## 8. Error Handling

- No device: waiting screen.
- Permission denied: explain why it is needed and offer a retry button.
- Camera open failure: show the error and a retry button; log details with Logcat.
- Storage failure: toast with the reason.
- Unsupported device: show the USB vendor/product ID and the list of formats found.

## 9. Acceptance Criteria

- Plug in the endoscope; app launches or shows the picture within about 3 seconds of permission being granted.
- Unplug and replug 10 times in a row with no crash and the preview recovering each time.
- Capture 20 stills in a row; every file appears in the gallery and opens correctly.
- LED control works as determined in Milestone 0, or is clearly documented as unsupported.
- Rotating the phone and backgrounding the app do not break the preview.
- (Stretch) A 2-minute recording plays back correctly in the gallery with smooth video.

## 10. Milestones

0. **Discovery:** project skeleton, USB attach handling, list UVC controls and descriptors, test LED approaches, write `LED_NOTES.md`.
1. **Preview:** connect, permissions, live preview, hot-unplug handling.
2. **Capture:** JPG capture to MediaStore, thumbnail, gallery open.
3. **LED:** implement the working LED control from Milestone 0.
4. **Settings and polish:** resolution, rotation/flip, auto-hide controls, keep-screen-on.
5. **Video (stretch):** MP4 recording.

## 11. Open Questions (to resolve during Milestone 0)

- Is the camera a standard UVC device? What are its vendor/product IDs, supported resolutions, and formats (MJPEG/YUV)?
- Does the LED respond to a UVC control or a vendor command, or is it hardware-only?
- Which UVC library builds and runs best on the target phone?
- Does the phone supply enough power over USB-C with the LED on?
