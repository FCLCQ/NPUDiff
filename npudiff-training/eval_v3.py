import sys, torch, numpy as np
sys.path.insert(0,'/root/Documents/deepseek-harness/default-workspace/npudiff-training')
from model_v3 import TinyUNetV3
from dataset64 import load_split
OUT='/root/Documents/deepseek-harness/default-workspace/npudiff-training'
ckpt=sys.argv[1] if len(sys.argv)>1 else OUT+'/v3_ckpt_3200.pt'
which=sys.argv[2] if len(sys.argv)>2 else 'model'
ck=torch.load(ckpt,map_location='cpu')
te_h,te_c=load_split(OUT+'/vanilla_data/vanilla64_test')
td=torch.from_numpy(te_h).unsqueeze(1); tc=torch.from_numpy(te_c)
def tplanes(t):
    def mk(n):
        tv=t.view(-1,1,1,1).expand(-1,1,n,n); return torch.cat([tv,tv*tv,tv*tv*tv],1)
    return mk(64),mk(32),mk(16),mk(8)
def sample(m,nsteps=32,seed=7,count=6):
    m.eval()
    with torch.no_grad():
        g=torch.Generator().manual_seed(seed); x=torch.randn(count,1,64,64,generator=g); cc=tc[:count]
        for i in range(nsteps):
            t=torch.full((count,),i/nsteps); x=x+(1.0/nsteps)*m(x,cc,*tplanes(t))
    return x.squeeze(1).numpy()
def val_loss(m):
    m.eval(); tot=0; n=0
    with torch.no_grad():
        for i in range(0,td.shape[0],16):
            x0=td[i:i+16]; c=tc[i:i+16]; b=x0.shape[0]
            t=torch.rand(b)*0.998+0.001; eps=torch.randn_like(x0); tv=t.view(-1,1,1,1)
            xt=(1-tv)*eps+tv*x0
            pred=m(xt,c,*tplanes(t)); tot+=torch.mean((pred-(x0-eps))**2).item()*b; n+=b
    return tot/n
for w in [which]:
    m=TinyUNetV3(16,10); m.load_state_dict(ck[w])
    a=sample(m); np.save(OUT+f'/v3_final6_{w}.npy',a)
    print(w,'val',round(val_loss(m),4),'sample std',round(float(a.std()),3),'mean',round(float(a.mean()),3))
