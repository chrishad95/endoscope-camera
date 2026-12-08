# Endoscope Viewer

A simple, ad-free Android app for USB-C endoscope cameras. Plug the camera into your phone, see the live picture, control the LED light, and save photos (and, eventually, video).

> **Status:** early development. The app is being built milestone by milestone following [`endoscope-app-spec.md`](endoscope-app-spec.md). Features listed below are goals until their milestones are complete.

## Features

- Live full-screen preview from a USB-C endoscope camera
- LED light control (on/off and brightness, if the hardware supports it)
- Capture still images as JPG
- Video recording as MP4 (stretch goal)
- Rotate / flip the image, choose resolution and frame rate
- No internet access, no ads, no analytics, no accounts

## Hardware

- An Android phone with USB-C and USB host (OTG) support
- A USB endoscope / borescope camera on a cable that connects over USB-C

The camera is assumed to be a USB Video Class (UVC) device. Whether the LED can be controlled from software depends on the specific camera. Some use a USB command, and others have a physical dial on the cable. See [`LED_NOTES.md`](LED_NOTES.md) once it exists.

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
   - **LED control:** turn the light on/off and adjust brightness (if supported by your camera)
   - **Rotate / flip / settings:** fix mirrored or rotated images and pick a resolution

## Project Documents

| File | Purpose |
|------|---------|
| [`endoscope-app-spec.md`](endoscope-app-spec.md) | Full specification: requirements, architecture, milestones, acceptance criteria |
| `LED_NOTES.md` | Findings on how the LED is controlled on the target camera (created in Milestone 0) |

## Roadmap

- [ ] **Milestone 0:** discovery: USB attach handling, list UVC controls and descriptors, find the LED command
- [ ] **Milestone 1:** live preview with permissions and hot-unplug handling
- [ ] **Milestone 2:** JPG capture saved via MediaStore, with thumbnail
- [ ] **Milestone 3:** LED control
- [ ] **Milestone 4:** settings and polish
- [ ] **Milestone 5:** MP4 video recording (stretch)

## Troubleshooting

- **Nothing happens when I plug in the camera:** confirm your phone supports USB host/OTG and try a different cable or adapter. Some cables are charge-only.
- **No picture after granting permission:** check Logcat for errors and make sure the camera is a UVC device. The debug screen from Milestone 0 lists the USB descriptors.
- **LED doesn't respond:** your camera may control the LED with a physical dial, or it may need a vendor-specific command. See `LED_NOTES.md`.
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
