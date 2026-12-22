import sys, time, os
sys.path.insert(0, '/root/Documents/deepseek-harness/default-workspace/npudiff-training')
import numpy as np
import torch
from model_v3 import TinyUNetV3
from dataset64 import load_split

torch.set_num_threads(8)
torch.manual_seed(1)
np.random.seed(1)
OUT = '/root/Documents/deepseek-harness/default-workspace/npudiff-training'
tr_h, tr_c = load_split(OUT + '/vanilla_data/vanilla64_train')
te_h, te_c = load_split(OUT + '/vanilla_data/vanilla64_test')
print('train', tr_h.shape, 'test', te_h.shape, 'cond', tr_c.shape, flush=True)
print('train range', float(tr_h.min()), float(tr_h.max()), 'mean', round(float(tr_h.mean()),3), flush=True)
data = torch.from_numpy(tr_h).unsqueeze(1)
cond = torch.from_numpy(tr_c)
test_data = torch.from_numpy(te_h).unsqueeze(1)
test_cond = torch.from_numpy(te_c)
base = 16
C = 10
H = 64
steps = 3200
batch = 16
model = TinyUNetV3(base, C)
print('params', sum(p.numel() for p in model.parameters()), 'steps', steps, 'batch', batch, flush=True)
opt = torch.optim.Adam(model.parameters(), lr=1.5e-3)
sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=steps, eta_min=1e-4)
ema = {k: v.detach().clone() for k, v in model.state_dict().items()}
ema_decay = 0.995

def tplanes(t):
    def mk(m):
        tv = t.view(-1, 1, 1, 1).expand(-1, 1, m, m)
        return torch.cat([tv, tv * tv, tv * tv * tv], 1)
    return mk(H), mk(H // 2), mk(H // 4), mk(H // 8)

def sample(m, c, nsteps=32, seed=7, count=4):
    m.eval()
    with torch.no_grad():
        g = torch.Generator().manual_seed(seed)
        x = torch.randn(count, 1, H, H, generator=g)
        cc = c[:count]
        for i in range(nsteps):
            t = torch.full((count,), i / nsteps)
            tp = tplanes(t)
            x = x + (1.0 / nsteps) * m(x, cc, *tp)
    return x.squeeze(1).numpy()

def val_loss():
    m = TinyUNetV3(base, C)
    m.load_state_dict(ema)
    m.eval()
    tot = 0.0; n = 0
    with torch.no_grad():
        for i in range(0, test_data.shape[0], 16):
            x0 = test_data[i:i + 16]; c = test_cond[i:i + 16]; b = x0.shape[0]
            t = torch.rand(b) * 0.998 + 0.001
            eps = torch.randn_like(x0)
            tv = t.view(-1, 1, 1, 1)
            xt = (1 - tv) * eps + tv * x0
            tp = tplanes(t)
            pred = m(xt, c, *tp)
            tot += torch.mean((pred - (x0 - eps)) ** 2).item() * b
            n += b
    return tot / n

log = open(OUT + '/train64.log', 'a')
tstart = time.time()
loss_acc = 0.0
for step in range(1, steps + 1):
    idx = torch.randint(0, data.shape[0], (batch,))
    x0 = data[idx]; c = cond[idx]
    if torch.rand(1).item() < 0.5:
        x0 = torch.flip(x0, dims=[3]); c = torch.flip(c, dims=[3])
    if torch.rand(1).item() < 0.5:
        x0 = torch.flip(x0, dims=[2]); c = torch.flip(c, dims=[2])
    if torch.rand(1).item() < 0.5:
        x0 = torch.rot90(x0, 1, dims=[2, 3]); c = torch.rot90(c, 1, dims=[2, 3])
    t = torch.rand(batch) * 0.998 + 0.001
    eps = torch.randn_like(x0)
    tv = t.view(-1, 1, 1, 1)
    xt = (1 - tv) * eps + tv * x0
    tp = tplanes(t)
    pred = model(xt, c, *tp)
    loss = torch.mean((pred - (x0 - eps)) ** 2)
    opt.zero_grad(set_to_none=True)
    loss.backward()
    opt.step()
    sched.step()
    with torch.no_grad():
        for k, v in model.state_dict().items():
            ema[k].mul_(ema_decay).add_(v.detach(), alpha=1 - ema_decay)
    loss_acc += loss.item()
    if step % 50 == 0:
        msg = 'step %d loss %.5f lr %.2e elapsed %.1fs' % (step, loss_acc / 50, float(sched.get_last_lr()[0]), time.time() - tstart)
        print(msg, flush=True); log.write(msg + '\n'); log.flush(); loss_acc = 0.0
    if step % 400 == 0 or step == steps:
        torch.save({'model': model.state_dict(), 'ema': ema, 'base': base, 'cond': C}, OUT + '/v3_ckpt_%d.pt' % step)
        m = TinyUNetV3(base, C); m.load_state_dict(ema)
        np.save(OUT + '/v3_sample_%d.npy' % step, sample(m, test_cond))
        v = val_loss()
        msg = 'saved step %d val_loss %.5f' % (step, v)
        print(msg, flush=True); log.write(msg + '\n'); log.flush()
print('DONE', time.time() - tstart, flush=True)
