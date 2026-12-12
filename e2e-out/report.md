# Tono end-to-end (emulator)

| Scenario | Result | Details |
|---|---|---|
| timer-3s | ok | free after 2892 ms, saved after 59463 ms; 1392x1856 (2.6 MP), mean 107, sd 56, RGB 109/110/84; grid 2px 0.02, 4px 0.08, 8px 0.19 levels (smooth 93%) |
| timer-3s-delay | info | timer then shot; shutter event after the countdown |
| front-camera | ok | free after 3560 ms, saved after 43474 ms; 1440x1920 (2.8 MP), mean 109, sd 73, RGB 106/119/65; grid 2px 0.02, 4px 0.09, 8px 0.26 levels (smooth 94%) |
| layout-video | ok | no small targets, overlaps or cut text |
| video | ok | video saved, duration 4142 ms |
| rapid-fire | info | 6 presses 250 ms apart: 3 shots taken, gaps between accepted shots [2488, 3117] ms, last saved after 61800 ms |
| background-save | ok | saved 5669 ms after the press while Tono was in the background |
| after-interrupt | ok | free after 2397 ms, saved after 20282 ms; 1392x1856 (2.6 MP), mean 107, sd 55, RGB 109/110/84; grid 2px 0.02, 4px 0.07, 8px 0.20 levels (smooth 93%) |
| after-mode-stress | ok | free after 2153 ms, saved after 21053 ms; 1392x1856 (2.6 MP), mean 106, sd 54, RGB 109/110/83; grid 2px 0.02, 4px 0.06, 8px 0.18 levels (smooth 94%) |
| updater | ok | check gave Available(release=Release(number=180, tag=build-180, pageUrl=https://github.com/darathny-Bit/tono-camera/releases/tag/build-180)) |
