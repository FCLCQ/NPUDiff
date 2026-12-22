import csv
import os
import numpy as np
from dataset64 import norm_heights

COND = 15
C = 10
FEATURES = 5
RULE_CSV = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'offline', 'rules', 'biomes_1.12.2.csv')
KNOWN_IDS = set()

def load_table():
    table = np.zeros((5, 256), dtype=np.float32)
    table[0, :] = 0.5 / 2.0   # temperature
    table[1, :] = 0.5         # rainfall
    table[2, :] = 0.0         # base height
    table[3, :] = 0.2 / 0.5   # height variation
    table[4, :] = 1.0         # can rain
    for r in csv.DictReader(open(RULE_CSV)):
        i = int(r['id'])
        KNOWN_IDS.add(i)
        table[0, i] = float(r['temperature']) / 2.0
        table[1, i] = float(r['rainfall'])
        table[2, i] = float(r['base_height'])
        table[3, i] = float(r['height_variation']) / 0.5
        table[4, i] = 1.0 if r['can_rain'].lower() == 'true' else 0.0
    return table

TABLE = load_table()
KNOWN = np.zeros(256, dtype=bool)
# table coverage is checked against CSV ids below

GROUP = np.full(256, 2, dtype=np.int64)
for _ids, _g in [
    ([0, 7, 10, 11, 24], 0),
    ([16, 25, 26], 1),
    ([1, 129], 2),
    ([4, 18, 27, 28, 29, 132, 151, 152, 153], 3),
    ([5, 12, 13, 19, 30, 31, 32, 33, 133, 140, 154, 155, 156, 157], 4),
    ([2, 17, 35, 36, 130, 158, 159], 5),
    ([21, 22, 23, 149, 150], 6),
    ([37, 38, 39, 165, 166, 167, 168, 169], 7),
    ([3, 20, 34, 131], 8),
    ([6, 134], 9),
    ([160, 161], 4),
    ([162], 8),
    ([163, 164], 5),
]:
    for _i in _ids:
        GROUP[_i] = _g

def build_conditions(ids, groups):
    ids = ids.astype(np.int32)
    g = groups.astype(np.int32).copy()
    g[g >= 10] = 2
    n = ids.shape[0]
    cond = np.zeros((n, COND, 64, 64), dtype=np.float32)
    for c in range(C):
        cond[:, c][g == c] = 1.0
    for k in range(FEATURES):
        cond[:, C + k] = TABLE[k][ids]
    return cond

def load_split(prefix):
    h = np.load(prefix + '_heights.npy')
    ids = np.load(prefix + '_ids.npy')
    # 用群系 ID 重新推出修正后的类别，不沿用旧数据里 160..169 全标成恶地的 groups。
    g = GROUP[ids.astype(np.int64)]
    missing = sorted(set(int(v) for v in np.unique(ids)) - KNOWN_IDS)
    if missing:
        raise ValueError('biome ids missing from ' + RULE_CSV + ': ' + str(missing))
    return norm_heights(h), build_conditions(ids, g)
