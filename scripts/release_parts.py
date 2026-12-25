#!/usr/bin/env python3
"""Upload a signed APK in independently retryable release assets, or merge them in Actions."""

import argparse
import concurrent.futures
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

API = "https://api.github.com/repos/Cillebokin/ComicLab"
PART_SIZE = 8 * 1024 * 1024
PRINT_LOCK = threading.Lock()


def say(message):
    with PRINT_LOCK:
        print(message, flush=True)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def token():
    value = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if not value:
        env = dict(os.environ, GCM_INTERACTIVE="Never", GIT_TERMINAL_PROMPT="0")
        result = subprocess.run(["git", "credential", "fill"], input="protocol=https\nhost=github.com\n\n", text=True, capture_output=True, env=env, timeout=15)
        if result.returncode:
            raise RuntimeError("GitHub 凭据不可用，请先登录 Git Credential Manager 或设置 GH_TOKEN")
        value = dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line).get("password")
    if not value:
        raise RuntimeError("GitHub 凭据为空")
    return value


class SafeRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        redirected = super().redirect_request(req, fp, code, msg, headers, newurl)
        old, new = urllib.parse.urlsplit(req.full_url), urllib.parse.urlsplit(newurl)
        if redirected and (old.scheme, old.netloc) != (new.scheme, new.netloc):
            redirected.remove_header("Authorization")
        return redirected


def request(url, credential, method="GET", data=None, content_type=None, binary=False):
    headers = {"Authorization": "Bearer " + credential, "Accept": "application/octet-stream" if binary else "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"}
    if content_type:
        headers["Content-Type"] = content_type
    if data is not None:
        headers["Content-Length"] = str(len(data))
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.build_opener(SafeRedirect()).open(req, timeout=120) as response:
        result = response.read()
        return result if binary else (json.loads(result) if result else None)


def release(release_id, credential):
    info = request(f"{API}/releases/{release_id}", credential)
    if not info["draft"]:
        raise RuntimeError("目标 Release 不是草稿，已停止")
    return info


def matching_asset(info, name, size, digest):
    found = [asset for asset in info["assets"] if asset["name"] == name]
    if not found:
        return None
    asset = found[0]
    if len(found) != 1 or asset["state"] != "uploaded" or asset["size"] != size or asset.get("digest") != "sha256:" + digest:
        raise RuntimeError(f"附件 {name} 已存在，但状态、大小或 SHA-256 不匹配，请检查草稿")
    return asset


class ProgressReader(io.BytesIO):
    def __init__(self, data, name):
        super().__init__(data)
        self.name = name
        self.start = self.last = time.monotonic()
        self.total = len(data)

    def read(self, count=-1):
        result = super().read(count)
        now = time.monotonic()
        if now - self.last >= 15:
            size = self.tell()
            say(f"{self.name}: 已交给网络 {size / 1048576:.2f}/{self.total / 1048576:.2f} MiB，平均 {size / max(now-self.start, 0.001) / 1024:.1f} KiB/s")
            self.last = now
        return result

    def __len__(self):
        return self.total


def upload(release_id, name, data, credential):
    digest = sha(data)
    for attempt in range(1, 4):
        existing = matching_asset(release(release_id, credential), name, len(data), digest)
        if existing:
            say(f"{name}: 已存在且校验一致，跳过")
            return existing
        reader = ProgressReader(data, name)
        url = f"https://uploads.github.com/repos/Cillebokin/ComicLab/releases/{release_id}/assets?" + urllib.parse.urlencode({"name": name})
        try:
            say(f"{name}: 开始上传（第 {attempt} 次）")
            asset = request(url, credential, method="POST", data=reader, content_type="application/octet-stream")
            if asset["state"] != "uploaded" or asset["size"] != len(data) or asset.get("digest") != "sha256:" + digest:
                raise RuntimeError(f"{name}: GitHub 返回的附件校验不一致")
            say(f"{name}: GitHub 已确认上传")
            return asset
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            say(f"{name}: 第 {attempt} 次失败（{type(exc).__name__}）")
            if attempt == 3:
                raise
            time.sleep(attempt * 3)
    raise RuntimeError("上传失败")


def valid_hash(value):
    if not re.fullmatch(r"[0-9a-f]{64}", value):
        raise ValueError("SHA-256 必须是 64 位小写十六进制字符")
    return value


def prefix(digest):
    return "comiclab-parts-" + valid_hash(digest)


def do_upload(args, credential):
    release(args.release_id, credential)
    path = Path(args.apk)
    data = path.read_bytes()
    if not data:
        raise RuntimeError("APK 为空")
    digest = sha(data)
    name_prefix = prefix(digest)
    parts = []
    for number, offset in enumerate(range(0, len(data), PART_SIZE)):
        chunk = data[offset:offset + PART_SIZE]
        parts.append({"name": f"{name_prefix}-{number:04d}.part", "size": len(chunk), "sha256": sha(chunk)})
    manifest = {"version": 1, "output": "ComicLab.apk", "size": len(data), "sha256": digest, "parts": parts}
    say(f"目标草稿 {args.release_id}，APK {len(data)} 字节，SHA-256 {digest}，共 {len(parts)} 片")
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        futures = [pool.submit(upload, args.release_id, part["name"], data[i*PART_SIZE:(i+1)*PART_SIZE], credential) for i, part in enumerate(parts)]
        for future in concurrent.futures.as_completed(futures):
            future.result()
    payload = json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode()
    upload(args.release_id, name_prefix + ".json", payload, credential)
    dispatch = json.dumps({"ref": "develop", "inputs": {"release_id": str(args.release_id), "apk_sha256": digest}}).encode()
    try:
        request(f"{API}/actions/workflows/merge-apk.yml/dispatches", credential, method="POST", data=dispatch, content_type="application/json")
        say("已请求启动 GitHub Actions，Release 仍为草稿。请在 Actions 页面查看结果。")
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        say(f"分片已上传，但无法自动启动工作流（{type(exc).__name__}）。")
        say(f"请在 Actions 手动运行 Merge APK release parts，release_id={args.release_id}，apk_sha256={digest}")
        raise RuntimeError("无法自动启动合并工作流") from exc


def do_merge(args, credential):
    digest = valid_hash(args.sha256)
    name_prefix = prefix(digest)
    info = release(args.release_id, credential)
    manifests = [a for a in info["assets"] if a["name"] == name_prefix + ".json" and a["state"] == "uploaded"]
    if len(manifests) != 1:
        raise RuntimeError("找不到唯一的分片清单")
    manifest_asset = manifests[0]
    raw = request(manifest_asset["url"], credential, binary=True)
    if manifest_asset.get("digest") != "sha256:" + sha(raw):
        raise RuntimeError("清单 SHA-256 不匹配")
    manifest = json.loads(raw)
    parts = manifest.get("parts")
    if manifest.get("version") != 1 or manifest.get("sha256") != digest or manifest.get("output") != "ComicLab.apk" or not isinstance(parts, list) or not 1 <= len(parts) <= 999:
        raise RuntimeError("分片清单格式无效")
    if not isinstance(manifest.get("size"), int) or manifest["size"] <= 0:
        raise RuntimeError("APK 大小无效")
    existing_apk = matching_asset(info, "ComicLab.apk", manifest["size"], digest)
    output = bytearray()
    to_delete = []
    for index, part in enumerate(parts):
        expected_name = f"{name_prefix}-{index:04d}.part"
        if part.get("name") != expected_name or not isinstance(part.get("size"), int) or not 0 < part["size"] <= PART_SIZE:
            raise RuntimeError("分片顺序或大小无效")
        part_hash = valid_hash(part.get("sha256", ""))
        asset = matching_asset(info, expected_name, part["size"], part_hash)
        if not asset:
            if existing_apk:
                continue
            raise RuntimeError(f"缺少分片 {expected_name}")
        if existing_apk:
            to_delete.append(asset)
            continue
        content = request(asset["url"], credential, binary=True)
        if len(content) != part["size"] or sha(content) != part_hash:
            raise RuntimeError(f"分片 {expected_name} 下载校验失败")
        output.extend(content)
        to_delete.append(asset)
        say(f"已校验分片 {index + 1}/{len(parts)}")
    if not existing_apk:
        if len(output) != manifest["size"] or sha(output) != digest:
            raise RuntimeError("合并后的 APK 校验失败")
        say("合并后的 APK 大小及 SHA-256 校验通过")
        upload(args.release_id, "ComicLab.apk", bytes(output), credential)
    info = release(args.release_id, credential)
    if not matching_asset(info, "ComicLab.apk", manifest["size"], digest):
        raise RuntimeError("无法确认完整 APK 已上传，保留分片")
    # Delete only the exact assets used in this run, and only after final verification.
    for asset in to_delete + [manifest_asset]:
        release(args.release_id, credential)
        request(asset["url"], credential, method="DELETE")
        say(f"已清理临时附件 {asset['name']}")
    say("完成：APK 已添加到草稿，未发布 Release")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    local = commands.add_parser("upload", help="切分并上传 APK 到 Release 草稿")
    local.add_argument("--release-id", required=True, type=int)
    local.add_argument("--apk", required=True)
    remote = commands.add_parser("merge", help="在 Actions 中合并并上传完整 APK")
    remote.add_argument("--release-id", required=True, type=int)
    remote.add_argument("--sha256", required=True)
    args = parser.parse_args()
    if args.release_id <= 0:
        parser.error("release-id 必须为正整数")
    try:
        credential = token()
        (do_upload if args.command == "upload" else do_merge)(args, credential)
    except (OSError, ValueError, RuntimeError, KeyError, urllib.error.URLError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
