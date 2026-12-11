# Lens styles

Two simulated fast primes, chosen from the bar at the top of the viewfinder (Photo mode, back
camera). Tap the f-number to step through the apertures. The colour look is separate, so any
look or film recipe works with either lens.

| Style | Models | Character |
|---|---|---|
| **Lumen 28** | a modern aspherical 28 mm f/1.4 | Crisp and contrasty from wide open, calm soft-edged bokeh, about 1.5 stops of corner darkening, neutral colour |
| **Nocturne 50** | a classic 50 mm f/1.2 | A soft glow over a sharp core, gentle blur with subtle soft-edged highlight discs, about 2.2 stops of corner darkening, a slightly warm cast. Cleans up as it is stopped down |

**Gentle bokeh on purpose.** Darath asked for the natural blur of a real lens, never the wall of
blur of f/1.2, with subtle highlight discs, and then (2026-12-07) for subtler blur still. So the blur
is never stronger than a real lens at f/4: the widest setting draws f/4 blur, f/2.8 draws about
f/5.3, and f/8 is f/8. The largest disc is 3.6% of the long side, and things in front of the focus
plane (the ground) get 55% of the lens's blur, so the floor never looks like tilt-shift. Discs
are round, soft-edged (the rim is dimmer than the middle) and clipped highlights get only a small
brightness boost. Corner darkening and glow still follow the aperture setting. The knobs are
`WIDEST_BLUR_APERTURE`, `rim` and `highlightGain` in `LensStyle.kt`, and `MAX_RADIUS_FRACTION` and
`FOREGROUND_SCALE` in `LensRenderer.kt`.

The names and all numbers are Tono's own. No Leica assets, profiles or branding are used.

## What the target app does, and how Tono gets there on a Pixel 9

The Leica LUX app's lens styles (its 28 mm f/1.4 and 50 mm f/1.2 among them) work on an iPhone by
cropping the 24 mm main camera to the lens's field of view, taking the depth map iOS gives camera
apps, and drawing software bokeh, vignetting and colour on a 12 MP photo. Reviewers describe it as
the phone's portrait mode with lens-specific character, with slightly swirly bokeh on the 50 mm.

| Step | iPhone + LUX | Pixel 9 + Tono |
|---|---|---|
| Framing | Crop of the 24 mm main camera | Crop of the Pixel's main camera (about 24 mm; read from the camera) to 28 or 50 mm, about 1.17x and 2.08x. The Pixel's own zoom pipeline does the crop |
| Depth | Depth map from iOS (two cameras, LiDAR on Pro models, person mattes) | Pixels give third-party apps no depth map, so Tono runs the Depth Anything V2 (small) model on the photo, on the phone, then snaps its edges to the picture's edges |
| Depth scale | Metric depth from iOS | The model's depth is relative; the camera's reported focus distance pins it to real distances |
| Focus plane | Tap or subject | The tapped focus point, or the nearest thing in the middle of the frame |
| Blur size | Not published; reviewers found it stronger than a real lens at small apertures | The thin-lens formula for the real focal length on a 36 x 24 mm frame, at the gentler aperture described above, so it is what a real lens would draw at that distance |
| Bokeh | Software discs | Every pixel is drawn as its own disc in linear light, far layers first, with clipped highlights given back a little of their brightness and soft-edged, near-round discs |
| Tone and colour | Apple's processing, then a Leica Look | The Pixel's processing with the neutral tone curve Tono already asks for, then the lens, then your Tono look |

Order of work on a photo: turn upright, lens (depth, blur, glow, corner darkening), colour look,
film texture, save. The viewfinder shows the lens's framing and corner darkening live; the blur is
drawn into the saved photo only.

## Limits to know

- Depth from a single photo is a good guess, not a measurement. Fine hair, spokes and glass can
  end up on the wrong side of the focus plane.
- The model sees only 518 x 518 pixels, so on a whole photo a face profile or fingers are a few
  pixels wide and come out as soft blobs (the blur then bleeds over them and the subject looks cut
  out). `DepthFusion` also runs it on four overlapping close-ups (60% of the frame each), matches
  each to the whole-frame answer and keeps only their fine detail, so outlines sharpen while the
  near/far layout stays the whole frame's. Five runs instead of one (`Tuning.depthDetail`; off on
  emulators). The depth map now keeps the photo's shape (1024 px long side) instead of a square.
- A band of depth around the focus point (about 10%) is held sharp, so a whole face stays in
  focus; a real f/1.2 lens would already soften the ears. Outside it the blur eases in gradually
  and reaches the full real-lens size, with no step, so a floor or table running away from the
  subject melts out of focus instead of ending at a line.
- The largest disc drawn is 5.6% of the frame's long side.
- The depth model adds about 50 MB to the app. It is Depth Anything V2 (small) with its weights
  stored at half precision (`scripts/depth_model_to_fp16.py`), kept in `app/src/main/assets`.
- If the depth model can't run, the photo is saved with the lens's framing, corners and glow but
  no blur, and the settings dialog (sliders icon) says why.

## Benchmark

`./gradlew :app:testReleaseUnitTest --tests 'qa.lens.*'`, report in
`app/build/reports/lens/lens-report.md` (also on the GitHub Actions run page). Targets are in
`app/src/test/java/qa/lens/LensSpec.kt`.

Synthetic photos with exactly known depth go through the same code as real photos:

| Check | Target |
|---|---|
| Blur disc width vs a real lens at the aperture the blur is drawn at | within ±10% or 4 px of 1600 |
| Blur never stronger than a real lens at f/4 | widest setting draws f/4; f/2.8 draws f/5 to f/5.8 |
| Blur shrinks at every step down the apertures | always |
| Fine detail kept at the focus plane, wide open | Lumen ≥ 88%, Nocturne ≥ 70% (its glow) |
| Fine detail left 4 m behind a subject at 1 m | ≤ 5% |
| Roll-off along a receding floor | no step over 36% of full contrast between neighbouring bands |
| Subject edge against a blurred wall | ≥ 60% detail kept at the edge, ≤ 8% colour spill |
| Blurred wall keeps its brightness | 93 to 103% |
| Corner darkening wide open | Lumen 1.2 to 1.8 stops, Nocturne 1.9 to 2.5; ≤ 0.6 at f/5.6 |
| Bokeh disc roundness toward the corner | Lumen ≥ 0.88, Nocturne ≥ 0.86; round in the centre and stopped down |
| Bokeh disc edge brightness vs its middle | x0.65 to x0.95 for both (soft edge, no bright ring) |
| Lens step on a 12 MP photo | ≤ 6 s on the CI machine (the depth model is extra) |
| Lens step on a 50 MP photo | ≤ 15 s on the CI machine |

There are no LUX output files to compare against pixel for pixel, so "how close" is measured
against the real lenses those styles are modelled on. A side-by-side with an iPhone running LUX
is the remaining check; the character numbers in `LensStyle.kt` are the knobs to turn after one.

## 25 and 50 MP

Lens styles work with the 25 and 50 MP settings. The high-resolution picture is built from several
frames (SuperRes) at the lens's framing, then the lens step runs on it: depth is estimated on a small
upright copy and stretched, the blur is planned at the working size, and only the final blend runs at
full size, so the bokeh looks the same as at 12 MP. While the frames are taken the Night guide (ring,
countdown, centre dot) is shown.
