import numpy as np

BASE = 72.0
AMP = 25.0
P = 32

def smooth_one(h):
    """One 3x3 binomial pass on a 32x32 height patch, edge clamped."""
    k = np.array([1.0, 2.0, 1.0], dtype=np.float32)
    k /= k.sum()
    a = h.astype(np.float32)
    for axis in (0, 1):
        pad = [(1, 1) if i == axis else (0, 0) for i in range(2)]
        p = np.pad(a, pad, mode='edge')
        a = sum(k[i] * np.take(p, range(i, i + a.shape[axis]), axis=axis) for i in range(3))
    return a

def prepare(raw):
    raw = raw.astype(np.float32)
    out = np.empty_like(raw)
    for i in range(raw.shape[0]):
        sm = smooth_one(raw[i])
        out[i] = np.clip((sm - BASE) / AMP, -1.0, 1.0)
    return out

def load_raw(paths):
    return np.concatenate([np.load(p) for p in paths], axis=0)
