import os, subprocess, sys, time, glob, json, re
import numpy as np
from anvil import Region

JAVA='/opt/toolchain/jdk8u514-b01/bin/java'
SERVER='/root/.gradle/caches/unimined/net/minecraft/minecraft/1.12.2/minecraft-1.12.2-server.jar'
ROOT='/tmp/vanilla_gen'
PORT=int(os.environ.get('SERVER_PORT','25565'))
GROUND={1,2,3,12,13,82,24,80,78,159,172,174,110}  # stone, grass, dirt, sand, gravel, clay, sandstone, snow, snow_layer, stained clay, hardened clay, podzol/mycelium
STRIDE=2  # chunks between window starts
WINDOW=16 # chunks per patch

def run_world(seed):
    d=os.path.join(ROOT,'s%d'%seed)
    os.makedirs(d,exist_ok=True)
    open(os.path.join(d,'eula.txt'),'w').write('eula=true\n')
    open(os.path.join(d,'server.properties'),'w').write(
        'server-port=%d\nlevel-seed=%d\nlevel-type=DEFAULT\nonline-mode=false\nmax-players=1\nview-distance=4\n'
        'spawn-animals=false\nspawn-monsters=false\ngenerate-structures=true\nallow-nether=false\n'
        'enable-query=false\nenable-rcon=false\n' % (PORT, seed))
    cmd=[JAVA,'-Xmx1200M','-jar',SERVER,'nogui']
    t0=time.time()
    p=subprocess.Popen(cmd,cwd=d,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,bufsize=1)
    done=False
    while True:
        line=p.stdout.readline()
        if not line: break
        if 'Done (' in line:
            done=True; break
        if time.time()-t0>50: break
    if not done:
        p.kill(); return None, 0
    time.sleep(0.5)
    try:
        p.stdin.write('stop\n'); p.stdin.flush()
    except Exception: pass
    try:
        p.wait(timeout=30)
    except subprocess.TimeoutExpired:
        p.kill(); p.wait()
    return d, time.time()-t0

def extract(seed, d):
    patches=[]
    for rp in sorted(glob.glob(os.path.join(d,'world','region','*.mca'))):
        m=re.match(r'r\.(-?\d+)\.(-?\d+)\.mca', os.path.basename(rp))
        if not m: continue
        rx,rz=int(m.group(1)),int(m.group(2))
        reg=Region.from_file(rp)
        present=set()
        for lx in range(32):
            for lz in range(32):
                if reg.chunk_location(lx,lz)!=(0,0):
                    present.add((rx*32+lx, rz*32+lz))
        if len(present)<WINDOW*WINDOW: continue
        xs=[c[0] for c in present]; zs=[c[1] for c in present]
        minx,maxx=min(xs),max(xs); minz,maxz=min(zs),max(zs)
        # cache chunks lazily
        chunks={}
        for wx in range(minx, maxx-WINDOW+2, STRIDE):
            for wz in range(minz, maxz-WINDOW+2, STRIDE):
                cells=[(wx+dx,wz+dz) for dx in range(WINDOW) for dz in range(WINDOW)]
                if any(c not in present for c in cells): continue
                patch=np.zeros((32,32),dtype=np.float32)
                ok=True
                try:
                    for pz in range(32):
                        for px in range(32):
                            cx=wx+px//2; cz=wz+pz//2
                            key=(cx,cz)
                            ch=chunks.get(key)
                            if ch is None:
                                ch=reg.get_chunk(cx%32, cz%32); chunks[key]=ch
                            lx=8*(px%2); lz=8*(pz%2)
                            top=0
                            for y in range(130,0,-1):
                                b=ch.get_block(lx,y,lz)
                                if getattr(b,'id',None) in GROUND:
                                    top=y; break
                            patch[pz,px]=top
                except Exception as e:
                    ok=False
                if ok: patches.append(patch)
    return np.stack(patches) if patches else np.zeros((0,32,32),np.float32)

if __name__=='__main__':
    seeds=[int(x) for x in sys.argv[1:]]
    allp=[]; stats=[]
    for seed in seeds:
        d,dt=run_world(seed)
        if d is None:
            print('seed',seed,'server failed', flush=True); continue
        p=extract(seed,d)
        print('seed',seed,'t=%.1fs'%dt,'patches',len(p), flush=True)
        if len(p): allp.append(p)
        stats.append({'seed':seed,'patches':len(p),'seconds':dt})
    if allp:
        arr=np.concatenate(allp,axis=0)
        out='/root/Documents/deepseek-harness/default-workspace/npudiff-training/vanilla_data/raw_%s.npy' % ('_'.join(map(str,seeds)))
        np.save(out,arr)
        print('saved',out,arr.shape,'min',arr.min(),'max',arr.max(),'mean',arr.mean())
        print('percentiles', np.percentile(arr,[1,5,25,50,75,95,99]))
        print('per-seed', stats)
