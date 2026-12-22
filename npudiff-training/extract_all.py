import os, glob, sys
import numpy as np
sys.path.insert(0, '/root/Documents/deepseek-harness/default-workspace/npudiff-training')
from extract_fast import extract_world

OUT = '/root/Documents/deepseek-harness/default-workspace/npudiff-training/vanilla_data'
VAL_SEEDS = {12345, 1, 42, 999}
train = []
test = []
missing = 0
for wd in sorted(glob.glob('/tmp/vanilla_gen/s*/world')):
    seed = int(os.path.basename(os.path.dirname(wd))[1:]) if os.path.basename(os.path.dirname(wd)).startswith('s') else None
    if seed is None:
        continue
    if not os.path.exists(os.path.join(wd, 'region')):
        missing += 1
        continue
    p = extract_world(wd)
    if len(p) == 0:
        missing += 1
        continue
    (test if seed in VAL_SEEDS else train).append(p)
    print('seed', seed, 'patches', len(p), flush=True)
arr = np.concatenate(train, axis=0) if train else np.zeros((0, 32, 32), np.float32)
tst = np.concatenate(test, axis=0) if test else np.zeros((0, 32, 32), np.float32)
np.save(os.path.join(OUT, 'vanilla_train.npy'), arr)
np.save(os.path.join(OUT, 'vanilla_test.npy'), tst)
print('saved train', arr.shape, 'test', tst.shape, 'skipped', missing)
