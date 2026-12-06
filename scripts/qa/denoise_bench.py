# Standalone check of denoiser .tflite models: pip install ai-edge-litert numpy; python denoise_bench.py a.tflite b.tflite ...
# A model with a 4-channel input gets the noise level as sigma/10 (0-255 units) in channel 4.
import sys
import numpy as np
from ai_edge_litert.interpreter import Interpreter
T=512; rng=np.random.default_rng(1)
yy,xx=np.mgrid[0:T,0:T].astype(np.float64)
lin=np.full((T,T,3),0.18)
# texture box (fabric-like): 20..236 x 20..236
tex=np.zeros((T,T))
for k in range(6):
    f=0.05+0.02*k; a=rng.uniform(0,np.pi); p=rng.uniform(0,np.pi)
    tex+=np.sin(2*np.pi*f*(xx*np.cos(a)+yy*np.sin(a))+p)
TB=(slice(20,236),slice(20,236))
for c,s in enumerate([1,0.95,0.85]): lin[...,c][TB]=0.25*s*(1+0.25*tex[TB]/2.5)
# siemens star centre (384,128) r 110
cx,cy,R=384,128,110; d=np.hypot(xx-cx,yy-cy); ang=np.arctan2(yy-cy,xx-cx)
star=(d<R); lin[star]=np.where(np.sin(36*ang[star])>0,0.6,0.04)[:,None]
# slanted edge box 276..492 x 276..492
EB=(slice(276,492),slice(276,492)); side=(xx-384)-(yy-276)*0.087
e=np.where(side>0,0.6,0.04); lin[EB]=e[EB][...,None]
# flat grey 20..236 x 300..480 (0.18 already); colour patches
cols=[(0.45,0.30,0.24),(0.2,0.45,0.2),(0.2,0.28,0.55),(0.7,0.15,0.15)]
CP=[(slice(300+i*45,335+i*45),slice(150,236)) for i in range(4)]
for (s,c) in zip(CP,cols): lin[s]=c
enc=lambda v: np.where(v<=0.0031308,12.92*v,1.055*np.power(np.clip(v,0,1),1/2.4)-0.055)
clean=enc(lin)*255
FLAT=(slice(300,480),slice(20,130))
def luma(im): return 0.299*im[...,0]+0.587*im[...,1]+0.114*im[...,2]
def run(model,img,sig=0):
    it=Interpreter(model); it.allocate_tensors()
    inp=it.get_input_details()[0]; x=(img/255).astype(np.float32)
    if inp['shape'][-1]==4: x=np.concatenate([x,np.full(x.shape[:2]+(1,),sig/10,np.float32)],-1)
    it.set_tensor(inp['index'],x[None])
    it.invoke(); return it.get_tensor(it.get_output_details()[0]['index'])[0]*255
def texkept(o):
    a=luma(clean)[TB].ravel(); b=luma(o)[TB].ravel(); a=a-a.mean(); b=b-b.mean(); return (a@b)/(a@a)
def stardetail(o):
    m=(d>R*0.3)&(d<R*0.4); return luma(o)[m].std()/luma(clean)[m].std()
def rise(o):
    rows=[]
    L=luma(o)
    for y in range(290,480,4):
        r=L[y-2:y+3,280:488].mean(0); lo,hi=r[:20].mean(),r[-20:].mean()
        t1,t9,mid=lo+.1*(hi-lo),lo+.9*(hi-lo),lo+.5*(hi-lo)
        c=np.argmax(r>=mid); i1=c
        while i1>0 and r[i1]>t1: i1-=1
        i9=c
        while i9<len(r)-1 and r[i9]<t9: i9+=1
        rows.append(i9-i1)
    return np.median(rows)
def noise(o): return luma(o)[FLAT].std()
def hue(o):
    err=[]
    for s in CP:
        m=o[s].reshape(-1,3).mean(0); c=clean[s].reshape(-1,3).mean(0)
        err.append((abs(m[0]/m[1]-c[0]/c[1])/(c[0]/c[1])+abs(m[2]/m[1]-c[2]/c[1])/(c[2]/c[1]))/2)
    return np.mean(err)*100
print("clean edge rise",rise(clean))
for sig in [1.5,3,5,8,12]:
    noisy=np.clip(clean+rng.normal(0,sig,clean.shape),0,255)
    for name,o in [("noisy",noisy)]+[(m.rsplit('/',1)[-1][:12],run(m,noisy,sig)) for m in sys.argv[1:]]:
        print(f"sigma {sig:>4}: {name:12} noise {noise(o):5.2f}  texture kept {texkept(o):4.2f}  star detail {stardetail(o):4.2f}  edge {rise(o):4.1f}px  hue {hue(o):4.1f}%")
