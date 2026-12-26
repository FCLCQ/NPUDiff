"""高度归一化方案对比：用真实离线数据量出各 transform 的取舍。

用法（手机上，训练数据在 NPUD_OFFSCREEN_DIR）:
    NPUD_OFFSCREEN_DIR=/tmp/offscreen_out2 python3 check_heightmap.py
没有数据时加 --synthetic，用合成分布演示脚本本身。

要看的四个量:
  plateau  归一化后堆在边界上的像素比例 —— 白顶的直接成因
  res@H    1 个 v 单位对应多少方块（越大越粗）；res@60 与 linear 比就是主体精度代价
  max|v|   目标分布的最大幅度，决定极端群系在 MSE 里的话语权
  rt_err   forward->inverse 之后高度信息丢了多少方块（linear 会把整段山压成 0）
"""
import os
import sys
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from heightmap import CFG, forward, inverse, load_config   # noqa: E402

OFF = os.environ.get('NPUD_OFFSCREEN_DIR', '/tmp/offscreen_out2')
VAL_LOSS = 0.0684      # 当前服务的 raw 验证 loss（v 空间 MSE），用来粗略折算高度误差


def java_to_height(v, cfg):
    """逐字照抄 com.dsh.npudiff.HeightMap.toHeight，用来验证两端一致。"""
    t = cfg['transform']
    if t == 'tanh':
        c = np.clip(v, -0.999, 0.999)
        return cfg['base'] + cfg['amp'] * np.arctanh(c)
    if t == 'softknee':
        av = np.abs(v)
        mag = np.where(av <= cfg['knee'], av, cfg['knee'] + (av - cfg['knee']) / cfg['tail_slope'])
        return cfg['base'] + cfg['amp'] * np.sign(v) * mag
    c = np.clip(v, -cfg['out_clip'], cfg['out_clip'])
    return cfg['base'] + cfg['amp'] * c


def res_blocks_per_v(h, cfg):
    """1 个 v 单位覆盖多少方块（越大越粗）。"""
    x = (h - cfg['base']) / cfg['amp']
    t = cfg['transform']
    if t == 'linear':
        return cfg['amp'] if abs(x) <= cfg['clip'] else float('inf')
    if t == 'tanh':
        return cfg['amp'] * np.cosh(x) ** 2
    ax = abs(x)
    return cfg['amp'] if ax <= cfg['knee'] else cfg['amp'] / cfg['tail_slope']


def load_heights():
    out = []
    for i in range(4):
        p = os.path.join(OFF, 'w%d_heights.npy' % i)
        if os.path.exists(p):
            out.append(np.load(p))
    if out:
        return np.concatenate(out, axis=0).astype(np.float64)
    return None


def synthetic_heights(n=512):
    """合成分布：平原占多数、少量海洋和高山，用来演示脚本本身。"""
    rng = np.random.RandomState(7)
    bulk = rng.normal(66, 9, size=(n, 64, 64))
    sea = rng.normal(45, 6, size=(n // 4, 64, 64))
    mountain = rng.normal(115, 18, size=(n // 8, 64, 64))
    return np.clip(np.concatenate([bulk, sea, mountain], axis=0), 20, 190)


def variants(base_cfg):
    """候选方案：linear（旧）、tanh、softknee 的几档尾斜率。"""
    out = []
    c = dict(base_cfg); c['transform'] = 'linear'; out.append(('linear', c))
    c = dict(base_cfg); c['transform'] = 'tanh'; out.append(('tanh', c))
    for s in (0.2, 0.35, 0.5, 1.0):
        c = dict(base_cfg); c['transform'] = 'softknee'; c['tail_slope'] = s
        out.append(('softknee s=%.2f' % s, c))
    return out


def report(h):
    base_cfg = load_config()
    print('原始高度: min=%.0f max=%.0f mean=%.1f p99=%.0f p1=%.0f'
          % (h.min(), h.max(), h.mean(), np.percentile(h, 99), np.percentile(h, 1)))
    print()
    print('%-16s %8s %8s %7s %8s %8s %8s %8s %9s' %
          ('方案', 'plateau%', 'max|v|', 'res@60', 'res@100', 'res@130', 'res@179', 'rt_err', 'rmse@60'))
    for name, cfg in variants(base_cfg):
        v = forward(h, cfg)
        # 平台 = 高度信息被压没的像素比例：局部斜率 |dv/dh| 低于主体斜率的 20%
        gx = np.abs(np.gradient(v, axis=2)); gz = np.abs(np.gradient(v, axis=1))
        slope = np.sqrt(gx * gx + gz * gz) + 1e-12
        bulk = np.median(slope)
        plate = float((slope < 0.2 * bulk).mean() * 100.0)
        back = inverse(v, cfg)
        rt = float(np.abs(back - h).max())
        mirror = float(np.abs(java_to_height(v, cfg) - back).max())
        assert mirror < 1e-9, 'python inverse 与 Java toHeight 不一致: %s' % name
        r60 = res_blocks_per_v(60, cfg)
        r100 = res_blocks_per_v(100, cfg)
        r130 = res_blocks_per_v(130, cfg)
        r179 = res_blocks_per_v(179, cfg)
        rmse = np.sqrt(VAL_LOSS) * r60
        print('%-16s %8.2f %8.3f %7.1f %8.1f %8.1f %8.1f %8.1f %9.2f'
              % (name, plate, float(np.abs(v).max()), r60, r100, r130, r179, rt, rmse))
    print()
    print('读法:')
    print('  plateau%% 高 = 大量像素被压到同一个归一化值 -> 模型学出平台 -> 白顶。')
    print('  res@60  主体（平原/海岸）分辨率，linear=25 是当前水平；越大越粗。')
    print('  res@130 130 方块附近的分辨率；linear 是 inf（平台），tanh 极端小（几乎不可分辨）。')
    print('  max|v|  目标分布最大幅度，越大说明极端群系在 MSE 里的话语权越强。')
    print('  rt_err  forward->inverse 丢掉的高度（linear 把整段山压成 0）。')
    print('  rmse@60 按当前 val loss %.4f 粗略折算的主体高度误差（方块）。' % VAL_LOSS)


def verify_java(path):
    """和 Java 侧 HeightMap.toHeight 逐点对拍。"""
    cfg = load_config()
    worst = 0.0
    n = 0
    for line in open(path, 'r', encoding='utf-8'):
        parts = line.split()
        if len(parts) != 3 or parts[0] != 'v':
            continue
        v = float(parts[1])
        want = float(parts[2])
        got = float(java_to_height(np.array([v]), cfg)[0])
        worst = max(worst, abs(got - want))
        n += 1
    print('Java 对拍: %d 个采样点，最大偏差 %.6g 方块' % (n, worst))
    assert n > 0, '没有读到 Java 输出'
    assert worst < 1e-3, 'Java 与 Python 的映射不一致，最大偏差 %g' % worst
    print('一致 ✓')


if __name__ == '__main__':
    if '--java-out' in sys.argv:
        verify_java(sys.argv[sys.argv.index('--java-out') + 1])
        sys.exit(0)
    h = load_heights()
    if h is None or '--synthetic' in sys.argv:
        print('（未找到 %s，使用合成数据）' % OFF)
        h = synthetic_heights()
    report(h)
