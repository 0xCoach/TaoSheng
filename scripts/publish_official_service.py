"""
官方服务发现文件：正式版 App 从这里读官方服务地址与开关，换域名、换服务器只需重新发布这个文件，不用发新版。

  ~/.venvs/modelscope/bin/python scripts/publish_official_service.py --api https://api.taosheng.app [--off asr] [--min-version-code N] [--dry-run]

用说明卡同一把私钥（~/.config/taosheng/cards-signing.key）签名 → 自验签（与 App 内置公钥比对）→ 写到 official-service/。
不加 --dry-run 时上传魔搭仓库根目录；官网备用源：把 official-service/ 里两个文件放到官网根目录（www.taosheng.app/official-service.json）。
换服务器的顺序：新服务器跑起来并迁好数据 → 用新地址发布本文件 → 旧服务器保留到老用户都切过去（App 约 6 小时或下次打开时刷新）。
"""
import argparse, json, sys
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "official-service"
KEY = Path.home() / ".config/taosheng/cards-signing.key"
REPO_MS = "OpenRecode/TaoSheng-releases"
TOKEN_FILE = Path.home() / ".config/taosheng/modelscope.token"
FEATURES = ("digest", "ask", "asr", "purchase")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--api", required=True, help="接口根地址，必须 https，无路径参数")
    ap.add_argument("--off", action="append", default=[], choices=FEATURES, help="关闭某项官方功能（可重复）")
    ap.add_argument("--min-version-code", type=int, default=0, help="低于此版本号的 App 不用官方服务")
    ap.add_argument("--dry-run", action="store_true", help="只生成并签名，不上传")
    a = ap.parse_args()
    u = urlsplit(a.api)
    if u.scheme != "https" or not u.hostname or u.username or u.password or u.query or u.fragment:
        raise ValueError("--api 必须是 https 接口根地址")
    body = {"kind": "official-service", "issuedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "api": a.api.rstrip("/"), "minVersionCode": a.min_version_code,
            "switches": {f: f not in a.off for f in FEATURES}, "notices": []}
    data = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode()
    key = serialization.load_pem_private_key(KEY.read_bytes(), password=None)
    sig = key.sign(data, ec.ECDSA(hashes.SHA256()))
    key.public_key().verify(sig, data, ec.ECDSA(hashes.SHA256()))
    pub = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo).hex()
    if pub != (ROOT / "app/src/main/assets/device-cards-public-key.hex").read_text().strip():
        raise ValueError("私钥和 App 内置公钥不匹配，停止")
    OUT.mkdir(exist_ok=True)
    (OUT / "official-service.json").write_bytes(data)
    (OUT / "official-service.json.sig").write_bytes(sig)
    print(f"已生成并签名：{body['api']}，开关 {body['switches']}，最低版本 {a.min_version_code} → {OUT}")
    if a.dry_run:
        return
    from modelscope.hub.api import HubApi
    api = HubApi()
    api.login(TOKEN_FILE.read_text().strip())
    for name in ("official-service.json.sig", "official-service.json"):
        api.upload_file(path_or_fileobj=str(OUT / name), path_in_repo=name, repo_id=REPO_MS, commit_message=f"官方服务发现文件：{body['api']}")
    print("已上传魔搭。官网备用源：把 official-service/ 两个文件放到官网根目录并部署。")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        sys.exit(f"发布停止：{e}")
