import numpy as np
def features(img):  # img: HxWx3 sRGB 0..1 (display), H=48 W=64
    r,g,b = img[...,0], img[...,1], img[...,2]
    mx = img.max(-1); mn = img.min(-1); c = mx - mn
    L = 0.2126*r + 0.7152*g + 0.0722*b
    # HSV hue in degrees
    h = np.zeros_like(mx)
    m = c > 1e-6
    rr = (mx == r) & m; gg = (mx == g) & m & ~rr; bb = m & ~rr & ~gg
    h[rr] = (60 * ((g - b)[rr] / c[rr])) % 360
    h[gg] = 60 * ((b - r)[gg] / c[gg]) + 120
    h[bb] = 60 * ((r - g)[bb] / c[bb]) + 240
    hist = np.zeros(12)
    np.add.at(hist, (h // 30).astype(int) % 12, c)
    hist = hist / max(c.sum(), 1e-6)
    n = L.size
    skin = ((h >= 10) & (h <= 50) & (c > 0.08) & (c < 0.6) & (L > 0.2) & (L < 0.9)).sum() / n
    top = slice(0, img.shape[0] // 3)
    sky = ((h[top] >= 185) & (h[top] <= 250) & (c[top] > 0.08) & (L[top] > 0.3)).sum() / (L[top].size)
    green = ((h >= 70) & (h <= 160) & (c > 0.08)).sum() / n
    q = np.percentile(L, [10, 50, 90])
    return np.concatenate([hist, [L.mean(), q[0], q[1], q[2], skin, sky, green, c.mean()]]).astype(np.float32)
