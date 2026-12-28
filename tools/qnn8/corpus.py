"""Select isolated, human-labelled AliMeeting far-field utterances. No ASR-derived labels."""
import argparse
import collections
import random
import re
import subprocess
import wave
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument('--holdout', action='store_true', help='select other clips from the same meetings')
parser.add_argument('far', type=Path)
parser.add_argument('out', type=Path)
args = parser.parse_args()
args.out.mkdir(exist_ok=True, parents=True)
groups = collections.defaultdict(list)
for path in sorted((args.far/'textgrid_dir').glob('*.TextGrid')):
    wav = next((args.far/'audio_dir').glob(path.stem + '_*.wav'))
    data = path.read_bytes()
    s = data.decode('utf-16' if data[:2] in (b'\xff\xfe', b'\xfe\xff') else 'utf-8-sig')
    cues = sorted((float(a), float(b), t.strip()) for a,b,t in re.findall(
        r'xmin\s*=\s*([.\d]+)\s+xmax\s*=\s*([.\d]+)\s+text\s*=\s*"([^"]*)"', s) if t.strip())
    last = -1
    for j, (a,b,t) in enumerate(cues):
        if (a-last >= .15 and (j+1 == len(cues) or cues[j+1][0]-b >= .15)
                and re.fullmatch('[一-龥，。！？、 ]+', t) and a >= .15):
            n = round((b-a+.30)*16000)
            group = next(i for i,end in enumerate([1.5,3,5,7,7.81,8.5,30]) if n < end*16000)
            groups[group].append((wav, round((a-.15)*16000), n, t))
        last = max(last,b)

rng = random.Random(8650)
rows = []
for i, limit in enumerate([16,24,24,24,12,8,8]):
    rng.shuffle(groups[i])
    if args.holdout:
        groups[i] = groups[i][limit:]
        limit = [4, 8, 12, 19, 0, 0, 4][i]
    print(i,len(groups[i]),min(len(groups[i]),limit))
    for wav, start, n, t in groups[i][:limit]:
        with wave.open(str(wav)) as f:
            assert (f.getframerate(),f.getsampwidth(),f.getnchannels()) == (16000,2,8)
            f.setpos(start)
            audio = f.readframes(n)
        mono = bytearray(n*2)
        mono[::2],mono[1::2] = audio[::16],audio[1::16]
        name = f'{i}-{len(rows):03}.ogg'
        if i <= 4 or args.holdout:
            pcm = args.out.parent/'pcm'
            pcm.mkdir(exist_ok=True)
            (pcm/('asr-shared-'+name+'.pcm')).write_bytes(mono)
        subprocess.run(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','-',
                        '-c:a','libopus','-b:a','24k',str(args.out/name)], input=mono,check=True)
        rows.append(f'{name}\t{n}\t{t}\t{wav.stem}\t{start}')
(args.out/'labels.tsv').write_text('\n'.join(rows)+'\n')
