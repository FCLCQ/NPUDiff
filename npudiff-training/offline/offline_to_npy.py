import struct, sys
import numpy as np

def read_bin(path):
    with open(path, 'rb') as f:
        magic = f.read(4)
        if magic not in (b'NPG1', b'NPG2'):
            raise SystemExit('bad magic ' + repr(magic))
        n = struct.unpack('>i', f.read(4))[0]
        hs = np.empty((n, 64, 64), dtype=np.uint8)
        gs = np.empty((n, 64, 64), dtype=np.uint8)
        ids = np.empty((n, 64, 64), dtype=np.uint8) if magic == b'NPG2' else None
        for i in range(n):
            hs[i] = np.frombuffer(f.read(64 * 64), dtype=np.uint8).reshape(64, 64)
            gs[i] = np.frombuffer(f.read(64 * 64), dtype=np.uint8).reshape(64, 64)
            if ids is not None:
                ids[i] = np.frombuffer(f.read(64 * 64), dtype=np.uint8).reshape(64, 64)
        return hs, gs, ids

if __name__ == '__main__':
    src, prefix = sys.argv[1], sys.argv[2]
    h, g, ids = read_bin(src)
    np.save(prefix + '_heights.npy', h)
    np.save(prefix + '_groups.npy', g)
    if ids is not None:
        np.save(prefix + '_ids.npy', ids)
    print(prefix, 'patches', len(h), 'height min/max/mean', int(h.min()), int(h.max()), round(float(h.mean()), 2))
    print('groups', np.bincount(g.ravel(), minlength=11).tolist())
