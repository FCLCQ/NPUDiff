import os, glob, re, time
import numpy as np
from anvil import Region

GROUND={1,2,3,12,13,82,24,80,78,159,172,174,110}
WINDOW=16
STRIDE=2  # chunks between window starts

def extract_world(world_dir):
    regions={}; present=set()
    for rp in sorted(glob.glob(os.path.join(world_dir,'region','*.mca'))):
        m=re.match(r'r\.(-?\d+)\.(-?\d+)\.mca', os.path.basename(rp))
        if not m: continue
        rx,rz=int(m.group(1)),int(m.group(2))
        reg=Region.from_file(rp); regions[(rx,rz)]=reg
        for lx in range(32):
            for lz in range(32):
                if reg.chunk_location(lx,lz)!=(0,0):
                    present.add((rx*32+lx, rz*32+lz))
    if not present: return np.zeros((0,32,32),np.float32)
    xs=[c[0] for c in present]; zs=[c[1] for c in present]
    minx,maxx=min(xs),max(xs); minz,maxz=min(zs),max(zs)
    ncx=maxx-minx+1; ncz=maxz-minz+1
    px_n=ncx*2; pz_n=ncz*2
    grid=np.zeros((pz_n,px_n),dtype=np.float32)
    # chunk presence grid
    cpresent=np.zeros((ncz,ncx),dtype=bool)
    for cx,cz in present: cpresent[cz-minz, cx-minx]=True
    cache={}
    for pi in range(px_n):
        cx=minx+pi//2; lx=8*(pi%2)
        for pj in range(pz_n):
            cz=minz+pj//2; lz=8*(pj%2)
            if (cx,cz) not in present: continue
            ch=cache.get((cx,cz))
            if ch is None:
                reg=regions.get((cx//32, cz//32))
                if reg is None: continue
                ch=reg.get_chunk(cx%32, cz%32); cache[(cx,cz)]=ch
            top=0
            for y in range(130,0,-1):
                b=ch.get_block(lx,y,lz)
                if getattr(b,'id',None) in GROUND:
                    top=y; break
            grid[pj,pi]=top
    patches=[]
    for scz in range(0, ncz-WINDOW+1, STRIDE):
        for scx in range(0, ncx-WINDOW+1, STRIDE):
            if not cpresent[scz:scz+WINDOW, scx:scx+WINDOW].all(): continue
            pz0=scz*2; px0=scx*2
            patches.append(grid[pz0:pz0+32, px0:px0+32].copy())
    return np.stack(patches) if patches else np.zeros((0,32,32),np.float32)
