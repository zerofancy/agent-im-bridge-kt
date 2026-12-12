#!/usr/bin/env python3
"""Generate a standalone HTML project asset inventory report in a temp dir and open it."""

from __future__ import annotations

import argparse
import html as html_lib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from typing import Any
import webbrowser

SCRIPT_DIR = Path(__file__).resolve().parent
SKILL_ROOT = SCRIPT_DIR.parent
RESOURCES_DIR = SKILL_ROOT / "resources"

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from scanner import scan_project  # noqa: E402


def slugify(name: str) -> str:
    """Create a filesystem-safe slug for temporary directory names."""
    cleaned = re.sub(r"[^a-zA-Z0-9_-]+", "-", name).strip("-").lower()
    return cleaned[:40] or "project"


def safe_json_for_script(payload: dict[str, Any]) -> str:
    """Serialize JSON safely for embedding inside an HTML <script> element."""
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    return raw.replace("</", "<\\/").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")


def render_html(inventory: dict[str, Any], resources_dir: Path = RESOURCES_DIR) -> str:
    """Render the self-contained HTML dashboard from template, CSS, JS, and data."""
    template = (resources_dir / "template.html").read_text(encoding="utf-8")
    styles = "\n".join(
        (resources_dir / name).read_text(encoding="utf-8")
        for name in ("base.css", "components.css")
    )
    script = "\n".join(
        (resources_dir / name).read_text(encoding="utf-8")
        for name in ("formatters.js", "report.js")
    )
    project_name = str(inventory["project"]["name"])
    title = html_lib.escape(f"{project_name} · 项目资产盘点")
    data_json = safe_json_for_script(inventory)

    rendered = template
    rendered = rendered.replace("{{TITLE}}", title)
    rendered = rendered.replace("{{STYLES}}", styles)
    rendered = rendered.replace("{{SCRIPT}}", script)
    rendered = rendered.replace("{{DATA_JSON}}", data_json)
    return rendered


def write_report(
    inventory: dict[str, Any],
    *,
    output_path: Path | None = None,
    temp_prefix: str = "asset-inventory-",
    resources_dir: Path = RESOURCES_DIR,
) -> tuple[Path, Path]:
    """Write index.html and inventory.json into either output_path or a fresh temp dir."""
    html_text = render_html(inventory, resources_dir=resources_dir)
    if output_path is not None:
        html_path = output_path.resolve()
        html_path.parent.mkdir(parents=True, exist_ok=True)
        json_path = html_path.with_suffix(".json")
    else:
        slug = slugify(str(inventory["project"]["name"]))
        temp_dir = Path(tempfile.mkdtemp(prefix=f"{temp_prefix}{slug}-"))
        html_path = temp_dir / "index.html"
        json_path = temp_dir / "inventory.json"

    html_path.write_text(html_text, encoding="utf-8")
    json_path.write_text(
        json.dumps(inventory, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    return html_path, json_path


def open_in_browser(html_path: Path) -> tuple[bool, str]:
    """Attempt to open the generated HTML file in the user's default browser."""
    uri = html_path.as_uri()
    if sys.platform.startswith("linux"):
        if not os.environ.get("DISPLAY") and not os.environ.get("WAYLAND_DISPLAY"):
            return False, "未检测到图形会话（DISPLAY/WAYLAND_DISPLAY 为空），已跳过自动拉起浏览器"
        xdg_open = shutil.which("xdg-open")
        if xdg_open:
            try:
                subprocess.Popen(
                    [xdg_open, uri],
                    cwd=html_path.parent,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    start_new_session=True,
                )
                return True, f"已通过 xdg-open 打开 {uri}"
            except OSError as exc:
                return False, f"xdg-open 启动失败：{exc}"

    try:
        opened = webbrowser.open(uri, new=2)
    except Exception as exc:  # pragma: no cover - platform dependent
        return False, f"浏览器打开失败：{exc}"
    if opened:
        return True, f"已在默认浏览器打开 {uri}"
    return False, "未能自动唤起浏览器，请手动打开上方链接"


def format_bytes(num_bytes: int) -> str:
    """Format byte size into a compact human-readable string."""
    size = float(num_bytes)
    for unit in ("B", "KB", "MB", "GB"):
        if size < 1024 or unit == "GB":
            return f"{int(size)} {unit}" if unit == "B" else f"{size:.1f} {unit}"
        size /= 1024.0
    return f"{num_bytes} B"


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="盘点项目文件数、代码行数、文档总数等资产，并在临时目录生成 HTML 报告页面。",
    )
    parser.add_argument(
        "root",
        nargs="?",
        default=".",
        help="要盘点的项目根目录（默认当前工作目录）",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="自定义 HTML 输出路径（默认在系统临时目录新建文件夹并输出 index.html）",
    )
    parser.add_argument(
        "--no-open",
        action="store_true",
        help="只生成报告文件，不自动在浏览器中打开",
    )
    parser.add_argument(
        "--tracked-only",
        action="store_true",
        help="在 Git 仓库中仅统计已跟踪文件（排除未跟踪文件）",
    )
    parser.add_argument(
        "--no-git",
        action="store_true",
        help="不使用 git ls-files，直接按默认忽略规则遍历文件系统",
    )
    parser.add_argument(
        "--line-limit",
        type=int,
        default=500,
        help="单文件行数关注阈值，用于标记大文件热点（默认 500；0 表示关闭）",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        help="在标准输出打印紧凑 JSON 摘要（含生成的 HTML 路径）",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    target_root = Path(args.root).resolve()
    if not target_root.is_dir():
        print(f"错误：目录不存在 -> {target_root}", file=sys.stderr)
        return 2

    inventory = scan_project(
        target_root,
        use_git=not args.no_git,
        tracked_only=args.tracked_only,
        line_limit=max(args.line_limit, 0),
    )
    html_path, json_path = write_report(inventory, output_path=args.output)

    opened = False
    open_note = "已按 --no-open 跳过浏览器打开"
    if not args.no_open:
        opened, open_note = open_in_browser(html_path)

    summary = inventory["summary"]
    if args.json:
        output_payload = {
            "project": inventory["project"],
            "summary": summary,
            "html_path": str(html_path),
            "json_path": str(json_path),
            "url": html_path.as_uri(),
            "browser_opened": opened,
            "browser_note": open_note,
        }
        print(json.dumps(output_payload, ensure_ascii=False, indent=2))
        return 0

    print(f"项目资产盘点完成：{inventory['project']['name']}")
    print(f"  扫描目录：{inventory['project']['root']} ({inventory['project']['discovery_mode']})")
    print(
        f"  文件总数：{summary['total_files']:,} "
        f"(文本 {summary['text_files']:,} / 二进制 {summary['binary_files']:,} / 体积 {format_bytes(summary['total_bytes'])})"
    )
    print(
        f"  代码行数：{summary['code_lines']:,} "
        f"(非空 {summary['code_non_blank_lines']:,} · 业务 {summary['source_lines']:,} / 测试 {summary['test_lines']:,})"
    )
    print(f"  文档总数：{summary['doc_files']:,} 篇 ({summary['doc_lines']:,} 行)")
    print(f"  报告路径：{html_path}")
    print(f"  访问链接：{html_path.as_uri()}")
    print(f"  浏览器：{open_note}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
