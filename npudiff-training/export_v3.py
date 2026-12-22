import sys, os, torch
sys.path.insert(0, '/root/Documents/deepseek-harness/default-workspace/npudiff-training')
from model_v3 import TinyUNetV3
import onnx
from collections import Counter

OUT='/root/Documents/deepseek-harness/default-workspace/npudiff-training'
ckpt=sys.argv[1] if len(sys.argv)>1 else OUT+'/v3_ckpt_3200.pt'
which=sys.argv[2] if len(sys.argv)>2 else 'model'
ck=torch.load(ckpt, map_location='cpu')
c = int(ck.get('cond', 10))
m=TinyUNetV3(16,c); m.load_state_dict(ck[which]); m.eval()
x=torch.randn(1,1,64,64); cond=torch.zeros(1,c,64,64); cond[:,2]=1
t0=torch.randn(1,3,64,64); t1=torch.randn(1,3,32,32); t2=torch.randn(1,3,16,16); t3=torch.randn(1,3,8,8)
path=OUT+'/diff_terrain_v3.onnx'
torch.onnx.export(m,(x,cond,t0,t1,t2,t3),path,opset_version=17,input_names=['inp','cond','t0','t1','t2','t3'],output_names=['vel'],do_constant_folding=True,dynamo=False)
mo=onnx.load(path)
print('size',os.path.getsize(path),'ops',Counter(n.op_type for n in mo.graph.node))
for i in mo.graph.input:
    print('IN',i.name,[d.dim_value for d in i.type.tensor_type.shape.dim])
for o in mo.graph.output:
    print('OUT',o.name,[d.dim_value for d in o.type.tensor_type.shape.dim])
