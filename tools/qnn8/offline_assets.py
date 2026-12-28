"""Prepare pinned offline assets. Only --fetch may download missing or invalid cached inputs."""
from pathlib import Path
import hashlib, shutil, sys, tarfile, zipfile

BUNDLE = 'dc518d7f607de51a540ca823e447064696a58a40f59844f58a13e71076301081'
SPEAKER = '220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079'
SPEAKER_ARCHIVE = '24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488'
CPU = 'c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51'
TOKENS = 'f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc'

def verify(path, expected):
    digest = hashlib.sha256()
    with path.open('rb') as src:
        for block in iter(lambda: src.read(262144), b''):
            digest.update(block)
    if digest.hexdigest() != expected:
        raise ValueError(f'Unexpected SHA-256 for {path.name}')

def unpack(src, out, files):
    with tarfile.open(fileobj=src, mode='r|bz2') as tar:
        for entry in tar:
            name = Path(entry.name).name
            if entry.isfile() and name in files:
                with (out/name).open('xb') as dst:
                    shutil.copyfileobj(tar.extractfile(entry), dst)
    for name, expected in files.items():
        verify(out/name, expected)

def prepare(bundle, speaker, dest):
    verify(bundle, BUNDLE)
    verify(speaker, SPEAKER if speaker.suffix == '.onnx' else SPEAKER_ARCHIVE)
    out = dest/'offline-asr'
    out.mkdir(parents=True, exist_ok=False)
    with zipfile.ZipFile(bundle) as z:
        with z.open('cpu.tar.bz2') as src:
            unpack(src, out, {'model.int8.onnx': CPU, 'tokens.txt': TOKENS})
        for name in ('pool.tsw', 'kirin/sensevoice.q8', 'MODEL_LICENSE.md', 'offline.json'):
            with z.open(name) as src, (out/Path(name).name).open('xb') as dst:
                shutil.copyfileobj(src, dst)
    if speaker.suffix == '.onnx':
        shutil.copyfile(speaker, out/'model.onnx')
        verify(out/'model.onnx', SPEAKER)
    else:
        with speaker.open('rb') as src:
            unpack(src, out, {'model.onnx': SPEAKER})

def cached(folder, remote, name, size, sha, offline):
    import tempfile
    import urllib.request
    target = folder/name
    if target.exists():
        try:
            verify(target, sha)
            return target
        except ValueError:
            if offline:
                raise
    if offline:
        raise FileNotFoundError(target)
    folder.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=folder) as tmp:
        part = Path(tmp)/name
        with urllib.request.urlopen(remote + name, timeout=90) as response, part.open('xb') as out:
            while block := response.read(262144):
                if out.tell() + len(block) > size:
                    raise ValueError('Unexpected asset size')
                out.write(block)
        verify(part, sha)
        part.replace(target)
    return target

if __name__ == '__main__':
    if sys.argv[1] in ('--fetch', '--cached'):
        root = Path(sys.argv[2])
        offline = sys.argv[1] == '--cached'
        base = 'https://modelscope.cn/models/OpenRecode/'
        package = cached(root, base + 'TaoSheng-SenseVoice-Edge/resolve/7ec2f6c5d48a043f9b5c2272bd28e12ff2d6b93c/',
                         'TaoSheng-SenseVoiceSmall-INT8-CPU-QNN6-Kirin-v1.0.0.zip', 201938483, BUNDLE, offline)
        speakers = cached(root, base + 'TaoSheng-models/resolve/8c9fb74a04920e12bf1d43f49649a841469ad5ef/',
                          'sherpa-onnx-pyannote-segmentation-3-0.tar.bz2', 6958444, SPEAKER_ARCHIVE, offline)
        prepare(package, speakers, Path(sys.argv[3]))
    else:
        prepare(*map(Path, sys.argv[1:]))
