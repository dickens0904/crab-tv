#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""蟹老板TV 发布包签名（签名轮换）

2026-12-09 起从 debug 签名切到正式 release 签名，用 apksigner --lineage 做轮换，
Android 9+ 可以直接覆盖安装已装的老包，不需要卸载。

密钥与 lineage 不在仓库里（私有仓库 crab-tv-keys），默认从 ../keys 读，可用
环境变量 CRAB_KEYS_DIR 覆盖。

用法:
  python scripts/sign_rotate.py                # 签 mobile + leanback 两个 flavor 的 4 个包
  python scripts/sign_rotate.py --check        # 只校验已有产物
"""
import argparse
import glob
import os
import subprocess
import sys
import shutil

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KEYS = os.environ.get("CRAB_KEYS_DIR") or os.path.join(os.path.dirname(ROOT), "keys")
DEBUG_KS = os.path.expanduser("~/.android/debug.keystore")
OUT_DIR = os.path.join(ROOT, "dist")

APK_DIRS = [
    "app/build/outputs/apk/mobile/release/mobile-*.apk",
    "app/build/outputs/apk/leanback/release/leanback-*.apk",
]


def find_tool(name):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "D:/AndroidSdk"
    for build_tools in sorted(glob.glob(os.path.join(sdk, "build-tools", "*")), reverse=True):
        p = os.path.join(build_tools, name + (".bat" if os.name == "nt" else ""))
        if os.path.isfile(p):
            return p
    sys.exit("找不到 apksigner，检查 ANDROID_HOME")


def load_password():
    path = os.path.join(KEYS, "keystore.properties")
    if not os.path.isfile(path):
        sys.exit("缺少 %s（从私有仓库 crab-tv-keys 拉取）" % path)
    for line in open(path, encoding="utf-8"):
        if line.startswith("storePassword="):
            return line.strip().split("=", 1)[1]
    sys.exit("keystore.properties 里没有 storePassword")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()

    signer = find_tool("apksigner")
    ks = os.path.join(KEYS, "crab-release.jks")
    lineage = os.path.join(KEYS, "lineage.bin")
    for p in (ks, lineage, DEBUG_KS):
        if not os.path.isfile(p):
            sys.exit("缺少 " + p)

    targets = []
    for pattern in APK_DIRS:
        targets += sorted(glob.glob(os.path.join(ROOT, pattern)))
    if not targets:
        sys.exit("没有找到待签名的 APK，先构建")

    if not args.check:
        os.makedirs(OUT_DIR, exist_ok=True)
        pw = load_password()

    for apk in targets:
        name = os.path.basename(apk)
        if args.check:
            out = os.path.join(OUT_DIR, name)
            if os.path.isfile(out):
                subprocess.run([signer, "verify", "--print-certs", out])
            continue
        out = os.path.join(OUT_DIR, name)
        # 旧签名者(debug) + 新签名者(release) + lineage；v1 必须关，否则报
        # "oldest signer in the SigningCertificateLineage is missing"
        cmd = [signer, "sign",
               "--ks", DEBUG_KS, "--ks-pass", "pass:android", "--ks-key-alias", "androiddebugkey",
               "--next-signer",
               "--ks", ks, "--ks-pass", "pass:" + pw, "--ks-key-alias", "crab",
               "--lineage", lineage,
               "--v1-signing-enabled", "false",
               "--out", out, apk]
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode != 0:
            print("FAIL", name, r.stderr[:200])
            sys.exit(1)
        print("signed", name, os.path.getsize(out))

    if not args.check:
        print("产物在", OUT_DIR)


if __name__ == "__main__":
    main()
