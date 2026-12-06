import numpy as np, tensorflow as tf, time, sys, os
tf.random.set_seed(0)
clean = np.concatenate([np.load(f'clean2_{s}.npy') for s in (1,2,3,4)]).astype(np.float32)
print(clean.shape)
def srgb2lin(x): return tf.where(x <= 0.04045, x / 12.92, ((x + 0.055) / 1.055) ** 2.4)
def lin2srgb(x): x = tf.clip_by_value(x, 0, 1); return tf.where(x <= 0.0031308, 12.92 * x, 1.055 * tf.pow(tf.maximum(x, 1e-8), 1 / 2.4) - 0.055)
def make_batch(b=32, P=96):
    idx = np.random.randint(0, len(clean), b)
    ox, oy = np.random.randint(0, 128 - P, 2)
    x = tf.constant(clean[idx, oy:oy+P, ox:ox+P])
    # random flips/brightness: dark scenes (night)
    x = x * tf.random.uniform([b,1,1,1], 0.15, 1.0)
    lin = srgb2lin(x)
    # Poisson-Gaussian sensor noise in linear light, left after merging (level varies per sample)
    a = tf.exp(tf.random.uniform([b,1,1,1], np.log(1e-3), np.log(6e-2)))
    bb = tf.exp(tf.random.uniform([b,1,1,1], np.log(1e-5), np.log(2e-3)))
    n = tf.random.normal(tf.shape(lin)) * tf.sqrt(a * lin + bb)
    # colour-correlated + slightly blurred (demosaic / merge leave correlated noise)
    n = 0.7 * n + 0.3 * tf.reduce_mean(n, axis=-1, keepdims=True)
    k = tf.constant([[1,2,1],[2,4,2],[1,2,1]], tf.float32) / 16.0
    kk = tf.reshape(k, [3,3,1,1]) * tf.eye(3)[None, None]  # per channel
    blur = tf.nn.conv2d(n, kk, 1, 'SAME')
    w = tf.random.uniform([b,1,1,1], 0, 0.7)
    n = (1 - w) * n + w * blur * 1.8
    noisy = lin2srgb(lin + n)
    return noisy, lin2srgb(lin)
C = 32
inp = tf.keras.Input((None, None, 3))
z = tf.keras.layers.Lambda(lambda t: tf.nn.space_to_depth(t, 2))(inp)
h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(z)
for _ in range(4): h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(h)
r = tf.keras.layers.Conv2D(12, 3, padding='same')(h)
r = tf.keras.layers.Lambda(lambda t: tf.nn.depth_to_space(t, 2))(r)
out = tf.keras.layers.Subtract()([inp, r])
model = tf.keras.Model(inp, out)
model.summary(print_fn=lambda s: None)
print('params', model.count_params())
opt = tf.keras.optimizers.Adam(tf.keras.optimizers.schedules.CosineDecay(float(os.environ.get("LR","6e-4")), int(sys.argv[1])))
@tf.function
def step(x, y):
    with tf.GradientTape() as t:
        p = model(x, training=True)
        # L1 plus a gradient term: keeping fine texture and edges matters as much as removing noise.
        gp_x = p[:, :, 1:] - p[:, :, :-1]; gy_x = y[:, :, 1:] - y[:, :, :-1]
        gp_y = p[:, 1:] - p[:, :-1]; gy_y = y[:, 1:] - y[:, :-1]
        loss = tf.reduce_mean(tf.abs(p - y)) + 0.7 * (tf.reduce_mean(tf.abs(gp_x - gy_x)) + tf.reduce_mean(tf.abs(gp_y - gy_y)))
    g = t.gradient(loss, model.trainable_variables)
    opt.apply_gradients(zip(g, model.trainable_variables))
    return loss
import os
if len(sys.argv)>2 and sys.argv[2]=='resume' and os.path.exists('den2.weights.h5'):
    model(tf.zeros((1,64,64,3))); model.load_weights('den2.weights.h5'); print('resumed', flush=True)
t0 = time.time()
for i in range(int(sys.argv[1])):
    x, y = make_batch()
    l = step(x, y)
    if i % 1000 == 0:
        xv, yv = make_batch(64, 96)
        p = model(xv)
        def psnr(a, b): return float(tf.reduce_mean(tf.image.psnr(a, b, 1.0)))
        print(i, float(l), 'noisy %.2f dB -> %.2f dB' % (psnr(xv, yv), psnr(tf.clip_by_value(p,0,1), yv)), '%.0fs' % (time.time() - t0), flush=True)
        model.save_weights('den2.weights.h5')
model.save_weights('den2.weights.h5')
# Export: fixed tile size for the phone.
T = 512
@tf.function(input_signature=[tf.TensorSpec([1, T, T, 3], tf.float32)])
def serve(x): return tf.clip_by_value(model(x), 0.0, 1.0)
conv = tf.lite.TFLiteConverter.from_concrete_functions([serve.get_concrete_function()], model)
conv.optimizations = [tf.lite.Optimize.DEFAULT]
conv.target_spec.supported_types = [tf.float16]
open('unused.tflite', 'wb').write(conv.convert())
print('exported')
