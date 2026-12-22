"""Height-map normalization shared with the mod (assets/npudiff/heightmap.properties).

The mod reads the very same file from its jar, so the training and the generation side
cannot drift apart.  Changing the config requires a retrain.

    forward(h)  : height -> normalized v   (training side)
    inverse(v)  : normalized v -> height   (generation side, mirrors HeightMap.toHeight)
"""
import os
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
PROPS_PATH = os.path.join(HERE, '..', 'npudiff', 'src', 'main', 'resources',
                           'assets', 'npudiff', 'heightmap.properties')

DEFAULTS = {
    'transform': 'softknee',
    'base': 72.0,
    'amp': 25.0,
    'knee': 1.0,
    'tail_slope': 0.15,
    'clip': 1.0,
    'out_clip': 1.25,
    'smooth_output': 0,
}

_CASTS = {
    'base': float, 'amp': float, 'knee': float, 'tail_slope': float,
    'clip': float, 'out_clip': float, 'smooth_output': int,
}


def load_config(path=PROPS_PATH):
    cfg = dict(DEFAULTS)
    with open(path, 'r', encoding='utf-8') as f:
        for line in f:
            line = line.split('#', 1)[0].strip()
            if not line or '=' not in line:
                continue
            k, v = line.split('=', 1)
            k = k.strip()
            if k in cfg:
                cfg[k] = v.strip()
    for k, cast in _CASTS.items():
        cfg[k] = cast(cfg[k])
    return cfg


CFG = load_config()


def forward(h, cfg=None):
    """Height -> normalized v.  Training side."""
    cfg = cfg or CFG
    x = (np.asarray(h, dtype=np.float64) - cfg['base']) / cfg['amp']
    t = cfg['transform']
    if t == 'linear':
        return np.clip(x, -cfg['clip'], cfg['clip'])
    if t == 'tanh':
        return np.tanh(x)
    if t == 'softknee':
        k = cfg['knee']
        s = cfg['tail_slope']
        ax = np.abs(x)
        mag = np.where(ax <= k, ax, k + s * (ax - k))
        return np.sign(x) * mag
    raise ValueError('unknown transform: %s' % t)


def inverse(v, cfg=None):
    """Normalized v -> height.  Generation side; mirrors HeightMap.toHeight exactly."""
    cfg = cfg or CFG
    v = np.asarray(v, dtype=np.float64)
    t = cfg['transform']
    if t == 'linear':
        c = np.clip(v, -cfg['out_clip'], cfg['out_clip'])
        return cfg['base'] + cfg['amp'] * c
    if t == 'tanh':
        c = np.clip(v, -0.999, 0.999)
        return cfg['base'] + cfg['amp'] * np.arctanh(c)
    if t == 'softknee':
        k = cfg['knee']
        s = cfg['tail_slope']
        av = np.abs(v)
        mag = np.where(av <= k, av, k + (av - k) / s)
        return cfg['base'] + cfg['amp'] * np.sign(v) * mag
    raise ValueError('unknown transform: %s' % t)
