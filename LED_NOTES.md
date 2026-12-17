# LED Notes

Findings from Milestone 0 on how the endoscope's LED is controlled.

**Conclusion: the LED is hardware-only.** A switch and a dial on the cable control it. Nothing sent over USB changed the LED, so the app has no LED control (spec section 6, step 6).

Tested 2026-12-17 with the Milestone 0 debug screen.

## Camera

| Item | Value |
|------|-------|
| USB name | "Generic HD Camera" |
| USB VID:PID | `0x0BDA:0x0561` (vendor 0x0BDA is Realtek) |
| USB / UVC version | USB 2.0 high speed, UVC 1.00 |
| Declared max power (bMaxPower) | 500 mA |
| Interfaces | #0 Video Control (plus an interrupt status endpoint 0x83), #1 Video Streaming. No HID or vendor interface. |
| Streaming | Isochronous only, endpoint 0x81, alt settings 1 to 7 (128 to 3072 bytes per microframe) |
| MJPEG | 640x480, 640x360, 320x240, 1280x720, 1280x960, 1280x1024, all at 30 fps |
| YUY2 | 640x480, 640x360, 320x240 at 25 fps; 1280x720, 1280x960, 1280x1024 at 5 fps |
| LED | Physical switch and brightness dial on the cable |
| Test phone | Samsung SM-S908U (Galaxy S22 Ultra), Android 14 (API 34) |

## What was tested

Every control below was set to its min, max and default (or 0/1 for on/off controls), first with the stream test stopped and then with it running (MJPEG 640x480, alt setting 7 selected). **The LED never changed.**

### Camera Terminal (unit 1)

| Control | Range | Default | Notes |
|---|---|---|---|
| Auto-Exposure Mode | bitmap, supported = 0x09 | 0x08 | Only `0x01` (manual) and `0x08` (aperture priority, i.e. auto) are valid. Writing 0 fails, as the spec says it should. |
| Auto-Exposure Priority | 0 to 2 | 1 | |
| Exposure Time (Absolute) | 2 to 1250 (x 100 µs, so 0.2 to 125 ms) | 156 | |

### Processing Unit (unit 2)

| Control | Range | Default | Notes |
|---|---|---|---|
| Brightness | 0 to 255 | 128 | |
| Contrast | 0 to 255 | 45 | |
| Hue | -180 to 180 | 0 | |
| Saturation | 0 to 100 | 70 | |
| Sharpness | 0 to 7 | 6 | |
| Gamma | 90 to 150 | 120 | |
| White Balance Temperature | 2800 to 6500 K, step 10 | 4600 | Can't be written while auto white balance is on (expected) |
| Backlight Compensation | 0 to 2 | 0 | |
| Gain | 0 to 128 | 75 | |
| Power Line Frequency | 0 to 3 | 1 (50 Hz) | |
| White Balance Temperature, Auto | 0 or 1 | 1 | |

### Extension units (vendor-defined controls)

| Unit | GUID | Selector | Length | Observed | LED effect |
|---|---|---|---|---|---|
| 4 | `{1229A78C-47B4-4094-B0CE-DB07386FB938}` | 10 | 8 | Reads `xx 08 00 BB BB BB BB BB`; the first byte changes (00/03/04). Accepts writes of all FF but rejects all 00. Looks like a vendor command/status register. | None |
| 4 | same | 11 | 8 | GET_CUR and SET_CUR always stall | None |
| 6 | `{26B8105A-0713-4870-979D-DA79444BB68E}` | 3 | 2 | Read-only, value varies (4000, 2660) | n/a |
| 6 | same | 4, 5, 6 | 1 | Range 0 to 0; only 0 can be written | None |
| 6 | same | 19 | 1 | On/off (0 or 1), purpose unknown | None |
| 6 | same | 20 | 10 | Matches the UVC 1.5 region-of-interest layout: max becomes 480/640/480/640 once streaming at 640x480 | None |

Extension unit 4 is probably a firmware or register-access interface. Writing arbitrary values to it is not recommended, and the app will not use it.

## Other findings for later milestones

- **Power:** with the LED on at the dial's setting, the S22 Ultra powered the camera without problems during the stream test. Recheck at full LED brightness once Milestone 1 shows live video.
- **Bandwidth:** at 640x480 MJPEG the camera asks for 2688 bytes per microframe (alt setting 6). The stream test picked alt 7. A UVC library negotiates this itself.
- **Image controls work** (brightness, contrast, exposure, gain and so on). They could be exposed in settings as a software substitute for "brighter".
- **Lifecycle:** unplug and replug, background and foreground were all detected. Reconnecting after a replug needed the app to be reopened or Connect tapped. Milestone 1 should reconnect automatically when permission is already held.
