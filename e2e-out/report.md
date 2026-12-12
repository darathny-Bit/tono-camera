# Tono end-to-end (emulator)

| Scenario | Result | Details |
|---|---|---|
| lock-photo-12mp | ok | free after 3201 ms, saved after 85015 ms; 1392x1856 (2.6 MP), mean 192, sd 52, RGB 192/198/156; grid 2px 0.03, 4px 0.10, 8px 0.26 levels (smooth 94%) |
| lock-photo-12mp-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-photo-12mp-minus1 | ok | free after 2782 ms, saved after 41096 ms; 1392x1856 (2.6 MP), mean 163, sd 75, RGB 163/170/129; grid 2px 0.02, 4px 0.08, 8px 0.21 levels (smooth 86%) |
| lock-dial | ok | mean 192 at 0, 163 at -1 on the lock |
| lock-kept-on-rebind | ok | after switching to 25 MP: 1/220 s ISO 100, focus 0.05 m (manual, manual focus) |
| lock-rich | ok | free after 4049 ms, saved after 57693 ms; 1392x1856 (2.6 MP), mean 190, sd 50, RGB 191/196/153; grid 2px 0.02, 4px 0.11, 8px 0.26 levels (smooth 94%) |
| lock-rich-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-25mp | ok | free after 5511 ms, saved after 77501 ms; 1968x2624 (5.2 MP), mean 194, sd 50, RGB 195/200/158; grid 2px 0.04, 4px 0.15, 8px 0.36 levels (smooth 95%) |
| lock-25mp-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-50mp | ok | free after 7005 ms, saved after 105858 ms; 2784x3712 (10.3 MP), mean 192, sd 51, RGB 194/199/157; grid 2px 0.03, 4px 0.15, 8px 0.53 levels (smooth 96%) |
| lock-50mp-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-night | ok | free after 4997 ms, saved after 30430 ms; 1392x1856 (2.6 MP), mean 111, sd 21, RGB 112/113/98; grid 2px 0.02, 4px 0.06, 8px 0.17 levels (smooth 96%) |
| lock-night-held | ok | before 1/67 s ISO 100, focus 0.05 m (manual, manual focus); after 1/67 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-night-brightness | ok | mean 111 |
| lock-lens-lumen28 | ok | free after 3110 ms, saved after 223852 ms; 1392x1856 (2.6 MP), mean 181, sd 53, RGB 183/188/145; grid 2px 0.03, 4px 0.11, 8px 0.39 levels (smooth 94%) |
| lock-lens-lumen28-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-lens-nocturne50 | ok | free after 4668 ms, saved after 212826 ms; 1392x1856 (2.6 MP), mean 171, sd 53, RGB 180/177/118; grid 2px 0.03, 4px 0.10, 8px 0.32 levels (smooth 96%) |
| lock-lens-nocturne50-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-film-raw | ok | free after 1347 ms, saved after 8963 ms; 1392x1856 (2.6 MP), mean 171, sd 50, RGB 176/175/139; grid 2px 0.16, 4px 0.44, 8px 1.41 levels (smooth 19%) |
| lock-film-raw-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-film-jpeg | ok | free after 614 ms, saved after 3465 ms; 1392x1856 (2.6 MP), mean 185, sd 59, RGB 185/189/161; grid 2px 0.10, 4px 0.35, 8px 0.94 levels (smooth 48%) |
| lock-film-jpeg-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-zoom | ok | free after 832 ms, saved after 2923 ms; 278x371 (0.1 MP), mean 131, sd 22, RGB 153/128/86; grid 2px 0.00, 4px 0.00, 8px 0.00 levels (smooth 0%) |
| lock-zoom-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-flash | ok | free after 1137 ms, saved after 9017 ms; 1392x1856 (2.6 MP), mean 178, sd 50, RGB 184/181/145; grid 2px 0.14, 4px 0.45, 8px 1.28 levels (smooth 34%) |
| lock-flash-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| metering-centre | ok | free after 1761 ms, saved after 9073 ms; 1392x1856 (2.6 MP), mean 169, sd 51, RGB 174/172/136; grid 2px 0.22, 4px 0.64, 8px 1.32 levels (smooth 19%) |
| metering-spot | ok | free after 1814 ms, saved after 9368 ms; 1392x1856 (2.6 MP), mean 176, sd 51, RGB 181/179/142; grid 2px 0.14, 4px 0.45, 8px 1.29 levels (smooth 33%) |
| ae-af-lock | ok | lock held on every path |
