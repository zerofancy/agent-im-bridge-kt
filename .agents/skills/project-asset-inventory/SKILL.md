---
name: project-asset-inventory
description: >-
  Scans a project repository to count files, code lines, documentation files,
  languages, modules, and large-file hotspots, then renders a standalone HTML
  dashboard in a temporary directory and opens it in the browser. Use this skill
  whenever the user asks for a project asset inventory (资产盘点), codebase
  metrics, file/line/doc statistics, or a visual HTML project overview report.
---

# Project Asset Inventory（项目资产盘点）

对指定项目目录执行资产盘点，统计文件总数、业务/测试代码行数、文档总数、语言分布、模块目录占比与行数热点，并在系统临时目录生成零外部依赖的单文件 HTML 报告后自动在浏览器中打开。

## 目录结构

- [scripts/inventory.py](./scripts/inventory.py)：命令行入口，负责调用扫描器、渲染 HTML、写入临时目录并拉起浏览器。
- [scripts/scanner.py](./scripts/scanner.py)、[scripts/classifier.py](./scripts/classifier.py)：文件发现（Git 感知 + 非 Git 目录回退）、互斥资产分类、行数统计与文档标题提取。
- [resources/template.html](./resources/template.html)、[resources/base.css](./resources/base.css)、[resources/components.css](./resources/components.css)、[resources/formatters.js](./resources/formatters.js)、[resources/report.js](./resources/report.js)：静态模板与离线交互脚本，渲染时内联打包为单个 `index.html`。
- [scripts/test_inventory.py](./scripts/test_inventory.py)：离线单元测试。

## 使用步骤

1. 在目标项目根目录执行盘点脚本（默认扫描当前目录、写入系统临时目录并打开浏览器）：

   ```bash
   python3 .agents/skills/project-asset-inventory/scripts/inventory.py
   ```

2. 盘点其他目录或使用常用参数：

   ```bash
   # 指定目标项目路径
   python3 .agents/skills/project-asset-inventory/scripts/inventory.py /path/to/project

   # 仅生成页面，不拉起本地浏览器（适合无图形界面环境或脚本集成）
   python3 .agents/skills/project-asset-inventory/scripts/inventory.py --no-open

   # 输出 JSON 摘要（含生成的 html_path、json_path、file:// URL）
   python3 .agents/skills/project-asset-inventory/scripts/inventory.py --json

   # 仅统计 Git 已跟踪文件，或调整大文件行数关注阈值
   python3 .agents/skills/project-asset-inventory/scripts/inventory.py --tracked-only --line-limit 500

   # 指定自定义输出路径（同时在同目录生成同名 .json 数据文件）
   python3 .agents/skills/project-asset-inventory/scripts/inventory.py --output /tmp/report.html
   ```

3. 将终端输出的核心统计摘要、生成的 `index.html` 路径以及浏览器打开状态反馈给用户。

## 盘点口径说明

- **文件发现**：在 Git 仓库中默认使用 `git ls-files --cached --others --exclude-standard -z`，自动尊重 `.gitignore` 并包含未忽略的新增文件；非 Git 目录或传入 `--no-git` 时回退为目录遍历并跳过 `.git`、`node_modules`、`build`、`.gradle` 等常见产物目录。
- **互斥主分类**：每个文件归入唯一分类，确保占比合计 100%：
  - `业务源码`（`source`）与 `测试代码`（`test`）：合并计入 **代码总行数**（同时区分物理行与非空行）。
  - `项目文档`（`docs`）：覆盖 Markdown/RST/AsciiDoc/常见顶层文档（如 `README`、`AGENTS.md`）以及位于 `docs/`、`plans/` 等文档目录下的 HTML/TXT/PDF，并自动提取标题。
  - `配置与构建`（`config`）、`静态与媒体`（`assets`）、`其他文件`（`other`）。
- **物理行数**：与仓库行数检查口径一致，计入空行与注释行，末尾无换行符的最后一行同样计为 1 行；二进制文件不计入行数。

## 验证方式

运行脚本自带单元测试以验证扫描、分类、标题提取与 HTML 渲染逻辑：

```bash
python3 .agents/skills/project-asset-inventory/scripts/test_inventory.py -v
```
