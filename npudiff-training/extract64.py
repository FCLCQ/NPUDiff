import os, glob, re, time
import numpy as np
from anvil import Region

GROUND={1,2,3,12,13,82,24,80,78,159,172,174,110}
WINDOW=16
STRIDE=2
NGROUP=11

# 1.12.2 biome id -> category used for one-hot conditioning
GROUPS = {
    0:0,7:0,10:0,11:0,24:0,          # water
    16:1,25:1,26:1,                  # beach
    1:2,129:2,                       # plains
    4:3,18:3,27:3,28:3,29:3,132:3,151:3,152:3,153:3,  # forest
    5:4,12:4,13:4,19:4,30:4,31:4,32:4,33:4,133:4,140:4,154:4,155:4,156:4,157:4, # taiga/snow
    2:5,17:5,35:5,36:5,130:5,158:5,159:5,             # desert/savanna
    21:6,22:6,23:6,149:6,150:6,                       # jungle
    37:7,38:7,39:7,160:7,161:7,162:7,163:7,164:7,165:7,166:7,167:7,168:7,169:7, # mesa
    3:8,20:8,34:8,131:8,                             # mountains
    6:9,134:9,                                       # swamp
}

def group_of(bid):
    return GROUPS.get(bid & 0xff, 10)

def _biome_id(ch, lx, lz):
    arr = ch.data['Biomes'].value
    v = arr[(lz & 15) * 16 + (lx & 15)]
    return v & 0xff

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
    if not present: return None, None
    xs=[c[0] for c in present]; zs=[c[1] for c in present]
    minx,maxx=min(xs),max(xs); minz,maxz=min(zs),max(zs)
    ncx=maxx-minx+1; ncz=maxz-minz+1
    cpresent=np.zeros((ncz,ncx),dtype=bool)
    for cx,cz in present: cpresent[cz-minz, cx-minx]=True
    # 4-block grid: 4 samples per chunk axis
    hgrid=np.zeros((ncz*4, ncx*4),dtype=np.uint8)
    ggrid=np.zeros((ncz*4, ncx*4),dtype=np.uint8)
    cache={}
    for gz in range(ncz*4):
        cz=minz+gz//4; lz=4*(gz%4)
        for gx in range(ncx*4):
            cx=minx+gx//4; lx=4*(gx%4)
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
            hgrid[gz,gx]=top
            ggrid[gz,gx]=group_of(_biome_id(ch,lx,lz))
    patches=[]; groups=[]
    for scz in range(0, ncz-WINDOW+1, STRIDE):
        for scx in range(0, ncx-WINDOW+1, STRIDE):
            if not cpresent[scz:scz+WINDOW, scx:scx+WINDOW].all(): continue
            z0=scz*4; x0=scx*4
            patches.append(hgrid[z0:z0+64, x0:x0+64].copy())
            groups.append(ggrid[z0:z0+64, x0:x0+64].copy())
    if not patches:
        return np.zeros((0,64,64),np.uint8), np.zeros((0,64,64),np.uint8)
    return np.stack(patches), np.stack(groups)

if __name__ == '__main__':
    import sys
    for wd in sys.argv[1:]:
        t=time.time(); h,g=extract_world(wd)
        if h is None: print(wd,'missing'); continue
        print(wd, 'patches', h.shape, 't', round(time.time()-t,1), 'h', h.min() if len(h) else '-', h.max() if len(h) else '-', 'groups', np.bincount(g.ravel(), minlength=NGROUP).tolist() if len(g) else [])
