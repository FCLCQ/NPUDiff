import csv
import numpy as np
from dataset64 import norm_heights

COND = 15
C = 10
FEATURES = 5
RULE_CSV = '/root/Documents/deepseek-harness/default-workspace/npudiff-training/offline/rules/biomes_1.12.2.csv'

def load_table():
    table = np.zeros((5, 256), dtype=np.float32)
    table[0, :] = 0.5 / 2.0   # temperature
    table[1, :] = 0.5         # rainfall
    table[2, :] = 0.0         # base height
    table[3, :] = 0.2 / 0.5   # height variation
    table[4, :] = 1.0         # can rain
    for r in csv.DictReader(open(RULE_CSV)):
        i = int(r['id'])
        table[0, i] = float(r['temperature']) / 2.0
        table[1, i] = float(r['rainfall'])
        table[2, i] = float(r['base_height'])
        table[3, i] = float(r['height_variation']) / 0.5
        table[4, i] = 1.0 if r['can_rain'].lower() == 'true' else 0.0
    return table

TABLE = load_table()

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
    g = np.load(prefix + '_groups.npy')
    ids = np.load(prefix + '_ids.npy')
    return norm_heights(h), build_conditions(ids, g)
