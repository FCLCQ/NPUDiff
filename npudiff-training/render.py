import numpy as np, sys
from PIL import Image
def terrain_rgb(h):
    h=np.clip(h,0,1)
    stops=[0.0,0.18,0.32,0.55,0.75,0.9,1.0]
    cols=np.array([[30,80,130],[60,120,150],[70,140,80],[110,140,70],[140,110,70],[170,160,150],[245,250,255]],dtype=np.float32)
    rgb=np.zeros(h.shape+(3,),dtype=np.float32)
    for i in range(len(stops)-1):
        m=(h>=stops[i])&(h<=stops[i+1])
        t=(h[m]-stops[i])/(stops[i+1]-stops[i])
        rgb[m]=cols[i][None,:]*(1-t)[:,None]+cols[i+1][None,:]*t[:,None]
    rgb[h<stops[0]]=cols[0]; rgb[h>stops[-1]]=cols[-1]
    gy,gx=np.gradient(h*6.0)
    light=np.array([-0.6,0.6,0.75]); light/=np.linalg.norm(light)
    n=np.stack([-gx,-gy,np.ones_like(h)],axis=-1); n/=np.linalg.norm(n,axis=-1,keepdims=True)
    shade=np.clip((n*light).sum(-1),0,1); shade=0.45+0.75*shade
    return np.clip(rgb*shade[...,None],0,255).astype(np.uint8)
def save(arr, path, up=16):
    # arr: (B,n,n) in [-1,1]
    B,n,_=arr.shape
    tiles=[]
    for i in range(B):
        h=(arr[i]+1)/2
        im=Image.fromarray(h.astype(np.float32)).resize((n*up,n*up), Image.BILINEAR)
        tiles.append(terrain_rgb(np.array(im)))
    out=np.concatenate(tiles,axis=1)
    Image.fromarray(out).save(path)
if __name__=='__main__':
    src=sys.argv[1]; dst=sys.argv[2]; up=int(sys.argv[3]) if len(sys.argv)>3 else 16
    save(np.load(src), dst, up)
    print('saved', dst)
