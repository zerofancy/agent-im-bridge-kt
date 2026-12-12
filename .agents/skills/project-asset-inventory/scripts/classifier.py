#!/usr/bin/env python3
"""Language detection, mutually exclusive asset classification, and doc title extraction."""

from __future__ import annotations

import html as html_lib
from pathlib import PurePosixPath
import re

CATEGORY_META: list[dict[str, str]] = [
    {"id": "source", "label": "业务源码", "color": "#1f6f5f"},
    {"id": "test", "label": "测试代码", "color": "#2f7ea1"},
    {"id": "docs", "label": "项目文档", "color": "#c27829"},
    {"id": "config", "label": "配置与构建", "color": "#6f5ea8"},
    {"id": "assets", "label": "静态与媒体", "color": "#b8566d"},
    {"id": "other", "label": "其他文件", "color": "#7b8783"},
]

LANGUAGE_BY_EXT: dict[str, str] = {
    ".kt": "Kotlin",
    ".kts": "Kotlin DSL",
    ".java": "Java",
    ".py": "Python",
    ".js": "JavaScript",
    ".mjs": "JavaScript",
    ".cjs": "JavaScript",
    ".jsx": "JSX",
    ".ts": "TypeScript",
    ".tsx": "TSX",
    ".go": "Go",
    ".rs": "Rust",
    ".c": "C",
    ".h": "C/C++ Header",
    ".cc": "C++",
    ".cpp": "C++",
    ".hpp": "C++ Header",
    ".cs": "C#",
    ".swift": "Swift",
    ".rb": "Ruby",
    ".php": "PHP",
    ".scala": "Scala",
    ".dart": "Dart",
    ".sh": "Shell",
    ".bash": "Shell",
    ".zsh": "Shell",
    ".fish": "Shell",
    ".ps1": "PowerShell",
    ".bat": "Batch",
    ".cmd": "Batch",
    ".sql": "SQL",
    ".html": "HTML",
    ".htm": "HTML",
    ".css": "CSS",
    ".scss": "SCSS",
    ".sass": "Sass",
    ".less": "Less",
    ".vue": "Vue",
    ".svelte": "Svelte",
    ".md": "Markdown",
    ".markdown": "Markdown",
    ".mdx": "MDX",
    ".rst": "reStructuredText",
    ".adoc": "AsciiDoc",
    ".asciidoc": "AsciiDoc",
    ".tex": "LaTeX",
    ".txt": "Plain Text",
    ".json": "JSON",
    ".jsonc": "JSONC",
    ".yml": "YAML",
    ".yaml": "YAML",
    ".toml": "TOML",
    ".xml": "XML",
    ".properties": "Properties",
    ".ini": "INI",
    ".cfg": "Config",
    ".conf": "Config",
    ".env": "Env",
    ".gradle": "Gradle",
    ".proto": "Protobuf",
    ".graphql": "GraphQL",
    ".tf": "Terraform",
    ".png": "PNG Image",
    ".jpg": "JPEG Image",
    ".jpeg": "JPEG Image",
    ".gif": "GIF Image",
    ".webp": "WebP Image",
    ".svg": "SVG",
    ".ico": "Icon",
    ".icns": "macOS Icon",
    ".pdf": "PDF",
    ".woff": "Font",
    ".woff2": "Font",
    ".ttf": "Font",
    ".otf": "Font",
    ".mp3": "Audio",
    ".wav": "Audio",
    ".mp4": "Video",
    ".jar": "JAR Archive",
    ".zip": "ZIP Archive",
}

LANGUAGE_BY_NAME: dict[str, str] = {
    "dockerfile": "Dockerfile",
    "makefile": "Makefile",
    "cmakelists.txt": "CMake",
    "gradlew": "Shell",
    "gradlew.bat": "Batch",
    "bridgectl": "Shell",
    "procfile": "Config",
    ".gitignore": "Git Config",
    ".gitattributes": "Git Config",
    ".editorconfig": "EditorConfig",
}

CODE_EXTS: set[str] = {
    ".kt", ".java", ".py", ".js", ".mjs", ".cjs", ".jsx", ".ts", ".tsx",
    ".go", ".rs", ".c", ".h", ".cc", ".cpp", ".hpp", ".cs", ".swift",
    ".rb", ".php", ".scala", ".dart", ".sh", ".bash", ".zsh", ".fish",
    ".ps1", ".bat", ".cmd", ".sql", ".html", ".htm", ".css", ".scss",
    ".sass", ".less", ".vue", ".svelte", ".proto", ".graphql",
}

DOC_EXTS: set[str] = {
    ".md", ".markdown", ".mdx", ".rst", ".adoc", ".asciidoc", ".org", ".tex",
}

DOC_BASENAMES: set[str] = {
    "readme", "changelog", "changes", "history", "license", "licence",
    "notice", "contributing", "authors", "security", "code_of_conduct",
    "agents", "claude", "gemini",
}

DOC_DIR_NAMES: set[str] = {
    "doc", "docs", "documentation", "guide", "guides", "wiki", "plans", "adr", "rfcs",
}

CONFIG_EXTS: set[str] = {
    ".kts", ".gradle", ".json", ".jsonc", ".yml", ".yaml", ".toml", ".xml",
    ".properties", ".ini", ".cfg", ".conf", ".env", ".tf", ".lock", ".plist",
    ".service", ".desktop",
}

CONFIG_NAMES: set[str] = {
    "dockerfile", "makefile", "cmakelists.txt", "gradlew", "gradlew.bat",
    "procfile", ".gitignore", ".gitattributes", ".editorconfig", ".npmrc",
    ".prettierrc", ".eslintrc",
}

ASSET_EXTS: set[str] = {
    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".icns",
    ".bmp", ".tiff", ".avif", ".woff", ".woff2", ".ttf", ".otf", ".eot",
    ".mp3", ".wav", ".ogg", ".mp4", ".webm", ".mov", ".pdf", ".psd", ".fig",
}

TEST_DIR_NAMES: set[str] = {
    "test", "tests", "__tests__", "spec", "specs", "androidtest", "testfixtures",
}

TITLE_TAG_RE = re.compile(r"<title[^>]*>(.*?)</title>", re.IGNORECASE | re.DOTALL)
H1_TAG_RE = re.compile(r"<h1[^>]*>(.*?)</h1>", re.IGNORECASE | re.DOTALL)
HTML_TAG_STRIP_RE = re.compile(r"<[^>]+>")
MD_HEADING_RE = re.compile(r"^\s*#\s+(.+?)\s*#*\s*$")


def detect_language(rel_path: str, first_line: str | None) -> str:
    """Identify human-readable language or file format name."""
    posix = PurePosixPath(rel_path)
    name_lower = posix.name.lower()
    if name_lower in LANGUAGE_BY_NAME:
        return LANGUAGE_BY_NAME[name_lower]
    ext = posix.suffix.lower()
    if ext in LANGUAGE_BY_EXT:
        return LANGUAGE_BY_EXT[ext]
    if first_line and first_line.startswith("#!"):
        shebang = first_line.lower()
        if "python" in shebang:
            return "Python"
        if "node" in shebang:
            return "JavaScript"
        if any(shell in shebang for shell in ("sh", "bash", "zsh")):
            return "Shell"
    return f"{ext.upper().lstrip('.')} File" if ext else "No Extension"


def is_test_path(posix: PurePosixPath) -> bool:
    """Return True if a code file path follows common test naming conventions."""
    parts_lower = [part.lower() for part in posix.parts[:-1]]
    if any(part in TEST_DIR_NAMES for part in parts_lower):
        return True
    stem = posix.stem
    stem_lower = stem.lower()
    if stem_lower.startswith("test_") or stem_lower.endswith("_test"):
        return True
    if stem_lower.endswith(".test") or stem_lower.endswith(".spec"):
        return True
    if stem.endswith("Test") or stem.endswith("Tests") or stem.endswith("Spec"):
        return True
    return False


def classify_file(rel_path: str, language: str, is_binary: bool) -> str:
    """Assign each file to exactly one mutually exclusive asset category."""
    posix = PurePosixPath(rel_path)
    ext = posix.suffix.lower()
    name_lower = posix.name.lower()
    stem_lower = posix.stem.lower()
    dir_parts_lower = [part.lower() for part in posix.parts[:-1]]
    in_doc_dir = any(part in DOC_DIR_NAMES for part in dir_parts_lower)

    if ext in DOC_EXTS or stem_lower in DOC_BASENAMES:
        return "docs"
    if in_doc_dir and ext in {".html", ".htm", ".txt", ".pdf"}:
        return "docs"
    if ext in ASSET_EXTS:
        return "assets"
    if name_lower in CONFIG_NAMES or ext in CONFIG_EXTS:
        return "config"
    if ext in CODE_EXTS or language in {"Shell", "Python", "JavaScript", "Batch"}:
        return "test" if is_test_path(posix) else "source"
    if is_binary:
        return "assets"
    return "other"


def extract_doc_title(rel_path: str, text: str | None) -> str:
    """Extract a readable title from Markdown, HTML, or plain text documentation."""
    fallback = PurePosixPath(rel_path).name
    if not text:
        return fallback
    ext = PurePosixPath(rel_path).suffix.lower()
    if ext in {".md", ".markdown", ".mdx"}:
        in_frontmatter = False
        for idx, line in enumerate(text.splitlines()[:80]):
            stripped = line.strip()
            if idx == 0 and stripped == "---":
                in_frontmatter = True
                continue
            if in_frontmatter:
                if stripped == "---":
                    in_frontmatter = False
                continue
            match = MD_HEADING_RE.match(line)
            if match:
                return match.group(1).strip()
        return fallback
    if ext in {".html", ".htm"}:
        head_chunk = text[:16384]
        for pattern in (TITLE_TAG_RE, H1_TAG_RE):
            match = pattern.search(head_chunk)
            if match:
                cleaned = HTML_TAG_STRIP_RE.sub("", match.group(1))
                cleaned = " ".join(html_lib.unescape(cleaned).split())
                if cleaned:
                    return cleaned
        return fallback
    for line in text.splitlines()[:20]:
        stripped = line.strip()
        if stripped and not set(stripped).issubset({"=", "-", "#", "*"}):
            return stripped[:120]
    return fallback
