# Lumina Pro Cam (Minimal iPhone-Style Pro Camera Engine for Android)

Lightweight, fast, GPU-accelerated Android Camera app built with **Kotlin + Camera2 API + OpenGL ES 3.0**.

## Key Features
- **Apple iPhone Minimal Home UI**: Flash, `RAW+JPG` Dual-Save, Self-Timer (`3s`/`10s`), Pro Drawer (`^`), Aspect Ratio (`4:3`, `16:9`, `1:1`), Optical Zoom pills (`0.5x`, `1x`, `2x`, `3x`), Tap-to-Focus + `AE/AF LOCK`, Horizon Level, Composition Grid, and Apple Shutter Sound.
- **Exact Apple Color Science + 6 Built-in Presets**: `iPhone Natural`, `iPhone Rich`, `iPhone Vibrant`, `iPhone Warm`, `iPhone Cool`, and `iPhone Mono`, plus **Sensor Match Calibration** in Settings (`⚙`).
- **Lightroom Pro Controls**: Manual ISO, Shutter Speed, Exposure (EV), White Balance (Kelvin), Manual Focus, RAW (DNG) capture, Exposure Bracketing (`HDR ±2`), and Focus Bracketing (Macro).
- **Snapseed Live Ambiance (`-100` to `+100`)**: Real-time GPU local clarity + skin-safe vibrance.
- **Live 8-Color HSL Mixer**: Real-time Hue, Saturation, and Luminance sliders for Red, Orange, Yellow, Green, Aqua, Blue, Purple, and Magenta.
- **Split Toning, Film Grain, Vignette & `.cube` 3D LUT Loader**: All running natively at 60fps on OpenGL ES 3.0.
- **Live Pro Overlays**: Zebra Stripes, Focus Peaking (Green/Red/Yellow), 4x Focus Loupe, and Live RGB Histogram.
- **All-in-One Master Presets**: Save hardware + Ambiance + 8-Color HSL + Split Toning together and export as JSON.

## How to Build APK on GitHub (Zero Local Setup)
1. Create a new repository on GitHub and upload all files from this ZIP.
2. Open the **Actions** tab in your GitHub repository.
3. Click **Build LuminaProCam APK** (it starts automatically on push).
4. Once complete, download **LuminaProCam-Debug-APK** from the Artifacts section and install `app-debug.apk` on your Android phone.
