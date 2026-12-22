import os, glob, sys
import numpy as np
sys.path.insert(0, '/root/Documents/deepseek-harness/default-workspace/npudiff-training')
from extract64 import extract_world

OUT = '/root/Documents/deepseek-harness/default-workspace/npudiff-training/vanilla_data'
VAL_SEEDS = {12345, 1, 42, 999}
train_h=[]; train_g=[]; test_h=[]; test_g=[]
skipped=0
for wd in sorted(glob.glob('/tmp/vanilla_gen/s*/world')):
    d=os.path.basename(os.path.dirname(wd))
    if not d.startswith('s'): continue
    try: seed=int(d[1:])
    except ValueError: continue
    try: h,g=extract_world(wd)
    except Exception as e:
        print('seed',seed,'failed',e,flush=True); skipped+=1; continue
    if h is None or len(h)==0:
        print('seed',seed,'empty',flush=True); skipped+=1; continue
    if seed in VAL_SEEDS:
        test_h.append(h); test_g.append(g)
    else:
        train_h.append(h); train_g.append(g)
    print('seed',seed,'patches',len(h),'groups',np.bincount(g.ravel(),minlength=11).tolist(),flush=True)
th=np.concatenate(train_h,axis=0) if train_h else np.zeros((0,64,64),np.uint8)
tg=np.concatenate(train_g,axis=0) if train_g else np.zeros((0,64,64),np.uint8)
sh=np.concatenate(test_h,axis=0) if test_h else np.zeros((0,64,64),np.uint8)
sg=np.concatenate(test_g,axis=0) if test_g else np.zeros((0,64,64),np.uint8)
np.save(OUT+'/vanilla64_train.npy', th); np.save(OUT+'/vanilla64_train_groups.npy', tg)
np.save(OUT+'/vanilla64_test.npy', sh); np.save(OUT+'/vanilla64_test_groups.npy', sg)
print('saved train', th.shape, 'test', sh.shape, 'skipped', skipped)
print('train groups', np.bincount(tg.ravel(),minlength=11).tolist())
print('test groups', np.bincount(sg.ravel(),minlength=11).tolist())
print('height min/max/mean', int(th.min()), int(th.max()), round(float(th.mean()),2))
