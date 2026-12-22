import sys, time, os, glob
sys.path.insert(0, '/root/Documents/deepseek-harness/default-workspace/npudiff-training')
import numpy as np
import torch
from model_v2 import TinyUNetV2
from dataset import prepare, load_raw

torch.set_num_threads(8)
torch.manual_seed(1)
np.random.seed(1)
OUT = '/root/Documents/deepseek-harness/default-workspace/npudiff-training'
raw_train = np.load(OUT + '/vanilla_data/vanilla_train.npy')
raw_test = np.load(OUT + '/vanilla_data/vanilla_test.npy')
if raw_train.shape[0] == 0:
    raise SystemExit('no training data yet')
train_np = prepare(raw_train)
test_np = prepare(raw_test)
print('train patches', train_np.shape, 'test patches', test_np.shape, flush=True)
print('train range', train_np.min(), train_np.max(), 'mean', train_np.mean(), flush=True)
data = torch.from_numpy(train_np).unsqueeze(1)
test_data = torch.from_numpy(test_np).unsqueeze(1)
base = 12
steps = 2500
batch = 32
H = 32
model = TinyUNetV2(base)
print('params', sum(p.numel() for p in model.parameters()), 'steps', steps, 'batch', batch, flush=True)
opt = torch.optim.Adam(model.parameters(), lr=1.5e-3)
sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=steps, eta_min=1e-4)
ema = {k: v.detach().clone() for k, v in model.state_dict().items()}
ema_decay = 0.995

def tplanes(t, b, n):
    def mk(m):
        tv = t.view(-1, 1, 1, 1).expand(-1, 1, m, m)
        return torch.cat([tv, tv * tv, tv * tv * tv], 1)
    return mk(H), mk(H // 2), mk(H // 4)

def sample(m, nsteps=32, seed=7, count=2):
    m.eval()
    with torch.no_grad():
        g = torch.Generator().manual_seed(seed)
        x = torch.randn(count, 1, H, H, generator=g)
        for i in range(nsteps):
            t = torch.full((count,), i / nsteps)
            t0, t1, t2 = tplanes(t, count, H)
            x = x + (1.0 / nsteps) * m(x, t0, t1, t2)
    return x.squeeze(1).numpy()

def val_loss():
    m = TinyUNetV2(base)
    m.load_state_dict(ema)
    m.eval()
    tot = 0.0
    n = 0
    with torch.no_grad():
        for i in range(0, test_data.shape[0], 32):
            x0 = test_data[i:i + 32]
            b = x0.shape[0]
            t = torch.rand(b) * 0.998 + 0.001
            eps = torch.randn_like(x0)
            tv = t.view(-1, 1, 1, 1)
            xt = (1 - tv) * eps + tv * x0
            t0, t1, t2 = tplanes(t, b, H)
            pred = m(xt, t0, t1, t2)
            tot += torch.mean((pred - (x0 - eps)) ** 2).item() * b
            n += b
    return tot / n

log = open(OUT + '/train_vanilla.log', 'a')
tstart = time.time()
loss_acc = 0.0
for step in range(1, steps + 1):
    idx = torch.randint(0, data.shape[0], (batch,))
    x0 = data[idx]
    if torch.rand(1).item() < 0.5: x0 = torch.flip(x0, dims=[3])
    if torch.rand(1).item() < 0.5: x0 = torch.flip(x0, dims=[2])
    if torch.rand(1).item() < 0.5: x0 = torch.rot90(x0, 1, dims=[2, 3])
    t = torch.rand(batch) * 0.998 + 0.001
    eps = torch.randn_like(x0)
    tv = t.view(-1, 1, 1, 1)
    xt = (1 - tv) * eps + tv * x0
    t0, t1, t2 = tplanes(t, batch, H)
    pred = model(xt, t0, t1, t2)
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
    if step % 500 == 0 or step == steps:
        torch.save({'model': model.state_dict(), 'ema': ema, 'base': base}, OUT + '/vanilla_ckpt_%d.pt' % step)
        m = TinyUNetV2(base); m.load_state_dict(ema)
        np.save(OUT + '/vanilla_sample_%d.npy' % step, sample(m))
        v = val_loss()
        msg = 'saved step %d val_loss %.5f' % (step, v)
        print(msg, flush=True); log.write(msg + '\n'); log.flush()
print('DONE', time.time() - tstart, flush=True)
