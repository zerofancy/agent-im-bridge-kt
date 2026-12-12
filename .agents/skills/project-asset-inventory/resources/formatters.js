(function () {
  "use strict";

  function escapeHtml(value) {
    return String(value ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function fmtNum(value) {
    return Number(value || 0).toLocaleString("zh-CN");
  }

  function fmtBytes(bytes) {
    let val = Number(bytes || 0);
    const units = ["B", "KB", "MB", "GB"];
    let idx = 0;
    while (val >= 1024 && idx < units.length - 1) {
      val /= 1024;
      idx += 1;
    }
    return idx === 0 ? `${Math.round(val)} B` : `${val.toFixed(1)} ${units[idx]}`;
  }

  function fmtPct(part, total) {
    if (!total) {
      return "0.0%";
    }
    return `${((part / total) * 100).toFixed(1)}%`;
  }

  function compareRows(a, b, key, dir) {
    const va = a[key];
    const vb = b[key];
    let diff = 0;
    if (typeof va === "number" && typeof vb === "number") {
      diff = va - vb;
    } else {
      diff = String(va ?? "").localeCompare(String(vb ?? ""), "zh-CN");
    }
    return dir === "asc" ? diff : -diff;
  }

  function showToast(message) {
    const toast = document.getElementById("toast");
    toast.textContent = message;
    toast.classList.add("show");
    window.clearTimeout(showToast._timer);
    showToast._timer = window.setTimeout(() => toast.classList.remove("show"), 2200);
  }

  function buildMarkdownSummary(data) {
    const project = data.project || {};
    const summary = data.summary || {};
    const categories = data.categories || [];
    const lines = [
      `# ${project.name || "项目"} 资产盘点`,
      "",
      `- 扫描目录：\`${project.root || ""}\` (${project.discovery_mode || "-"})`,
      `- 生成时间：${data.generated_at || ""}`,
      `- 文件总数：**${fmtNum(summary.total_files)}**（文本 ${fmtNum(summary.text_files)} / 二进制 ${fmtNum(summary.binary_files)} / 体积 ${fmtBytes(summary.total_bytes)}）`,
      `- 代码总行数：**${fmtNum(summary.code_lines)}**（非空 ${fmtNum(summary.code_non_blank_lines)} · 业务 ${fmtNum(summary.source_lines)} / 测试 ${fmtNum(summary.test_lines)}）`,
      `- 文档总数：**${fmtNum(summary.doc_files)} 篇**（${fmtNum(summary.doc_lines)} 行）`,
      "",
      "| 分类 | 文件数 | 物理行数 | 体积 |",
      "| :--- | ---: | ---: | ---: |",
      ...categories.map((c) => `| ${c.label} | ${fmtNum(c.files)} | ${fmtNum(c.lines)} | ${fmtBytes(c.bytes)} |`),
    ];
    return lines.join("\n");
  }

  window.AssetReportUtils = {
    escapeHtml,
    fmtNum,
    fmtBytes,
    fmtPct,
    compareRows,
    showToast,
    buildMarkdownSummary,
  };
})();
