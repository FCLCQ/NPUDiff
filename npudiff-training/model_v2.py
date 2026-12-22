import torch, torch.nn as nn, torch.nn.functional as F

class Block(nn.Module):
    def __init__(self, ci, co, stride=1):
        super().__init__()
        self.c = nn.Conv2d(ci, co, 3, stride, 1)
        self.a = nn.ReLU(True)
    def forward(self, x):
        return self.a(self.c(x))

class TinyUNetV2(nn.Module):
    """Flow-matching UNet with time features concatenated at every resolution.
    Inputs: x [B,1,H,W], t0 [B,3,H,W], t1 [B,3,H/2,W/2], t2 [B,3,H/4,W/4].
    Only Conv / ReLU / nearest Resize / Concat ops -> HTP-friendly."""
    def __init__(self, base=16):
        super().__init__()
        b = base
        self.b0 = Block(1 + 3, b)
        self.down1 = Block(b + 3, b * 2, 2)
        self.d1 = Block(b * 2 + 3, b * 2)
        self.down2 = Block(b * 2 + 3, b * 2, 2)
        self.d2 = Block(b * 2 + 3, b * 2)
        self.mid = Block(b * 2 + 3, b * 2)
        self.u1 = Block(b * 2 + b * 2 + 3, b * 2)
        self.u2 = Block(b * 2 + b + 3, b)
        self.out = nn.Conv2d(b, 1, 3, 1, 1)
    def forward(self, x, t0, t1, t2):
        h0 = self.b0(torch.cat([x, t0], 1))
        h1 = self.down1(torch.cat([h0, t0], 1))
        h1 = self.d1(torch.cat([h1, t1], 1))
        h2 = self.down2(torch.cat([h1, t1], 1))
        h2 = self.d2(torch.cat([h2, t2], 1))
        m = self.mid(torch.cat([h2, t2], 1))
        u1 = F.interpolate(m, scale_factor=2, mode='nearest')
        u1 = self.u1(torch.cat([u1, h1, t1], 1))
        u2 = F.interpolate(u1, scale_factor=2, mode='nearest')
        u2 = self.u2(torch.cat([u2, h0, t0], 1))
        return self.out(u2)
