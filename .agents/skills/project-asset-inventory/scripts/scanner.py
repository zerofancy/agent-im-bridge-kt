#!/usr/bin/env python3
"""Scan a project directory and aggregate file, code line, and documentation metrics."""

from __future__ import annotations

from collections import defaultdict
from datetime import datetime, timezone
import os
from pathlib import Path, PurePosixPath
import subprocess
import sys
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from classifier import (  # noqa: E402
    CATEGORY_META,
    classify_file,
    detect_language,
    extract_doc_title,
)

DEFAULT_IGNORE_DIRS: set[str] = {
    ".git", ".hg", ".svn", ".gradle", ".kotlin", ".idea", ".vscode",
    "node_modules", "build", "dist", "target", "out", "__pycache__",
    ".pytest_cache", ".mypy_cache", ".venv", "venv", ".next", ".nuxt",
    ".cache", "coverage", ".tox",
}

MAX_DETAIL_FILES = 2500


def run_git(root: Path, args: list[str], timeout: int = 10) -> str | None:
    """Run a git subcommand explicitly inside root, returning stdout or None."""
    try:
        completed = subprocess.run(
            ["git", *args],
            cwd=root,
            capture_output=True,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if completed.returncode != 0:
        return None
    return completed.stdout.decode("utf-8", errors="replace")


def discover_files(
    root: Path,
    *,
    use_git: bool = True,
    tracked_only: bool = False,
) -> tuple[list[str], str]:
    """Return sorted relative POSIX paths and the discovery mode used."""
    if use_git and run_git(root, ["rev-parse", "--is-inside-work-tree"]) == "true\n":
        git_args = ["ls-files", "-z"] if tracked_only else [
            "ls-files", "--cached", "--others", "--exclude-standard", "-z",
        ]
        raw = run_git(root, git_args, timeout=20)
        if raw is not None:
            names = sorted(set(raw.split("\0")) - {""})
            mode = "git-tracked" if tracked_only else "git-unignored"
            return names, mode

    discovered: list[str] = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(
            name for name in dirnames if name not in DEFAULT_IGNORE_DIRS
        )
        rel_dir = Path(dirpath).relative_to(root)
        for filename in sorted(filenames):
            rel_path = rel_dir / filename if str(rel_dir) != "." else Path(filename)
            discovered.append(rel_path.as_posix())
    return discovered, "filesystem-walk"


def collect_git_meta(root: Path) -> dict[str, Any]:
    """Collect optional Git repository metadata without failing outside Git."""
    if run_git(root, ["rev-parse", "--is-inside-work-tree"]) != "true\n":
        return {"is_git_repo": False}

    branch = (run_git(root, ["rev-parse", "--abbrev-ref", "HEAD"]) or "").strip()
    commit = (run_git(root, ["rev-parse", "--short", "HEAD"]) or "").strip()
    commit_date = (run_git(root, ["log", "-1", "--format=%cI"]) or "").strip()
    commit_count_raw = (run_git(root, ["rev-list", "--count", "HEAD"]) or "").strip()
    status_raw = run_git(root, ["status", "--porcelain"]) or ""
    dirty_count = len([line for line in status_raw.splitlines() if line.strip()])

    return {
        "is_git_repo": True,
        "branch": branch or "HEAD",
        "commit_short": commit or "—",
        "commit_date": commit_date or None,
        "commit_count": int(commit_count_raw) if commit_count_raw.isdigit() else None,
        "dirty_count": dirty_count,
    }


def analyze_text(data: bytes) -> tuple[bool, str | None, int, int, int]:
    """Decode bytes if text, returning (is_binary, text, lines, non_blank, blank)."""
    if b"\0" in data:
        return True, None, 0, 0, 0
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return True, None, 0, 0, 0
    lines = text.count("\n") + int(bool(text) and not text.endswith("\n"))
    non_blank = sum(1 for line in text.splitlines() if line.strip())
    blank = max(lines - non_blank, 0)
    return False, text, lines, non_blank, blank


def scan_project(
    root: Path,
    *,
    use_git: bool = True,
    tracked_only: bool = False,
    line_limit: int = 500,
) -> dict[str, Any]:
    """Scan root and return a complete JSON-serializable asset inventory."""
    resolved_root = root.resolve()
    rel_paths, discovery_mode = discover_files(
        resolved_root, use_git=use_git, tracked_only=tracked_only,
    )

    category_stats: dict[str, dict[str, int]] = {
        meta["id"]: {"files": 0, "lines": 0, "non_blank_lines": 0, "bytes": 0}
        for meta in CATEGORY_META
    }
    language_stats: dict[str, dict[str, Any]] = defaultdict(
        lambda: {
            "files": 0, "lines": 0, "non_blank_lines": 0,
            "blank_lines": 0, "bytes": 0, "code_lines": 0,
        }
    )
    module_stats: dict[str, dict[str, Any]] = defaultdict(
        lambda: {
            "files": 0, "source_files": 0, "test_files": 0, "doc_files": 0,
            "code_lines": 0, "total_lines": 0, "bytes": 0,
        }
    )

    doc_entries: list[dict[str, Any]] = []
    file_entries: list[dict[str, Any]] = []
    total_files = 0
    text_files = 0
    binary_files = 0
    total_bytes = 0
    total_lines = 0
    total_non_blank = 0
    over_limit_count = 0

    for rel_path in rel_paths:
        abs_path = resolved_root / rel_path
        if abs_path.is_symlink() or not abs_path.is_file():
            continue
        try:
            data = abs_path.read_bytes()
        except OSError:
            continue

        size_bytes = len(data)
        is_binary, text, lines, non_blank, blank = analyze_text(data)
        first_line = text.splitlines()[0] if (text and text.splitlines()) else None
        language = detect_language(rel_path, first_line)
        category = classify_file(rel_path, language, is_binary)
        parts = PurePosixPath(rel_path).parts
        module = parts[0] if len(parts) > 1 else "(root)"
        is_code = category in {"source", "test"}

        total_files += 1
        total_bytes += size_bytes
        if is_binary:
            binary_files += 1
        else:
            text_files += 1
            total_lines += lines
            total_non_blank += non_blank
            if line_limit > 0 and lines > line_limit:
                over_limit_count += 1

        cat = category_stats[category]
        cat["files"] += 1
        cat["lines"] += lines
        cat["non_blank_lines"] += non_blank
        cat["bytes"] += size_bytes

        lang = language_stats[language]
        lang["files"] += 1
        lang["lines"] += lines
        lang["non_blank_lines"] += non_blank
        lang["blank_lines"] += blank
        lang["bytes"] += size_bytes
        if is_code:
            lang["code_lines"] += lines

        mod = module_stats[module]
        mod["files"] += 1
        mod["total_lines"] += lines
        mod["bytes"] += size_bytes
        if category == "source":
            mod["source_files"] += 1
            mod["code_lines"] += lines
        elif category == "test":
            mod["test_files"] += 1
            mod["code_lines"] += lines
        elif category == "docs":
            mod["doc_files"] += 1

        if category == "docs":
            doc_entries.append({
                "path": rel_path,
                "title": extract_doc_title(rel_path, text),
                "format": language,
                "module": module,
                "lines": lines,
                "non_blank_lines": non_blank,
                "bytes": size_bytes,
                "is_binary": is_binary,
            })

        file_entries.append({
            "path": rel_path,
            "module": module,
            "category": category,
            "language": language,
            "lines": lines,
            "non_blank_lines": non_blank,
            "bytes": size_bytes,
            "is_binary": is_binary,
            "over_limit": (not is_binary) and line_limit > 0 and lines > line_limit,
        })

    code_files = category_stats["source"]["files"] + category_stats["test"]["files"]
    code_lines = category_stats["source"]["lines"] + category_stats["test"]["lines"]
    code_non_blank = (
        category_stats["source"]["non_blank_lines"]
        + category_stats["test"]["non_blank_lines"]
    )
    source_lines = category_stats["source"]["lines"]
    test_lines = category_stats["test"]["lines"]

    sorted_languages = sorted(
        ({"language": name, **vals} for name, vals in language_stats.items()),
        key=lambda item: (-item["lines"], -item["files"], item["language"]),
    )
    sorted_modules = sorted(
        ({"module": name, **vals} for name, vals in module_stats.items()),
        key=lambda item: (-item["code_lines"], -item["files"], item["module"]),
    )
    sorted_docs = sorted(doc_entries, key=lambda item: item["path"])
    sorted_files = sorted(
        file_entries, key=lambda item: (-item["lines"], -item["bytes"], item["path"]),
    )

    return {
        "schema_version": 1,
        "generated_at": datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds"),
        "project": {
            "name": resolved_root.name,
            "root": str(resolved_root),
            "discovery_mode": discovery_mode,
            "line_limit": line_limit,
            "git": collect_git_meta(resolved_root),
        },
        "summary": {
            "total_files": total_files,
            "text_files": text_files,
            "binary_files": binary_files,
            "total_bytes": total_bytes,
            "total_lines": total_lines,
            "total_non_blank_lines": total_non_blank,
            "code_files": code_files,
            "code_lines": code_lines,
            "code_non_blank_lines": code_non_blank,
            "source_files": category_stats["source"]["files"],
            "source_lines": source_lines,
            "test_files": category_stats["test"]["files"],
            "test_lines": test_lines,
            "doc_files": category_stats["docs"]["files"],
            "doc_lines": category_stats["docs"]["lines"],
            "config_files": category_stats["config"]["files"],
            "asset_files": category_stats["assets"]["files"],
            "other_files": category_stats["other"]["files"],
            "over_limit_files": over_limit_count,
            "avg_code_lines": round(code_lines / code_files, 1) if code_files else 0.0,
            "test_line_ratio": round((test_lines / source_lines) * 100, 1) if source_lines else 0.0,
        },
        "categories": [
            {**meta, **category_stats[meta["id"]]} for meta in CATEGORY_META
        ],
        "languages": sorted_languages,
        "modules": sorted_modules,
        "docs": sorted_docs,
        "files": sorted_files[:MAX_DETAIL_FILES],
        "files_truncated": len(sorted_files) > MAX_DETAIL_FILES,
        "files_total_count": len(sorted_files),
    }
