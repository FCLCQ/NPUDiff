import torch, torch.nn as nn, torch.nn.functional as F

class Block(nn.Module):
    def __init__(self, ci, co, stride=1):
        super().__init__()
        self.c = nn.Conv2d(ci, co, 3, stride, 1)
        self.a = nn.ReLU(True)
    def forward(self, x):
        return self.a(self.c(x))

class TinyUNetV3(nn.Module):
    """64x64 flow-matching UNet with time and biome-category planes.
    Inputs: x [B,1,64,64], cond [B,C,64,64], t0 [B,3,64,64], t1 [B,3,32,32],
    t2 [B,3,16,16], t3 [B,3,8,8]. Only Conv/ReLU/nearest Resize/Concat."""
    def __init__(self, base=16, cond_channels=10):
        super().__init__()
        b = base; c = cond_channels
        self.b0 = Block(1 + 3 + c, b)
        self.down1 = Block(b + 3 + c, b * 2, 2)
        self.d1 = Block(b * 2 + 3 + c, b * 2)
        self.down2 = Block(b * 2 + 3 + c, b * 2, 2)
        self.d2 = Block(b * 2 + 3 + c, b * 2)
        self.down3 = Block(b * 2 + 3 + c, b * 2, 2)
        self.d3 = Block(b * 2 + 3 + c, b * 2)
        self.mid = Block(b * 2 + 3 + c, b * 2)
        self.u1 = Block(b * 2 + b * 2 + 3 + c, b * 2)
        self.u2 = Block(b * 2 + b * 2 + 3 + c, b * 2)
        self.u3 = Block(b * 2 + b + 3 + c, b)
        self.out = nn.Conv2d(b, 1, 3, 1, 1)

    def forward(self, x, cond, t0, t1, t2, t3):
        c0 = cond
        c1 = F.interpolate(cond, scale_factor=0.5, mode='nearest')
        c2 = F.interpolate(c1, scale_factor=0.5, mode='nearest')
        c3 = F.interpolate(c2, scale_factor=0.5, mode='nearest')
        h0 = self.b0(torch.cat([x, c0, t0], 1))
        h1 = self.down1(torch.cat([h0, c0, t0], 1))
        h1 = self.d1(torch.cat([h1, c1, t1], 1))
        h2 = self.down2(torch.cat([h1, c1, t1], 1))
        h2 = self.d2(torch.cat([h2, c2, t2], 1))
        h3 = self.down3(torch.cat([h2, c2, t2], 1))
        h3 = self.d3(torch.cat([h3, c3, t3], 1))
        m = self.mid(torch.cat([h3, c3, t3], 1))
        u1 = F.interpolate(m, scale_factor=2, mode='nearest')
        u1 = self.u1(torch.cat([u1, h2, c2, t2], 1))
        u2 = F.interpolate(u1, scale_factor=2, mode='nearest')
        u2 = self.u2(torch.cat([u2, h1, c1, t1], 1))
        u3 = F.interpolate(u2, scale_factor=2, mode='nearest')
        u3 = self.u3(torch.cat([u3, h0, c0, t0], 1))
        return self.out(u3)
