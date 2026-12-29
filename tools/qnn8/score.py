"""Compare paired QnnShortDeviceTest runs. Check matching input lengths before comparing character errors and latency."""
import argparse
import math
import statistics
import unicodedata
from pathlib import Path


def norm(s):
    return ''.join(c for c in unicodedata.normalize('NFKC',s).lower() if c.isalnum())


def distance(a,b):
    row = list(range(len(b)+1))
    for i,ca in enumerate(a,1):
        nxt = [i]
        for j,cb in enumerate(b,1):
            nxt.append(min(nxt[-1]+1, row[j]+1, row[j-1]+(ca!=cb)))
        row = nxt
    return row[-1]


def read(path):
    result = {}
    for line in path.read_text().splitlines():
        key, samples, pid, short, loads, load, infer, us, cpu, text = line.split('\t')
        result[key] = (int(samples),int(short),int(loads),int(load),int(infer),int(us)/1000,int(cpu),norm(text))
    return result


def stats(values):
    return [round(statistics.median(values),2),round(sorted(values)[math.ceil(.95*len(values))-1],2)]


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    for name in ('labels','baseline','auto'):
        parser.add_argument(name,type=Path)
    args = parser.parse_args()
    refs = {r[0]:norm(r[2]) for r in (x.split('\t') for x in args.labels.read_text().splitlines())}
    base,auto = read(args.baseline),read(args.auto)
    assert list(base) == list(auto) and all(base[k][0] == auto[k][0] and not base[k][1] for k in auto)
    for route in (1,0):
        keys = [k for k in auto if auto[k][1] == route]
        if not keys:
            continue
        n = sum(len(refs[k]) for k in keys)
        print('short',route,'clips',len(keys),'chars',n,'different',sum(base[k][-1]!=auto[k][-1] for k in keys))
        for run in [base,auto]:
            errors = sum(distance(refs[k],run[k][-1]) for k in keys)
            print('edits',errors,'CER %',round(100*errors/n,3))
            warm = []
            prev = None
            for k in auto:
                if prev and k in keys and all(x[prev][2] == x[k][2] for x in (base,auto)):
                    warm.append(k)
                prev = k
            if warm:
                print('warm',len(warm),'infer, E2E ms (median,p95)',*[stats([run[k][i] for k in warm]) for i in [4,5]])
    for run in [base,auto]:
        print('loads',max(r[2] for r in run.values()),'total ms',round(sum(r[5] for r in run.values()),1),
              'cpu ms',list(run.values())[-1][6])
