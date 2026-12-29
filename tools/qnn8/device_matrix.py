"""指定一台已授权 ADB 设备。只操作独立验证包，报告不保存原文、序列号或录音。"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import secrets
import subprocess
import tarfile

from score import distance, norm, stats

PKG = 'app.resound.validation'
TEST = 'app.resound.transcribe.DeviceMatrixTest'


def driver_signals(lines):
    """仅统计本轮转写服务的日志特征，保留设备请求与驱动成功之间的区别。"""
    return dict(
        htpStub=sorted(set(re.findall(r'QnnHtp(V\d+)Stub', lines))),
        htpSkelOpened=sorted(set(re.findall(
            r'(?:successfully opened|Successfully opened|Successfully loaded)[^\n]*?QnnHtp(V\d+)Skel', lines))),
        sharedLoads=lines.count('loaded contexts=1 graphs=133,500'),
        htp133=len(re.findall(r'HTP frames=\d+ graph=133\b', lines)),
        htp500=len(re.findall(r'HTP frames=\d+ graph=500\b', lines)),
        hiAI128=lines.count('HiAI requested=NPU graph=128 '),
        hiAI404=lines.count('HiAI requested=NPU graph=404 '),
    )


def warm(prev, row):
    return (row['pid'] == prev['pid'] and row['loads'] == prev['loads'] and
            row['backend'] == prev['backend'] and row['backend'] != 'mixed-or-resumed' and
            not row['resumed'] and not row['retries'] and
            (row['backend'] != 'HiAI' or (bool(row['short']) == bool(prev['short']) and
                                          row['chunks'] == prev['chunks'] == 1)))


def paired_warm(old, new):
    # 只比较两边都没有重新加载、切换后端、断点恢复或重试的同一批输入。
    groups = {}
    for i in range(1, len(new)):
        if not warm(old[i-1], old[i]) or not warm(new[i-1], new[i]):
            continue
        a, b = old[i], new[i]
        kind = 'short' if b['short'] == b['chunks'] else 'mixed' if b['short'] else 'other'
        key = f"{a['backend']}->{b['backend']}/{kind}"
        groups.setdefault(key, []).append((a, b))

    def summary(rows):
        return dict(e2eMs=stats([r['us']/1000 for r in rows]), inferMs=stats([r['inferMs'] for r in rows]),
                    totalMs=round(sum(r['us'] for r in rows)/1000, 3))

    result = {}
    for key, pairs in groups.items():
        a, b = zip(*pairs)
        result[key] = dict(count=len(pairs), base=summary(a), auto=summary(b))
    return result


def run(args):
    def adb(*cmd, data=None):
        proc = subprocess.run(['adb', '-s', args.serial, *cmd], input=data,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=900)
        if proc.returncode:
            raise RuntimeError(proc.stderr.decode(errors='replace')[-500:] or 'ADB 执行失败')
        return proc.stdout.decode(errors='replace').strip()

    if adb('get-state') != 'device':
        raise RuntimeError('设备未授权')
    emulator = any(adb('shell', 'getprop', k) == '1' for k in ('ro.kernel.qemu', 'ro.boot.qemu'))
    if args.power:
        if not args.cases or emulator:
            raise ValueError('电量对照需要真实手机和标注录音')
        if re.search(r'powered: true', adb('shell', 'dumpsys', 'battery')):
            raise ValueError('请拔掉手机充电线，使用无线调试')
    if args.apks:
        # 禁止误用日常采样包或正式包。
        for name, package in [('TaoSheng-Validation.apk', PKG), ('TaoSheng-Validation-test.apk', PKG + '.test')]:
            apk = args.apks / name
            badging = subprocess.check_output([args.aapt, 'dump', 'badging', apk], encoding='utf8')
            if not badging.startswith(f"package: name='{package}' "):
                raise ValueError('验证包包名不符')
            result = adb('install', '-r', '-t', '--no-incremental', str(apk))
            if 'Success' not in result:
                raise RuntimeError(result[-300:])
    tag = secrets.token_hex(8) if args.cases else 'sample'
    folder = 'files/matrix-' + tag
    refs, samples = {}, {}
    fingerprint = hashlib.sha256()
    created = False

    def private(*cmd, data=None):
        return adb('exec-out' if data is None else 'exec-in', 'run-as', PKG, *cmd, data=data)

    def measure(mode):
        adb('shell', 'am', 'force-stop', PKG)
        since = adb('shell', 'date', '+%s.%N')
        log = adb('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', TEST,
                  '-e', 'mode', mode, '-e', 'run', tag, '-e', 'power', str(args.power).lower(),
                  PKG + '.test/androidx.test.runner.AndroidJUnitRunner')
        if 'OK (1 test)' not in log:
            raise RuntimeError('设备检查失败\n' + log[-1400:])
        lines = private('cat', f'{folder}-{mode}.jsonl').splitlines()
        meta, *rows = map(json.loads, lines)
        if meta['mode'] != mode or len(rows) != (len(refs) or 3):
            raise ValueError('报告不完整')
        meta['emulatorFlag'] = emulator
        pids = sorted({r['pid'] for r in rows})
        if not all(type(pid) is int and pid > 0 for pid in pids):
            raise ValueError('报告中的进程号无效')
        signals = {}
        if re.fullmatch(r'\d+\.\d+', since):
            for pid in pids:
                try:
                    driver = adb('shell', 'logcat', '-d', '-b', 'main', '-T', since, '--pid=' + str(pid))
                    signals[pid] = driver_signals(driver) if driver else None
                except RuntimeError:
                    signals[pid] = None
        footprint = private('du', '-sk', 'no_backup/asr-models').split()
        meta['installedModelsKiB'] = int(footprint[0]) if footprint and footprint[0].isdigit() else None
        if refs and [(r['id'], r['samples']) for r in rows] != list(samples.items()):
            raise ValueError('输入顺序或长度不符')
        errs = 0
        for row in rows:
            text = norm(row.pop('text'))
            if refs:
                row['errors'] = distance(refs[row['id']], text)
                errs += row['errors']
        ready = [r for prev, r in zip(rows, rows[1:]) if warm(prev, r)]
        result = dict(device=meta, backends=sorted({r['backend'] for r in rows}), coldMs=rows[0]['us']/1000,
                      warmCount=len(ready), driverSignals=signals, shortRetries=sum(r['retries'] for r in rows),
                      serviceCount=len(pids), rows=rows)
        if args.power:
            readings = [meta['start']] + [r['power'] for r in rows]
            valid = all(r['plugged'] == 0 and not r['charging'] and r['uah'] > 0 for r in readings)
            valid &= all(a['uah'] >= b['uah'] for a,b in zip(readings, readings[1:]))
            delta = readings[0]['uah'] - readings[-1]['uah']
            result.update(batchUah=delta if valid and delta > 0 else None,
                          elapsedMs=readings[-1]['ms'] - readings[0]['ms'])
        if ready:
            result.update(warmMs=stats([r['us']/1000 for r in ready]),
                          realtime=round(sum(r['samples'] for r in ready)*62.5/sum(r['us'] for r in ready), 2))
        if refs:
            total = sum(map(len, refs.values()))
            result.update(errors=errs, chars=total, cer=round(errs/total, 6))
        print(mode, result['backends'], 'cold ms', result['coldMs'], 'warm p50/p95', result.get('warmMs'),
              'CER', result.get('cer'), flush=True)
        return result

    try:
        if args.cases:
            buf = io.BytesIO()
            with tarfile.open(fileobj=buf, mode='w', format=tarfile.USTAR_FORMAT) as tar:
                for p in sorted(args.cases.glob('*.pcm')):
                    ref = p.with_suffix('.ref')
                    if not re.fullmatch(r'[a-zA-Z0-9_-]{1,60}\.pcm', p.name) or p.is_symlink() or ref.is_symlink():
                        raise ValueError('样本名或路径无效')
                    size = p.stat().st_size
                    if not p.is_file() or not ref.is_file() or not 800 <= size <= 32000*300 or size % 2:
                        raise ValueError('需要 16 kHz PCM16 和同名 .ref')
                    if buf.tell() + size > 128*1024*1024:
                        raise ValueError('请将样本按 128 MiB 分批')
                    refs[p.name] = norm(ref.read_text(encoding='utf8'))
                    samples[p.name] = size // 2
                    fingerprint.update(hashlib.sha256(p.read_bytes()).digest())
                    tar.add(p, arcname=p.name, recursive=False)
            if len(refs) < 2 or not any(refs.values()):
                raise ValueError('至少需要两段带标注的样本')
            private('mkdir', folder)
            created = True
            private('tar', 'xf', '-', '-C', folder, data=buf.getvalue())
        base, auto = measure('base'), measure('auto')
        old, new = base['rows'], auto['rows']
        if [(r['id'], r['samples'], r['chunks']) for r in old] != [(r['id'], r['samples'], r['chunks']) for r in new]:
            raise ValueError('两次分块或输入不同')
        changed = sum(a['digest'] != b['digest'] for a, b in zip(old, new))
        report = dict(corpus=fingerprint.hexdigest() if refs else 'builtin', base=base, auto=auto, changed=changed,
                      pairedWarm=paired_warm(old, new))
        if args.power:
            runs = [base, auto, measure('auto'), measure('base')]
            for attempt, first in zip(runs[2:], [auto, base]):
                if [(r['id'], r['samples'], r['digest'], r['backend']) for r in attempt['rows']] != [
                    (r['id'], r['samples'], r['digest'], r['backend']) for r in first['rows']]:
                    raise ValueError('同组复测输入、选路或结果不同，不能比较耗电')
            report['abba'] = runs
            print('整机电量计差值 μAh，空值不可比较', [r['batchUah'] for r in runs])
        with args.out.open('x', encoding='utf8') as out:
            json.dump(report, out, ensure_ascii=False, indent=2)
        print('文字、时间戳或语言不同的录音数', changed)
    finally:
        if created:
            private('rm', '-rf', folder)
        if args.cases:
            private('rm', '-f', folder + '-base.jsonl', folder + '-auto.jsonl')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--power', action='store_true', help='真机拔电后做 ABBA 四轮整机电量计对照')
    parser.add_argument('--serial', required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--apks', type=Path, help='可选，安装此目录的两个验证包')
    parser.add_argument('--aapt', default='aapt')
    parser.add_argument('--cases', type=Path, help='可选，公开评测集的 PCM16 和同名 .ref')
    options = parser.parse_args()
    if options.out.exists():
        parser.error('输出文件已经存在')
    run(options)
