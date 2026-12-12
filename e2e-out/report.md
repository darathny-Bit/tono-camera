# Tono end-to-end (emulator)

| Scenario | Result | Details |
|---|---|---|
| lock-photo-12mp | ok | free after 3939 ms, saved after 76298 ms; 1392x1856 (2.6 MP), mean 199, sd 47, RGB 200/205/163; grid 2px 0.02, 4px 0.12, 8px 0.36 levels (smooth 94%) |
| lock-photo-12mp-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-photo-12mp-minus1 | ok | free after 2355 ms, saved after 55881 ms; 1392x1856 (2.6 MP), mean 164, sd 74, RGB 163/171/130; grid 2px 0.02, 4px 0.09, 8px 0.37 levels (smooth 86%) |
| lock-dial | ok | mean 199 at 0, 164 at -1 on the lock |
| lock-kept-on-rebind | ok | after switching to 25 MP: 1/220 s ISO 100, focus 0.05 m (manual, manual focus) |
| lock-rich | ok | free after 3306 ms, saved after 46551 ms; 1392x1856 (2.6 MP), mean 189, sd 50, RGB 190/196/153; grid 2px 0.02, 4px 0.10, 8px 0.29 levels (smooth 93%) |
| lock-rich-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-25mp | ok | free after 4608 ms, saved after 69283 ms; 1968x2624 (5.2 MP), mean 197, sd 48, RGB 199/204/162; grid 2px 0.02, 4px 0.09, 8px 0.31 levels (smooth 96%) |
| lock-25mp-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-50mp | ok | free after 6697 ms, saved after 105566 ms; 2784x3712 (10.3 MP), mean 198, sd 47, RGB 199/204/162; grid 2px 0.04, 4px 0.17, 8px 0.47 levels (smooth 96%) |
| lock-50mp-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-night | ok | free after 5094 ms, saved after 30747 ms; 1392x1856 (2.6 MP), mean 111, sd 21, RGB 112/114/98; grid 2px 0.02, 4px 0.06, 8px 0.16 levels (smooth 96%) |
| lock-night-held | ok | before 1/67 s ISO 100, focus 0.05 m (manual, manual focus); after 1/67 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-night-brightness | ok | mean 111 |
| lock-lens-lumen28 | ok | free after 2612 ms, saved after 242064 ms; 1392x1856 (2.6 MP), mean 186, sd 51, RGB 188/192/150; grid 2px 0.03, 4px 0.12, 8px 0.38 levels (smooth 94%) |
| lock-lens-lumen28-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-lens-nocturne50 | ok | free after 5064 ms, saved after 236295 ms; 1392x1856 (2.6 MP), mean 171, sd 54, RGB 179/177/117; grid 2px 0.03, 4px 0.11, 8px 0.31 levels (smooth 96%) |
| lock-lens-nocturne50-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-film-raw | ok | free after 1013 ms, saved after 10589 ms; 1392x1856 (2.6 MP), mean 178, sd 50, RGB 184/182/145; grid 2px 0.13, 4px 0.45, 8px 1.23 levels (smooth 37%) |
| lock-film-raw-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-film-jpeg | ok | free after 671 ms, saved after 3944 ms; 1392x1856 (2.6 MP), mean 181, sd 61, RGB 183/185/154; grid 2px 0.10, 4px 0.36, 8px 0.99 levels (smooth 46%) |
| lock-film-jpeg-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-zoom | ok | free after 3789 ms, saved after 16419 ms; 1392x1856 (2.6 MP), mean 140, sd 47, RGB 167/138/83; grid 2px 0.01, 4px 0.06, 8px 0.20 levels (smooth 98%) |
| lock-zoom-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| lock-flash | ok | free after 5587 ms, saved after 40710 ms; 1392x1856 (2.6 MP), mean 201, sd 43, RGB 202/208/168; grid 2px 0.01, 4px 0.06, 8px 0.17 levels (smooth 72%) |
| lock-flash-held | ok | before 1/220 s ISO 100, focus 0.05 m (manual, manual focus); after 1/220 s ISO 100, focus 0.05 m (manual, manual focus); chip shown |
| metering-centre | ok | free after 5385 ms, saved after 38141 ms; 1392x1856 (2.6 MP), mean 193, sd 49, RGB 194/199/159; grid 2px 0.01, 4px 0.05, 8px 0.14 levels (smooth 62%) |
| metering-spot | ok | free after 5610 ms, saved after 41824 ms; 1392x1856 (2.6 MP), mean 194, sd 48, RGB 194/201/160; grid 2px 0.01, 4px 0.05, 8px 0.15 levels (smooth 62%) |
| ae-af-lock | ok | lock held on every path |
