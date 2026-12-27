#!/usr/bin/env python3
"""根据 Keiyoushi 编译产物生成 Mihon 插件商店索引（index.min.json / repo.json）。"""

from __future__ import annotations

import argparse
import json
import os
import shutil
from pathlib import Path


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="生成 Mihon 扩展仓库索引与产物目录")
    parser.add_argument("--source-info", required=True, help="keiyoushi-source-info.json 路径")
    parser.add_argument("--apk", required=True, help="已签名的 Release APK 路径")
    parser.add_argument("--icon", required=True, help="扩展图标 PNG 路径")
    parser.add_argument("--fingerprint", required=True, help="固定签名证书 SHA-256 指纹（64 位小写十六进制）")
    parser.add_argument("--repo-name", default="Lizimh Extensions", help="插件仓库显示名称")
    parser.add_argument("--repo-short-name", default="Lizimh", help="插件仓库简称")
    parser.add_argument("--website", required=True, help="插件仓库主页 URL")
    parser.add_argument("--repo-slug", default="", help="GitHub 仓库标识（owner/repo），用于生成 repo 分支 README 订阅链接")
    parser.add_argument("--out-dir", required=True, help="输出目录（用于发布到 repo 分支）")
    return parser.parse_args()


def main() -> None:
    args = parse_args()

    source_info_path = Path(args.source_info)
    apk_path = Path(args.apk)
    icon_path = Path(args.icon)
    out_dir = Path(args.out_dir)

    if not source_info_path.is_file():
        raise FileNotFoundError(f"未找到元数据文件：{source_info_path}")
    if not apk_path.is_file():
        raise FileNotFoundError(f"未找到 APK 文件：{apk_path}")
    if not icon_path.is_file():
        raise FileNotFoundError(f"未找到图标文件：{icon_path}")

    fingerprint = args.fingerprint.strip().lower().replace(":", "")
    if len(fingerprint) != 64 or any(c not in "0123456789abcdef" for c in fingerprint):
        raise ValueError(f"签名指纹格式无效：{args.fingerprint!r}")

    meta = json.loads(source_info_path.read_text(encoding="utf-8"))
    pkg = meta["packageName"]
    ext_name = meta["name"]
    version_code = int(meta["versionCode"])
    version_name = str(meta["versionName"])
    # Keiyoushi ExtensionPlugin: UNSPECIFIED=0, SAFE=1, MIXED=2, NSFW=3
    content_warning = int(meta.get("contentWarning", 3))
    nsfw_flag = 1 if content_warning >= 3 else 0

    raw_sources = meta.get("sources") or []
    if not raw_sources:
        raise ValueError("keiyoushi-source-info.json 中缺少 sources 字段")

    lang = raw_sources[0]["lang"]
    sources = [
        {
            "name": src["name"],
            "lang": src["lang"],
            "id": int(src["id"]),
            "baseUrl": src["baseUrl"],
        }
        for src in raw_sources
    ]

    apk_name = apk_path.name
    index_entries = [
        {
            "name": ext_name,
            "pkg": pkg,
            "apk": apk_name,
            "lang": lang,
            "code": version_code,
            "version": version_name,
            "nsfw": nsfw_flag,
            "sources": sources,
        }
    ]

    repo_meta = {
        "meta": {
            "name": args.repo_name,
            "shortName": args.repo_short_name,
            "website": args.website,
            "signingKeyFingerprint": fingerprint,
        }
    }

    if out_dir.exists():
        shutil.rmtree(out_dir)
    (out_dir / "apk").mkdir(parents=True, exist_ok=True)
    (out_dir / "icon").mkdir(parents=True, exist_ok=True)

    shutil.copy2(apk_path, out_dir / "apk" / apk_name)
    shutil.copy2(icon_path, out_dir / "icon" / f"{pkg}.png")

    (out_dir / "index.min.json").write_text(
        json.dumps(index_entries, ensure_ascii=False, separators=(",", ":")),
        encoding="utf-8",
    )
    (out_dir / "index.json").write_text(
        json.dumps(index_entries, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    (out_dir / "repo.json").write_text(
        json.dumps(repo_meta, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    repo_slug = args.repo_slug.strip()
    index_url = (
        f"https://raw.githubusercontent.com/{repo_slug}/repo/index.min.json"
        if repo_slug
        else f"{args.website.rstrip('/')}/raw/repo/index.min.json"
    )
    repo_readme = (
        f"# {args.repo_name}（Mihon 插件商店分支）\n\n"
        f"本分支由 GitHub Actions 自动生成，用于提供 **Mihon / Komikku** 插件商店订阅与更新。\n\n"
        f"## 订阅链接\n\n"
        f"```text\n{index_url}\n```\n\n"
        f"在 Mihon 中进入 **更多 → 设置 → 浏览 → 插件商店 → 添加**，粘贴上方链接后刷新插件列表即可安装 **Lizimh**。\n\n"
        f"## 当前发布信息\n\n"
        f"- **扩展名称**：{ext_name}（栗子漫画）\n"
        f"- **包名**：`{pkg}`\n"
        f"- **最新版本**：`v{version_name}`（`versionCode={version_code}`）\n"
        f"- **APK 文件**：[`apk/{apk_name}`](apk/{apk_name})\n"
        f"- **固定签名 SHA-256 指纹**：`{fingerprint}`\n\n"
        f"## 相关链接\n\n"
        f"- 完整使用说明与源码：[{args.website}]({args.website})\n"
        f"- 历史版本下载：[GitHub Releases]({args.website.rstrip('/')}/releases)\n"
    )
    (out_dir / "README.md").write_text(repo_readme, encoding="utf-8")

    github_output = os.environ.get("GITHUB_OUTPUT")
    if github_output:
        with Path(github_output).open("a", encoding="utf-8") as fh:
            fh.write(f"apk_name={apk_name}\n")
            fh.write(f"pkg={pkg}\n")
            fh.write(f"version_name={version_name}\n")
            fh.write(f"version_code={version_code}\n")
            fh.write(f"fingerprint={fingerprint}\n")

    print(f"已生成仓库索引：{pkg} v{version_name} (code={version_code})")
    print(f"APK 文件：{apk_name}")
    print(f"固定签名 SHA-256 指纹：{fingerprint}")


if __name__ == "__main__":
    main()
