"""Pin the portable calibration to its encoder. Build from the bundled data with NumPy."""
import hashlib
from pathlib import Path
import sys
import numpy as np

ROOT=Path(__file__).resolve().parent.parent
ASSETS=ROOT.parent.parent/'app/src/main/assets/taosheng-tiny'
EXPECTED={
    'taosheng-scene.onnx':'258d37ee3e371110a624babffc1daceaba40a8f79dc923b18eac52331e42dea1',
    'heads.npz':'e17ac3d41dc549cca62da52438ed72528cd59d5cebbabb74985910b3e035a463'
}

def validate():
    for name,digest in EXPECTED.items():
        if hashlib.sha256((ASSETS/name if name.endswith('.onnx') else ROOT/name).read_bytes()).hexdigest()!=digest:
            raise ValueError('Checksum mismatch for '+name)

def parameters(path):
    validate()
    with np.load(ROOT/'heads.npz',allow_pickle=False) as w:
        d={name:w[name] for name in w.files}
    if any(not np.isfinite(v).all() for v in d.values()):
        raise ValueError('Invalid coefficient')
    bank=d.pop('filterbank')
    if bank.shape!=(65536,) or int(d.pop('fx_mode'))!=1:
        raise ValueError('Unexpected model variant')
    ids=np.flatnonzero(bank)
    d['mel_weights']=bank[ids]
    with path.open('x',encoding='ascii') as f:
        f.write('#pragma once\nnamespace weights {\n')
        f.write('constexpr char sha[]="'+EXPECTED['taosheng-scene.onnx']+'";\n')
        f.write('constexpr unsigned short mel_bins[]={'+','.join(map(str,ids))+'};\n')
        for k,v in sorted(d.items()):
            if not k.isidentifier() or not k.isascii():
                raise ValueError('Invalid tensor name')
            if k=='temporal_q':
                if v.dtype!=np.int8 or v.ndim!=2 or v.shape[1]!=319:
                    raise ValueError('Invalid source projection')
                f.write('alignas(16) constexpr signed char temporal_q[]={\n')
                for row in v:
                    f.write(','.join(map(str,row))+',\n')
                f.write('};\n')
                continue
            f.write('alignas(16) constexpr float '+k+'[]={\n')
            # Contiguous output lanes for the frame and context projections.
            if k in ('voice_w','voice_conv','quiet_w','quiet_conv'):
                v=v.T
            flat=np.asarray(v,dtype=np.float32).ravel()
            for start in range(0,len(flat),12):
                f.write(','.join(float(x).hex()+'f' for x in flat[start:start+12])+',\n')
            f.write('};\n')
        f.write('}\n')
if __name__=='__main__':
    parameters(Path(sys.argv[1]))
