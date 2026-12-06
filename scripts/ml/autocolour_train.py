import numpy as np, colorsys
from feat import features
rng = np.random.default_rng(3)
H, W = 48, 64
def hsv(hdeg, s, v): return np.array(colorsys.hsv_to_rgb((hdeg % 360) / 360, s, v))
def blob(img, col, frac, where=None):
    # paint a random blob of roughly frac of the frame (optionally restricted rows)
    y0, y1 = where or (0, H)
    area = frac * H * W
    r = np.sqrt(area / np.pi)
    cy = rng.uniform(y0, y1); cx = rng.uniform(0, W)
    yy, xx = np.mgrid[0:H, 0:W]
    m = ((yy - cy) ** 2 + ((xx - cx) * rng.uniform(0.6, 1.4)) ** 2 < r * r) & (yy >= y0) & (yy < y1)
    tex = 1 + rng.normal(0, 0.06, (H, W, 1))
    img[m] = (col * tex)[m]
def scene(kind):
    img = np.zeros((H, W, 3))
    img[:] = hsv(rng.uniform(0, 360), rng.uniform(0, 0.3), rng.uniform(0.2, 0.8))
    for _ in range(rng.integers(3, 10)):  # clutter
        blob(img, hsv(rng.uniform(0, 360), rng.uniform(0, 0.8), rng.uniform(0.1, 0.95)), rng.uniform(0.01, 0.12))
    if kind == 1:  # portrait: skin face/body area
        for _ in range(rng.integers(1, 3)):
            blob(img, hsv(rng.uniform(18, 38), rng.uniform(0.25, 0.55), rng.uniform(0.35, 0.9)), rng.uniform(0.12, 0.35), (H // 6, H))
    elif kind == 2:  # landscape: sky top, foliage bottom
        img[: H // 3 + rng.integers(-4, 8)] = hsv(rng.uniform(195, 225), rng.uniform(0.2, 0.7), rng.uniform(0.55, 0.95))
        for _ in range(rng.integers(2, 6)):
            blob(img, hsv(rng.uniform(75, 140), rng.uniform(0.3, 0.8), rng.uniform(0.15, 0.6)), rng.uniform(0.08, 0.3), (H // 3, H))
    elif kind == 3:  # low-key / night
        img *= rng.uniform(0.05, 0.3)
        for _ in range(rng.integers(1, 6)):  # a few lights
            blob(img, hsv(rng.uniform(20, 60), rng.uniform(0.1, 0.7), rng.uniform(0.7, 1.0)), rng.uniform(0.002, 0.03))
    return np.clip(img, 0, 1)
X, Y = [], []
for i in range(12000):
    k = rng.integers(0, 4)
    X.append(features(scene(k)))
    t = np.full(4, 0.04); t[k] = 1.0; Y.append(t / t.sum())  # soft targets: mostly one variant
X = np.array(X); Y = np.array(Y)
mu, sd = X.mean(0), X.std(0) + 1e-6
Xn = (X - mu) / sd
# MLP 20 -> 16 -> 4, softmax, cross-entropy with soft targets, plain numpy Adam
D = X.shape[1]
W1 = rng.normal(0, 0.3, (D, 16)); b1 = np.zeros(16); W2 = rng.normal(0, 0.3, (16, 4)); b2 = np.zeros(4)
P = [W1, b1, W2, b2]; M = [np.zeros_like(p) for p in P]; V = [np.zeros_like(p) for p in P]
idx = rng.permutation(len(X)); tr, va = idx[:10000], idx[10000:]
def fwd(x):
    h = np.tanh(x @ P[0] + P[1]); z = h @ P[2] + P[3]; z -= z.max(1, keepdims=True); e = np.exp(z); return h, e / e.sum(1, keepdims=True)
for it in range(4000):
    bi = rng.choice(tr, 128)
    x, y = Xn[bi], Y[bi]
    h, p = fwd(x)
    dz = (p - y) / len(x)
    g2 = h.T @ dz; gb2 = dz.sum(0)
    dh = dz @ P[2].T * (1 - h * h)
    g1 = x.T @ dh; gb1 = dh.sum(0)
    for j, g in enumerate([g1, gb1, g2, gb2]):
        M[j] = 0.9 * M[j] + 0.1 * g; V[j] = 0.999 * V[j] + 0.001 * g * g
        P[j] -= 0.01 * (M[j] / (1 - 0.9 ** (it + 1))) / (np.sqrt(V[j] / (1 - 0.999 ** (it + 1))) + 1e-8)
_, pv = fwd(Xn[va])
acc = (pv.argmax(1) == Y[va].argmax(1)).mean()
print('validation accuracy', acc)
def kt(a): return 'floatArrayOf(' + ', '.join('%.5ff' % v for v in np.ravel(a)) + ')'
with open('weights.kt', 'w') as f:
    f.write(f'    private val MU = {kt(mu)}\n    private val SD = {kt(sd)}\n')
    f.write(f'    private val W1 = {kt(P[0])} // {D}x16 row-major\n    private val B1 = {kt(P[1])}\n')
    f.write(f'    private val W2 = {kt(P[2])} // 16x4 row-major\n    private val B2 = {kt(P[3])}\n')
# reference vector for a JVM check
np.save('check.npy', np.stack([X[va[0]], pv[0]], 0) if False else X[va[:3]])
print('probe', [list(np.round(pv[i], 3)) for i in range(3)])
