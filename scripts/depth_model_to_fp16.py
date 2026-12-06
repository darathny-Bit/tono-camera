"""Rewrites a float32 TFLite model with half-precision weights (about half the size).

How app/src/main/assets/depth_anything_v2.tflite was made:
  pip install ai-edge-litert numpy
  download and unzip https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/depth_anything_v2/releases/v0.67.0/depth_anything_v2-tflite-float.zip
  python3 scripts/depth_model_to_fp16.py depth_anything_v2.tflite app/src/main/assets/depth_anything_v2.tflite

Each large float32 constant is stored as float16 and turned back into float32 by a DEQUANTIZE
step when the model loads. On ten test photos the depth output differed from the original by
under 0.03% of its range on average.
"""
import sys, numpy as np, flatbuffers
from ai_edge_litert import schema_py_generated as s
src, dst = sys.argv[1], sys.argv[2]
m = s.ModelT.InitFromPackedBuf(open(src, 'rb').read(), 0)
g = m.subgraphs[0]
# opcode for DEQUANTIZE v3 (float16)
oc = s.OperatorCodeT(); oc.builtinCode = s.BuiltinOperator.DEQUANTIZE; oc.deprecatedBuiltinCode = s.BuiltinOperator.DEQUANTIZE; oc.version = 3
m.operatorCodes.append(oc); deq_idx = len(m.operatorCodes) - 1
users = {}
for t in g.tensors: users[t.buffer] = users.get(t.buffer, 0) + 1
new_ops = []; saved = 0; n = 0
for ti, t in enumerate(list(g.tensors)):
    if t.type != s.TensorType.FLOAT32 or t.buffer == 0: continue
    buf = m.buffers[t.buffer]
    if buf.data is None or len(buf.data) < 1024 or users[t.buffer] != 1: continue
    if getattr(buf, 'offset', 0) or getattr(buf, 'size', 0): raise SystemExit('external buffer')
    f32 = np.frombuffer(np.asarray(buf.data, dtype=np.uint8).tobytes(), dtype='<f4')
    f16 = f32.astype('<f2')
    if not np.all(np.isfinite(f16)): raise SystemExit('overflow in ' + str(t.name))
    saved += len(buf.data) // 2; n += 1
    buf.data = np.frombuffer(f16.tobytes(), dtype=np.uint8)
    t16 = s.TensorT(); t16.name = (t.name.decode() if isinstance(t.name, bytes) else t.name) + '_f16'
    t16.shape = t.shape; t16.type = s.TensorType.FLOAT16; t16.buffer = t.buffer
    t.buffer = 0
    g.tensors.append(t16)
    op = s.OperatorT(); op.opcodeIndex = deq_idx; op.inputs = [len(g.tensors) - 1]; op.outputs = [ti]
    op.builtinOptionsType = s.BuiltinOptions.DequantizeOptions; op.builtinOptions = s.DequantizeOptionsT()
    new_ops.append(op)
g.operators = new_ops + list(g.operators)
b = flatbuffers.Builder(1 << 26)
b.Finish(m.Pack(b), b'TFL3')
open(dst, 'wb').write(b.Output())
print('converted', n, 'tensors, saved MB', saved / 1e6)
