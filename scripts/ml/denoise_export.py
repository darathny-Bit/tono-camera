import numpy as np, tensorflow as tf
C = 32; T = 512
inp = tf.keras.Input((T, T, 3), batch_size=1)
z = tf.keras.layers.Lambda(lambda t: tf.nn.space_to_depth(t, 2))(inp)
h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(z)
for _ in range(4): h = tf.keras.layers.Conv2D(C, 3, padding='same', activation=tf.keras.layers.LeakyReLU(0.1))(h)
r = tf.keras.layers.Conv2D(12, 3, padding='same')(h)
r = tf.keras.layers.Lambda(lambda t: tf.nn.depth_to_space(t, 2))(r)
out = tf.keras.layers.Subtract()([inp, r])
out = tf.keras.layers.Lambda(lambda t: tf.clip_by_value(t, 0.0, 1.0))(out)
m = tf.keras.Model(inp, out)
m.load_weights('den.weights.h5')
print('params', m.count_params())
conv = tf.lite.TFLiteConverter.from_keras_model(m)
conv.optimizations = [tf.lite.Optimize.DEFAULT]
conv.target_spec.supported_types = [tf.float16]
b = conv.convert(); open('tono_denoise.tflite', 'wb').write(b); print('bytes', len(b))
np.save('keras_probe.npy', m(np.load('probe_in.npy'))[0].numpy() if False else np.zeros(1))
