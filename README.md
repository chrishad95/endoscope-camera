# Endoscope Viewer

A simple, ad-free Android app for USB-C endoscope cameras. Plug the camera into your phone, see the live picture, and save photos (and, eventually, video).

> **Status:** early development. The app is being built milestone by milestone following [`endoscope-app-spec.md`](endoscope-app-spec.md). Features listed below are goals until their milestones are complete.

## Features

- Live full-screen preview from a USB-C endoscope camera
- Capture still images as JPG
- Video recording as MP4 (stretch goal)
- Rotate / flip the image, choose resolution and frame rate
- No internet access, no ads, no analytics, no accounts

## Hardware

- An Android phone with USB-C and USB host (OTG) support
- A USB endoscope / borescope camera on a cable that connects over USB-C

The camera must be a USB Video Class (UVC) device. The tested camera (USB ID `0BDA:0561`, a Realtek-based "Generic HD Camera") controls its LED only with the switch and dial on the cable, so the app has no LED control. See [`LED_NOTES.md`](LED_NOTES.md) for the details.

## Requirements

- Android 8.0 (API 26) or newer
- To build: Android Studio (current stable release), JDK 17, Android SDK for the target API level

## Getting Started

```bash
git clone <your-repo-url>
cd <your-repo-folder>
```

1. Open the project in Android Studio and let Gradle sync.
2. Connect your phone with USB debugging enabled (or use a wireless debugging connection, since the USB-C port will be used by the endoscope).
3. Run the `app` configuration to install it.
4. Plug in the endoscope and grant the USB and camera permissions when asked.

## Usage

1. Plug the endoscope into the phone's USB-C port. The app can launch automatically when the camera is attached.
2. Use the on-screen controls:
   - **Shutter button:** save a JPG to `Pictures/EndoscopeViewer/`
   - **Record button:** start/stop an MP4 recording to `Movies/EndoscopeViewer/` (once implemented)
   - **LED:** use the switch and dial on the endoscope cable
   - **Rotate / flip / settings:** fix mirrored or rotated images and pick a resolution

## Project Documents

| File | Purpose |
|------|---------|
| [`endoscope-app-spec.md`](endoscope-app-spec.md) | Full specification: requirements, architecture, milestones, acceptance criteria |
| [`LED_NOTES.md`](LED_NOTES.md) | Milestone 0 findings: camera descriptors, UVC controls, and why the LED is hardware-only |

## Roadmap

- [x] **Milestone 0:** discovery: USB attach handling, list UVC controls and descriptors, find the LED command (result: LED is hardware-only)
- [ ] **Milestone 1:** live preview with permissions and hot-unplug handling
- [ ] **Milestone 2:** JPG capture saved via MediaStore, with thumbnail
- [ ] ~~**Milestone 3:** LED control~~ (not needed: the LED is controlled on the cable)
- [ ] **Milestone 4:** settings and polish
- [ ] **Milestone 5:** MP4 video recording (stretch)

## Troubleshooting

- **Nothing happens when I plug in the camera:** confirm your phone supports USB host/OTG and try a different cable or adapter. Some cables are charge-only.
- **No picture after granting permission:** check Logcat for errors and make sure the camera is a UVC device. The debug screen from Milestone 0 lists the USB descriptors.
- **LED doesn't light:** check the switch and dial on the endoscope cable. The app can't control the LED on this camera.
- **Image is mirrored or upside down:** use the rotate/flip controls in settings.

## Development Notes

- Language: Kotlin; build system: Gradle (Kotlin DSL)
- The USB video handling uses an open-source UVC library, isolated behind a small `CameraManager` class so it can be swapped.
- Images and videos are saved with MediaStore (scoped storage), so no legacy storage permission is needed.
- Debugging while the endoscope occupies the USB-C port works best over wireless debugging.

## License

Not yet chosen. Add a `LICENSE` file before sharing or accepting contributions. Note that any UVC library you depend on has its own license terms that you should follow.

## Acknowledgements

- Open-source UVC camera libraries for Android that make USB camera access practical
