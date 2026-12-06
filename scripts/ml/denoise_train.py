import numpy as np, tensorflow as tf, time, sys, os
# Noise-level-conditioned denoiser: input RGB + sigma map (sigma in 0..255 units / 10).
tf.random.set_seed(0)
clean = np.concatenate([np.load(f'clean_{s}.npy') for s in (1,2)] + [np.load(f'clean2_{s}.npy') for s in (1,2,3,4)]).astype(np.float32)
print(clean.shape, flush=True)
def make_batch(b=32, P=96):
    idx = np.random.randint(0, len(clean), b)
    ox, oy = np.random.randint(0, 128 - P, 2)
    y = tf.constant(clean[idx, oy:oy+P, ox:ox+P])
    y = y * tf.random.uniform([b,1,1,1], 0.2, 1.0)
    # sigma 0.3..15 (0-255 units), log-uniform; signal-dependent part varies
    s = tf.where(tf.random.uniform([b,1,1,1]) < 0.4, tf.exp(tf.random.uniform([b,1,1,1], np.log(0.3), np.log(15.0))), tf.random.uniform([b,1,1,1], 3.0, 16.0)) / 255.0
    sd = tf.random.uniform([b,1,1,1], 0.0, 1.0)
    local = s * tf.sqrt((1 - sd) + sd * 2.0 * tf.reduce_mean(y, -1, keepdims=True) / tf.maximum(tf.reduce_mean(y, [1,2,3], keepdims=True), 0.05))
    n = tf.random.normal(tf.shape(y))
    n = 0.7 * n + 0.3 * tf.reduce_mean(n, axis=-1, keepdims=True)
    k = tf.reshape(tf.constant([[1,2,1],[2,4,2],[1,2,1]], tf.float32) / 16.0, [3,3,1,1]) * tf.eye(3)[None, None]
    w = tf.random.uniform([b,1,1,1], 0, 0.6)
    n = (1 - w) * n + w * tf.nn.conv2d(n, k, 1, 'SAME') * 1.8
    x = tf.clip_by_value(y + n * local, 0, 1)
    est = s * 255.0 * tf.exp(tf.random.normal([b,1,1,1], 0, 0.2))  # app's estimate is rough
    smap = tf.ones_like(x[..., :1]) * est / 10.0
    return tf.concat([x, smap], -1), y
C = 32
inp = tf.keras.Input((None, None, 4))
rgb = tf.keras.layers.Lambda(lambda t: t[..., :3])(inp)
z = tf.keras.layers.Lambda(lambda t: tf.nn.space_to_depth(t, 2))(inp)
h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(z)
for _ in range(4): h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(h)
r = tf.keras.layers.Conv2D(12, 3, padding='same')(h)
r = tf.keras.layers.Lambda(lambda t: tf.nn.depth_to_space(t, 2))(r)
out = tf.keras.layers.Subtract()([rgb, r])
model = tf.keras.Model(inp, out)
print('params', model.count_params(), flush=True)
N = int(sys.argv[1])
opt = tf.keras.optimizers.Adam(tf.keras.optimizers.schedules.CosineDecay(float(os.environ.get("LR", "6e-4")), N))
if len(sys.argv) > 2 and sys.argv[2] == 'resume' and os.path.exists('den3.weights.h5'):
    model.load_weights('den3.weights.h5'); print('resumed', flush=True)
@tf.function
def step(x, y):
    with tf.GradientTape() as t:
        p = model(x)
        gx = lambda a: a[:, :, 1:] - a[:, :, :-1]; gy = lambda a: a[:, 1:] - a[:, :-1]
        loss = tf.reduce_mean(tf.abs(p - y)) + 0.25 * (tf.reduce_mean(tf.abs(gx(p) - gx(y))) + tf.reduce_mean(tf.abs(gy(p) - gy(y))))
    g = t.gradient(loss, model.trainable_variables)
    opt.apply_gradients(zip(g, model.trainable_variables))
    return loss
t0 = time.time()
for i in range(N):
    x, y = make_batch()
    l = step(x, y)
    if i % 1000 == 0 or i == N - 1:
        xv, yv = make_batch(64, 96)
        p = model(xv)
        ps = lambda a, b: float(tf.reduce_mean(tf.image.psnr(a, b, 1.0)))
        print(i, float(l), 'noisy %.2f -> %.2f dB' % (ps(xv[..., :3], yv), ps(tf.clip_by_value(p, 0, 1), yv)), '%.0fs' % (time.time() - t0), flush=True)
        model.save_weights('den3.weights.h5')
