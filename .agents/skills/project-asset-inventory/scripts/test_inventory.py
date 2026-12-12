#!/usr/bin/env python3
"""Unit tests for the project-asset-inventory skill."""

from __future__ import annotations

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import inventory  # noqa: E402
import scanner  # noqa: E402


class ScannerAndReportTest(unittest.TestCase):
    def _create_sample_project(self, root: Path) -> None:
        files = {
            "README.md": "# Demo Project\n\nIntro line.\n",
            "docs/guide.html": "<!doctype html><html><head><title>架构指南 &amp; 说明</title></head><body><h1>忽略</h1></body></html>",
            "docs/notes.md": "---\ntitle: frontmatter\n---\n# 设计笔记\n内容\n",
            "src/main/kotlin/App.kt": "package demo\n\nfun main() {\n    println(\"hi\")\n}\n",
            "src/main/resources/index.html": "<html><body>App UI</body></html>",
            "src/test/kotlin/AppTest.kt": "package demo\n\nclass AppTest {\n    fun ok() {}\n}",
            "build.gradle.kts": "plugins {}\n",
            "assets/logo.png": b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR",
            "build/ignored.kt": "should be skipped\n",
        }
        for rel, content in files.items():
            target = root / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            if isinstance(content, bytes):
                target.write_bytes(content)
            else:
                target.write_text(content, encoding="utf-8")

    def test_non_git_scan_classification_and_counts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "sample-repo"
            self._create_sample_project(root)

            result = scanner.scan_project(root, use_git=False, line_limit=4)
            summary = result["summary"]

            # build/ignored.kt is skipped by DEFAULT_IGNORE_DIRS
            self.assertEqual(summary["total_files"], 8)
            self.assertEqual(summary["text_files"], 7)
            self.assertEqual(summary["binary_files"], 1)
            self.assertEqual(summary["doc_files"], 3)
            self.assertEqual(summary["source_files"], 2)  # App.kt + src/.../index.html
            self.assertEqual(summary["test_files"], 1)
            self.assertEqual(summary["config_files"], 1)
            self.assertEqual(summary["asset_files"], 1)
            # App.kt (5 lines) + src/.../index.html (1 line) + AppTest.kt (5 lines without trailing \n)
            self.assertEqual(summary["source_lines"], 6)
            self.assertEqual(summary["test_lines"], 5)
            self.assertEqual(summary["code_lines"], 11)
            self.assertEqual(summary["over_limit_files"], 3)  # App.kt(5), AppTest.kt(5), notes.md(5)

            docs_by_path = {doc["path"]: doc for doc in result["docs"]}
            self.assertEqual(docs_by_path["README.md"]["title"], "Demo Project")
            self.assertEqual(docs_by_path["docs/guide.html"]["title"], "架构指南 & 说明")
            self.assertEqual(docs_by_path["docs/notes.md"]["title"], "设计笔记")

            category_sum = sum(cat["files"] for cat in result["categories"])
            self.assertEqual(category_sum, summary["total_files"])

    def test_git_scan_respects_gitignore_and_tracked_only(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "git-repo"
            root.mkdir()
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            (root / ".gitignore").write_text("secret.log\n", encoding="utf-8")
            (root / "main.py").write_text("print('ok')\n", encoding="utf-8")
            (root / "secret.log").write_text("ignored\n", encoding="utf-8")
            subprocess.run(["git", "add", ".gitignore", "main.py"], cwd=root, check=True)
            (root / "untracked.md").write_text("# Draft\n", encoding="utf-8")

            unignored = scanner.scan_project(root, use_git=True, tracked_only=False)
            self.assertEqual(unignored["project"]["discovery_mode"], "git-unignored")
            self.assertEqual(unignored["summary"]["total_files"], 3)
            self.assertEqual(unignored["summary"]["doc_files"], 1)

            tracked = scanner.scan_project(root, use_git=True, tracked_only=True)
            self.assertEqual(tracked["project"]["discovery_mode"], "git-tracked")
            self.assertEqual(tracked["summary"]["total_files"], 2)
            self.assertEqual(tracked["summary"]["doc_files"], 0)

    def test_render_html_and_cli_temp_output_escaping(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "escape-repo"
            root.mkdir()
            (root / "README.md").write_text("# Safe </script><script>alert(1)</script>\n", encoding="utf-8")
            (root / "app.py").write_text("x = 1\ny = 2\n", encoding="utf-8")

            proc = subprocess.run(
                [sys.executable, str(SCRIPT_DIR / "inventory.py"), str(root), "--no-open", "--json"],
                cwd=root,
                capture_output=True,
                text=True,
                check=True,
            )
            payload = json.loads(proc.stdout)
            html_path = Path(payload["html_path"])
            json_path = Path(payload["json_path"])
            self.assertTrue(html_path.is_file())
            self.assertTrue(json_path.is_file())
            self.assertFalse(payload["browser_opened"])

            html_text = html_path.read_text(encoding="utf-8")
            for token in ("{{TITLE}}", "{{STYLES}}", "{{SCRIPT}}", "{{DATA_JSON}}"):
                self.assertNotIn(token, html_text)
            self.assertNotIn("</script><script>alert(1)", html_text)
            self.assertIn("<\\/script>", html_text)

            # Clean up generated temp dir after verification
            for child in html_path.parent.iterdir():
                child.unlink()
            html_path.parent.rmdir()


if __name__ == "__main__":
    unittest.main()
