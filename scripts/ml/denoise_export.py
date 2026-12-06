import numpy as np, tensorflow as tf
C = 32; T = 512
inp = tf.keras.Input((T, T, 4), batch_size=1)
rgb = tf.keras.layers.Lambda(lambda t: t[..., :3])(inp)
z = tf.keras.layers.Lambda(lambda t: tf.nn.space_to_depth(t, 2))(inp)
h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(z)
for _ in range(4): h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(h)
r = tf.keras.layers.Conv2D(12, 3, padding='same')(h)
r = tf.keras.layers.Lambda(lambda t: tf.nn.depth_to_space(t, 2))(r)
out = tf.keras.layers.Subtract()([rgb, r])
out = tf.keras.layers.Lambda(lambda t: tf.clip_by_value(t, 0.0, 1.0))(out)
m = tf.keras.Model(inp, out)
m.load_weights('den3.weights.h5')
conv = tf.lite.TFLiteConverter.from_keras_model(m)
conv.optimizations = [tf.lite.Optimize.DEFAULT]
conv.target_spec.supported_types = [tf.float16]
b = conv.convert(); open('tono_denoise.tflite', 'wb').write(b); print('bytes', len(b))
# check
it = tf.lite.Interpreter(model_content=b); it.allocate_tensors()
y = np.load('clean_3.npy')[0:16].astype(np.float32)
img = np.zeros((T,T,3),np.float32)
for k in range(16): img[(k//4)*128:(k//4+1)*128,(k%4)*128:(k%4+1)*128]=y[k]
for s in (3,12):
    x = np.clip(img + np.random.default_rng(0).normal(size=img.shape).astype(np.float32)*s/255,0,1)
    inp4 = np.concatenate([x, np.full((T,T,1), s/10, np.float32)],-1)[None]
    it.set_tensor(it.get_input_details()[0]['index'], inp4); it.invoke()
    p = it.get_tensor(it.get_output_details()[0]['index'])[0]
    ps=lambda a: 10*np.log10(1/np.mean((a-img)**2))
    print('sigma', s, 'noisy %.2f -> tflite %.2f dB' % (ps(x), ps(p)))
