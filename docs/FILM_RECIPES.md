# Film recipe mode

Tono's **Film** look lets you use the community film recipes written for Fuji-style cameras.
Pick **Film** in the look picker, then choose a recipe, make one, or paste one from a recipe site.

## Settings

| Recipe setting | What Tono does | Preview |
|---|---|---|
| Film simulation | One of Tono's own film bases (below) | yes |
| White balance + shift | Re-renders the phone's auto-balanced picture as if the camera were set to that preset/Kelvin in 5500K daylight; each shift step is ~2% red or blue | yes |
| Dynamic range | DR200/DR400 hold highlights back (about −0.75 / −1.5 highlight steps) | yes |
| Highlight, Shadow (−2..+4) | Shape the tone curve above / below mid grey only | yes |
| Colour (−4..+4) | ~7.5% saturation per step | yes |
| Colour chrome effect / blue | Deepen strongly coloured (or blue) areas so they keep gradation | yes |
| Grain (weak/strong, small/large) | Brightness grain, strongest in mid-tones | saved photos |
| Sharpness (−4..+4), Clarity (−5..+5) | Edge sharpening; large-radius mid-tone contrast | saved photos |
| Toning (mono bases) | Warm/cool and magenta/green tint | yes |

## Develop from RAW (on by default)

In Film mode Tono shoots RAW+JPEG where the lens offers it, and develops the DNG with the recipe
(`DngReader`, `RawDeveloper`): lens shading gain map and distortion from the DNG, demosaic,
**real white balance** (Auto = the phone's measured neutral; presets/Kelvin = that light from the
camera's colour matrices, so Daylight under tungsten comes out warm like on a film camera),
camera-to-sRGB matrix, half-resolution chroma noise reduction, exposure matched to the phone's
JPEG, and a **highlight shoulder set by DR** (DR100 clips near white, DR400 holds about two more
stops). Then the base's colour cube, grain, sharpness and clarity as usual. If anything fails,
the phone's JPEG is used instead and the reason shows in the info screen ("Film RAW").
"Keep RAW files" also saves the DNG to DCIM/Tono. Zoom below 1x uses the JPEG.

Trade-off: a single raw frame is noisier in dim light than the phone's multi-frame HDR+ JPEG.

Not used: ISO, noise reduction and exposure compensation (set exposure with the slider as usual).
Without RAW (other lenses, or the switch off), DR cannot recover highlights the phone's JPEG
already clipped, and white balance is relative to the phone's auto white balance.

## Bases

Our own names and original approximations; no camera-maker LUTs or profiles. Recipe text that
names the camera's simulations is read as the matching base.

| Tono base | Reads recipes for | Character (from public descriptions) |
|---|---|---|
| Everyday Slide | Provia / Standard | neutral; reds and yellows lively, greens and blues calmer, firm blacks |
| Bold Slide | Velvia / Vivid | very saturated, high contrast, deep greens, bluer skies |
| Soft Slide | Astia / Soft | gentle contrast, flattering skin, stronger blues and greens |
| Muted Chrome | Classic Chrome | muted colour, deep slightly cool shadows, skies toward cyan |
| True Colour | Reala Ace | faithful colour, firm tone, calmer greens, clearer blues |
| Rich Chrome | Forte Chrome | strong colour (few public measurements: lower confidence) |
| Portrait Contrast | Pro Neg. Hi | restrained colour, warm skin, tighter blacks |
| Portrait Soft | Pro Neg. Std | flattest tone, gentle highlights, quiet colour |
| Street Negative | Classic Neg. | hard contrast, darker, teal shadows, warm-magenta highlights, olive greens, sky toward magenta |
| Amber Print | Nostalgic Neg. | amber highlights, richer opened-up shadows, quieter greens and sky |
| Cinema | Eterna | low saturation, very low contrast |
| Silver Bleach | Eterna Bleach Bypass | almost no colour, hard contrast, slightly cool |
| Fine Mono (+Ye/R/G) | Acros (+filters) | rich black and white; filters darken sky (Ye, R) or skin (G) |
| Plain Mono (+Ye/R/G) | Monochrome (+filters) | flatter black and white |
| Sepia | Sepia | brown-toned black and white |

## Benchmark

`app/src/test/java/qa/film` measures each base on the 24-patch chart plus skin, sky and foliage
(shared scenes and CIEDE2000 from `qa/colour`) against targets in `FilmSpec.kt`, and checks the
relationships comparisons agree on (saturation and contrast order, sky hue direction for the two
"classic" looks, split toning, mono filters). Recipe tests check every setting moves the picture
the right way and that recipe text parses. CI: `.github/workflows/film.yml`; report in the job summary.

The numbers in the targets are our estimates: public sources mostly describe direction
("muted", "teal shadows"), and the one measured study used a real chart at 5000K, while Tono
starts from the phone's already-processed JPEG.

Sources: photoratio ΔE2000 study of film simulations (note.com/photoratio), the camera maker's
film simulation overview page, fujixrecipe.com "Film Simulations Compared", x-alchemy.app
academy articles, and recipe settings from fujixweekly.com (credited in the app).
