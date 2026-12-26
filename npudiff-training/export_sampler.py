import sys, os, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import torch
from model_v3 import TinyUNetV3
from collections import Counter
import onnx
from heightmap import CFG

OUT = os.path.dirname(os.path.abspath(__file__))
ckpt = sys.argv[1] if len(sys.argv) > 1 else os.path.join(OUT, 'cond3_v3_ckpt_2000.pt')
which = sys.argv[2] if len(sys.argv) > 2 else 'model'
steps = int(sys.argv[3]) if len(sys.argv) > 3 else 16
ck = torch.load(ckpt, map_location='cpu')
base = 16
c = int(ck.get('cond', 15))

def planes(t):
    def mk(n):
        tv = t.view(-1, 1, 1, 1).expand(-1, 1, n, n)
        return torch.cat([tv, tv * tv, tv * tv * tv], 1)
    return mk(64), mk(32), mk(16), mk(8)

class HeunSampler(torch.nn.Module):
    def __init__(self, vel, steps, cfg):
        super().__init__()
        self.vel = vel
        self.steps = steps
        self.base = float(cfg['base'])
        self.amp = float(cfg['amp'])
        self.knee = float(cfg['knee'])
        self.tail = float(cfg['tail_slope'])
        self.transform = cfg['transform']
    def inverse(self, v):
        if self.transform == 'softknee':
            av = torch.abs(v)
            mag = av - torch.relu(av - self.knee) * (1.0 - 1.0 / self.tail)
            sign = v / (av + 1e-6)
            return self.base + self.amp * sign * mag
        if self.transform == 'tanh':
            return self.base + self.amp * torch.atanh(torch.clamp(v, -0.999, 0.999))
        return self.base + self.amp * torch.clamp(v, -1.25, 1.25)
    def forward(self, noise, cond):
        x = noise
        dt = 1.0 / self.steps
        for s in range(self.steps):
            t = torch.full((1,), s / self.steps)
            v1 = self.vel(x, cond, *planes(t))
            xp = x + dt * v1
            t2 = torch.full((1,), (s + 1) / self.steps)
            v2 = self.vel(xp, cond, *planes(t2))
            x = x + 0.5 * dt * (v1 + v2)
        return self.inverse(x)

vel = TinyUNetV3(base, c)
vel.load_state_dict(ck[which])
vel.eval()
m = HeunSampler(vel, steps, CFG).eval()
noise = torch.randn(1, 1, 64, 64)
cond = torch.ones(1, c, 64, 64) * 0.4
with torch.no_grad():
    y = m(noise, cond)
path = os.path.join(OUT, 'diff_terrain_sampler.onnx')
torch.onnx.export(m, (noise, cond), path, opset_version=17,
                  input_names=['noise', 'cond'], output_names=['height'],
                  do_constant_folding=True, dynamo=False)
mo = onnx.load(path)
print('size', os.path.getsize(path), 'ops', Counter(n.op_type for n in mo.graph.node))
for i in mo.graph.input:
    print('IN', i.name, [d.dim_value for d in i.type.tensor_type.shape.dim])
for o in mo.graph.output:
    print('OUT', o.name, [d.dim_value for d in o.type.tensor_type.shape.dim])
print('y', float(y.min()), float(y.max()), float(y.mean()))
