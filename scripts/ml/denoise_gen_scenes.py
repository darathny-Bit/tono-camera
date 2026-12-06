# Synthetic clean scenes ("dead leaves" with gradients and textures) - no outside photos.
import numpy as np, sys
rng = np.random.default_rng(int(sys.argv[2]) if len(sys.argv) > 2 else 0)
def scene(S=128):
    img = np.zeros((S, S, 3), np.float32)
    # background gradient
    a, b = rng.random(3), rng.random(3)
    t = np.linspace(0, 1, S)[None, :, None] if rng.random() < 0.5 else np.linspace(0, 1, S)[:, None, None]
    img[:] = a * (1 - t) + b * t
    yy, xx = np.mgrid[0:S, 0:S].astype(np.float32)
    for _ in range(rng.integers(20, 120)):
        r = S * 0.5 * rng.random() ** 2.5 + 1.0
        cx, cy = rng.random() * S, rng.random() * S
        col = rng.random(3) ** 1.5
        kind = rng.random()
        if kind < 0.6:
            m = (xx - cx) ** 2 + (yy - cy) ** 2 < r * r
        else:
            ang = rng.random() * np.pi; ca, sa = np.cos(ang), np.sin(ang)
            u = (xx - cx) * ca + (yy - cy) * sa; v = -(xx - cx) * sa + (yy - cy) * ca
            m = (abs(u) < r) & (abs(v) < r * (0.2 + rng.random()))
        fill = np.broadcast_to(col, img.shape).copy()
        if rng.random() < 0.35:  # texture: stripes or fine pattern
            f = rng.random() * 1.2 + 0.05; ang = rng.random() * np.pi
            tex = 0.5 + 0.5 * np.sin(f * (xx * np.cos(ang) + yy * np.sin(ang)))
            fill = fill * (0.6 + 0.4 * tex[..., None])
        elif rng.random() < 0.3:  # shading
            fill = fill * (0.5 + 0.5 * ((xx - cx) / (2 * r) + 0.5).clip(0, 1))[..., None]
        img[m] = fill[m]
    if rng.random() < 0.5:  # slight optical blur
        k = np.array([1, 2, 1], np.float32) / 4
        for ax in (0, 1):
            img = np.apply_along_axis(lambda v: np.convolve(v, k, 'same'), ax, img)
    return img.clip(0, 1)
N = int(sys.argv[1])
out = np.stack([scene() for _ in range(N)]).astype(np.float16)
np.save(f'clean_{sys.argv[2]}.npy', out)
print(out.shape)
