import numpy as np
BASE=72.0
AMP=25.0
H=64
C=10
OTHER=10

def _smooth_one(h):
    k = np.array([1.0, 2.0, 1.0], dtype=np.float32)
    k /= k.sum()
    a = h.astype(np.float32)
    for axis in (0, 1):
        pad = [(1, 1) if i == axis else (0, 0) for i in range(2)]
        p = np.pad(a, pad, mode='edge')
        a = sum(k[i] * np.take(p, range(i, i + a.shape[axis]), axis=axis) for i in range(3))
    return a

def norm_heights(raw):
    raw = raw.astype(np.float32)
    out = np.empty_like(raw)
    for i in range(raw.shape[0]):
        out[i] = np.clip((_smooth_one(raw[i]) - BASE) / AMP, -1.0, 1.0)
    return out

def one_hot_groups(g):
    g=g.astype(np.uint8).copy()
    g[g>=OTHER]=2  # other/unseen -> plains
    out=np.zeros((g.shape[0], C, g.shape[1], g.shape[2]), dtype=np.float32)
    for c in range(C):
        out[:,c][g==c]=1.0
    return out

def load_split(prefix):
    h=np.load(prefix+'.npy')
    g=np.load(prefix+'_groups.npy')
    return norm_heights(h), one_hot_groups(g)
