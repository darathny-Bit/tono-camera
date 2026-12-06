# Tono

An original Android camera app for Pixel phones with calm, natural, film-like colour.

- **Looks:** Natural (no look), Classic (soft and warm), Vivid (richer), Mono (black and white). Applied live in the viewfinder and to saved photos and videos.
- **Lens styles:** Lumen 28 (a modern 28 mm f/1.4) and Nocturne 50 (a classic 50 mm f/1.2), with real-lens depth of field, bokeh, corner darkening and glow drawn into the photo. See `docs/LENS_STYLES.md`.
- **Controls:** shutter at the bottom centre, Photo/Video carousel, zoom chips (.5 / 1 / 2) with pinch zoom, tap to focus with a brightness slider, long-press to lock focus and exposure, swipe the viewfinder to change mode, volume keys take a photo, flash, timer and grid.
- Photos are saved to `DCIM/Tono`.
- **Update alerts:** tap the sliders icon top left and paste a fine-grained GitHub token (only tono-camera, Contents: read-only). Tono checks for new builds every few hours and shows a banner. For fully automatic installs use an updater app such as Obtainium pointed at this repo; Tono itself does not hold the install-apps permission, which Play Protect flags.

## Install

Download the latest APK from the repo's Releases, open it on the phone and allow "Install unknown apps" for your browser or Files app when asked.

## Build

GitHub Actions builds `Tono-<n>.apk` on every push to `main`. Locally: `./gradlew assembleRelease`.

## For tests

- `Looks.apply(look, rgb)` in `Looks.kt` is pure Kotlin (no Android imports); input and output are sRGB 0..1. Preview and photos use a 33-point cube sampled from it.
- `CaptureTimings` logs shutter, capture and save times (tag `TonoTiming`) and accepts a listener.
