# Colour and speed tests

## Colour accuracy (runs on every push, no phone needed)

`./gradlew :app:testReleaseUnitTest --tests 'qa.colour.*'`, report in `app/build/reports/colour/colour-report.md`
(also shown on the GitHub Actions run page).

Each look runs over the 24 standard colour-chart patches, 8 skin tones (very light to very deep),
and 8 sky and foliage colours. Delta E is CIEDE2000 against the look's target (`LookSpec.kt`):
under 1 is invisible, 2 to 3 is visible side by side, over 6 is an obvious change.

Classic and Vivid target a Leica-style rendering, set from public reviews of the Leica LUX app and
Leica's descriptions of its looks, as our own numbers (no Leica LUTs or assets): deeper shadows and
real light-and-shadow contrast instead of flat HDR, soft highlight roll-off, restrained colour with
rich reds, calmer olive-leaning greens, deeper skies, natural skin and a warm, film-like white.

| Check | Classic (Leica classic style) | Vivid (contemporary style) | Natural |
|---|---|---|---|
| Mean ΔE to target | ≤ 3.0 | ≤ 3.5 | ≤ 1.5 |
| Change vs Natural (mean ΔE) | ≥ 3.8 | ≥ 3.0 | 0 |
| Average saturation | x0.78 to x0.94 | x1.00 to x1.15 | x0.95 to x1.05 |
| Skin saturation / hue off target | ≤ x1.08 / 4° | ≤ x1.10 / 5° | ≤ x1.05 / 2° |
| Black patch darker by (L*) | 5 to 11 | 6 to 12 | ±1 |
| White patch L* (highlight roll-off) | 89 to 95 | 92 to 97 | up to 98.5 |
| Grey warmth (b*) | +2.5 to +6 | +1 to +5 | ±1 |

Every look must also stay under x1.25 saturation (stock-phone punch), keep mid grey within ±3 L*,
never reverse the tone curve, and keep hue order. Control tests check that a stock-style
oversaturated look fails Classic, that each target passes its own checks, and that the
viewfinder and saved-photo paths (33-point cube) match the look maths.

## Speed (on the phone)

Plug the phone in with USB debugging on, then `scripts/phone-speed-test.sh` (or pass the two APKs
from the "phone-speed-tests" download of a CI run). Limits live in `Budgets` in `PerfSupport.kt`:

| Check | Limit |
|---|---|
| Tap to frame captured (p90) | ≤ 250 ms |
| Tap to photo saved (p90) | ≤ 1500 ms |
| 5 rapid taps, 200 ms apart | all 5 become photos |
| Open app to first viewfinder frame | ≤ 1200 ms |
| Viewfinder frame rate / longest stall | ≥ 28 fps / ≤ 100 ms |
| Colour step on a 12 MP photo | ≤ 350 ms |
| Each look changes the saved photo vs Natural | ≥ 6/255 average, shadows deeper not lifted |

Needs `CaptureTimings.Listener.onPreviewFrame(timestampNs)` called once per viewfinder frame.
