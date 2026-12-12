# Tono end-to-end (emulator)

| Scenario | Result | Details |
|---|---|---|
| timer-3s | ok | free after 4640 ms, saved after 69789 ms; 1392x1856 (2.6 MP), mean 105, sd 55, RGB 107/108/81; grid 2px 0.02, 4px 0.08, 8px 0.19 levels (smooth 93%) |
| timer-3s-delay | info | timer then shot; shutter event after the countdown |
| front-camera | ok | free after 4269 ms, saved after 55829 ms; 1440x1920 (2.8 MP), mean 110, sd 74, RGB 107/120/65; grid 2px 0.02, 4px 0.08, 8px 0.25 levels (smooth 93%) |
| layout-video | ok | no small targets, overlaps or cut text |
| video | ok | video saved, duration 5529 ms |
| rapid-fire | info | 6 presses 250 ms apart: 2 shots taken, gaps between accepted shots [2686] ms, last saved after 77384 ms |
| background-save | ok | saved 5689 ms after the press while Tono was in the background |
| after-interrupt | ok | free after 2169 ms, saved after 27427 ms; 1392x1856 (2.6 MP), mean 105, sd 54, RGB 108/108/83; grid 2px 0.02, 4px 0.06, 8px 0.18 levels (smooth 93%) |
| after-mode-stress | ok | free after 2239 ms, saved after 21749 ms; 1392x1856 (2.6 MP), mean 107, sd 55, RGB 109/111/85; grid 2px 0.02, 4px 0.06, 8px 0.18 levels (smooth 93%) |
| updater | ok | check gave Available(release=Release(number=180, tag=build-180, pageUrl=https://github.com/darathny-Bit/tono-camera/releases/tag/build-180)) |
