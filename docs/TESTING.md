# Colour and speed tests

## Colour accuracy (runs on every push, no phone needed)

`./gradlew :app:testReleaseUnitTest --tests 'qa.colour.*'`, report in `app/build/reports/colour/colour-report.md`
(also shown on the GitHub Actions run page).

Each look runs over the 24 standard colour-chart patches, 8 skin tones (very light to very deep),
and 8 sky and foliage colours. Delta E is CIEDE2000 against the look's target (`LookSpec.kt`):
under 1 is invisible, 2 to 3 is visible side by side, over 6 is an obvious change.

| Check | Classic | Vivid | Natural |
|---|---|---|---|
| Mean ΔE to target | ≤ 3.0 | ≤ 3.5 | ≤ 1.5 |
| Worst patch ΔE | ≤ 7 | ≤ 8 | ≤ 3.5 |
| Average saturation | x0.82 to x1.05 | x1.02 to x1.20 | x0.95 to x1.05 |
| Skin saturation / hue drift | ≤ x1.08 / 4° | ≤ x1.12 / 5° | ≤ x1.05 / 2° |
| Sky and foliage hue drift | ≤ 6° | ≤ 8° | ≤ 3° |
| Grey warmth (b*) | +0.5 to +5 | 0 to +4 | ±1 |

Every look must also: stay under x1.25 saturation (stock-phone punch), keep highlight and shadow
detail, keep contrast gentle, never reverse the tone curve, and keep hue order. A control test feeds
a stock-style oversaturated look through the Classic checks and fails if it passes. Another checks
the viewfinder and saved-photo paths (33-point cube) match the look maths.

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

Needs `CaptureTimings.Listener.onPreviewFrame(timestampNs)` called once per viewfinder frame.
