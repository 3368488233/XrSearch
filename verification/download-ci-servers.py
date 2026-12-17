#!/usr/bin/env python3
"""下载 CI 服务端矩阵所需的 Paper / Purpur / Folia 1.20.4 服务端 jar。

GitHub Actions 共享 runner 到 PaperMC/Purpur CDN 的网络偶尔会中断或返回不完整响应，
原 workflow 内联 urllib 一次性 read() 会直接失败。这里对 API JSON 使用指数退避重试，
对 40MB+ 服务端 jar 使用 curl --retry-all-errors 重试并在每轮后校验 zip 结构与最小体积。
"""
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
import zipfile


def get_json(url):
    last = None
    for attempt in range(1, 6):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "XrSearch-CI/1.0"})
            with urllib.request.urlopen(req, timeout=60) as resp:
                return json.loads(resp.read())
        except Exception as exc:  # noqa: BLE001
            last = exc
            print(f"JSON 获取失败（第 {attempt}/5 次）{url}: {exc}", flush=True)
            time.sleep(attempt * 2)
    raise RuntimeError(f"无法获取 {url}: {last}")


def valid_jar(path):
    if not os.path.isfile(path) or os.path.getsize(path) < 1_000_000:
        return False
    try:
        with zipfile.ZipFile(path) as zf:
            return any(n.endswith(".class") or n.startswith("META-INF/") for n in zf.namelist())
    except Exception:  # noqa: BLE001
        return False


def download(url, dest):
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    last = None
    curl = shutil.which("curl")
    for attempt in range(1, 6):
        tmp = dest + ".part"
        if os.path.exists(tmp):
            os.remove(tmp)
        try:
            if curl:
                rc = subprocess.call([
                    curl, "-fL", "--silent", "--show-error",
                    "--retry", "3", "--retry-delay", "2", "--retry-all-errors",
                    "--connect-timeout", "30", "--max-time", "300",
                    "-o", tmp, url,
                ])
                if rc != 0:
                    raise RuntimeError(f"curl 退出码 {rc}")
            else:
                req = urllib.request.Request(url, headers={"User-Agent": "XrSearch-CI/1.0"})
                with urllib.request.urlopen(req, timeout=180) as resp, open(tmp, "wb") as out:
                    shutil.copyfileobj(resp, out, length=1024 * 1024)
            if not valid_jar(tmp):
                raise RuntimeError("下载结果不是完整 jar（体积或 zip 结构校验失败）")
            os.replace(tmp, dest)
            print(f"已下载并校验 {dest} ({os.path.getsize(dest)} bytes)", flush=True)
            return
        except Exception as exc:  # noqa: BLE001
            last = exc
            if os.path.exists(tmp):
                os.remove(tmp)
            print(f"下载失败（第 {attempt}/5 次）{url}: {exc}", flush=True)
            time.sleep(attempt * 3)
    raise RuntimeError(f"无法下载 {dest}: {last}")


def main():
    root = sys.argv[1] if len(sys.argv) > 1 else "ci-servers"
    paper = get_json("https://fill.papermc.io/v3/projects/paper/versions/1.20.4")
    build = paper["builds"][-1]
    info = get_json("https://fill.papermc.io/v3/projects/paper/versions/1.20.4/builds/%s" % build)
    download(info["downloads"]["server:default"]["url"], os.path.join(root, "paper", "paper.jar"))
    folia = get_json("https://fill.papermc.io/v3/projects/folia/versions/1.20.4")
    fbuild = folia["builds"][-1]
    finfo = get_json("https://fill.papermc.io/v3/projects/folia/versions/1.20.4/builds/%s" % fbuild)
    download(finfo["downloads"]["server:default"]["url"], os.path.join(root, "folia", "folia.jar"))
    download("https://api.purpurmc.org/v2/purpur/1.20.4/latest/download", os.path.join(root, "purpur", "purpur.jar"))


if __name__ == "__main__":
    main()
