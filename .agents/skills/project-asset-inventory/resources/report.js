(function () {
  "use strict";

  const rawEl = document.getElementById("inventory-data");
  const utils = window.AssetReportUtils;
  if (!rawEl || !utils) {
    return;
  }
  const {
    escapeHtml,
    fmtNum,
    fmtBytes,
    fmtPct,
    compareRows,
    showToast,
    buildMarkdownSummary,
  } = utils;

  const data = JSON.parse(rawEl.textContent || "{}");
  const summary = data.summary || {};
  const project = data.project || {};
  const categories = data.categories || [];
  const categoryMap = Object.fromEntries(categories.map((c) => [c.id, c]));

  const state = {
    compMode: "files",
    langSort: { key: "lines", dir: "desc" },
    modSort: { key: "code_lines", dir: "desc" },
    docSort: { key: "path", dir: "asc" },
    fileSort: { key: "lines", dir: "desc" },
    docFormat: "all",
    fileCategory: "all",
    onlyOverLimit: false,
  };

  function renderHeader() {
    document.getElementById("project-name").textContent = project.name || "项目资产盘点";
    document.getElementById("project-root").textContent = project.root || "";

    const pills = [];
    const git = project.git || {};
    if (git.is_git_repo) {
      pills.push(`Git 分支 <strong>${escapeHtml(git.branch)}</strong>`);
      pills.push(`Commit <strong>${escapeHtml(git.commit_short)}</strong>`);
      if (typeof git.commit_count === "number") {
        pills.push(`累计提交 <strong>${fmtNum(git.commit_count)}</strong>`);
      }
      if (git.dirty_count > 0) {
        pills.push(`工作区变更 <strong>${fmtNum(git.dirty_count)}</strong>`);
      }
    }
    pills.push(`扫描模式 <strong>${escapeHtml(project.discovery_mode || "-")}</strong>`);
    pills.push(`生成时间 <strong>${escapeHtml((data.generated_at || "").replace("T", " "))}</strong>`);

    document.getElementById("meta-pills").innerHTML = pills
      .map((html) => `<span class="meta-pill">${html}</span>`)
      .join("");
  }

  function renderKpis() {
    const docFormats = new Set((data.docs || []).map((d) => d.format)).size;
    const limit = project.line_limit || 0;
    const overText = limit > 0
      ? `超 ${fmtNum(limit)} 行文件 ${fmtNum(summary.over_limit_files)} 个`
      : "未启用行数阈值";

    const cards = [
      {
        label: "文件总数",
        tag: fmtBytes(summary.total_bytes),
        value: fmtNum(summary.total_files),
        sub: `文本 ${fmtNum(summary.text_files)} · 二进制 ${fmtNum(summary.binary_files)} · 模块 ${fmtNum((data.modules || []).length)} 个`,
      },
      {
        label: "代码总行数",
        tag: `${fmtNum(summary.code_files)} 个代码文件`,
        value: fmtNum(summary.code_lines),
        sub: `非空 ${fmtNum(summary.code_non_blank_lines)} 行 · 业务 ${fmtNum(summary.source_lines)} / 测试 ${fmtNum(summary.test_lines)}`,
      },
      {
        label: "文档总数",
        tag: `${docFormats} 种格式`,
        value: `${fmtNum(summary.doc_files)} 篇`,
        sub: `文档共 ${fmtNum(summary.doc_lines)} 行 · 占总文件 ${fmtPct(summary.doc_files, summary.total_files)}`,
      },
      {
        label: "全部文本总行数",
        tag: `测试比 ${summary.test_line_ratio || 0}%`,
        value: fmtNum(summary.total_lines),
        sub: `代码均长 ${summary.avg_code_lines || 0} 行/文件 · ${overText}`,
      },
    ];

    document.getElementById("kpi-grid").innerHTML = cards.map((card) => `
      <article class="kpi-card">
        <div class="kpi-label">
          <span>${escapeHtml(card.label)}</span>
          <span class="badge">${escapeHtml(card.tag)}</span>
        </div>
        <div class="kpi-value">${escapeHtml(card.value)}</div>
        <div class="kpi-sub">${escapeHtml(card.sub)}</div>
      </article>
    `).join("");
  }

  function renderComposition() {
    const mode = state.compMode;
    const total = categories.reduce((sum, c) => sum + Number(c[mode] || 0), 0);
    const barEl = document.getElementById("stacked-bar");
    const legendEl = document.getElementById("composition-legend");

    const formatVal = (val) => (mode === "bytes" ? fmtBytes(val) : fmtNum(val));
    const unitLabel = mode === "files" ? "文件" : mode === "lines" ? "行" : "";

    barEl.innerHTML = categories
      .filter((c) => Number(c[mode] || 0) > 0)
      .map((c) => {
        const pct = total ? (c[mode] / total) * 100 : 0;
        const tip = `${c.label}: ${formatVal(c[mode])}${unitLabel} (${pct.toFixed(1)}%)`;
        return `<div class="stacked-seg" style="width:${pct.toFixed(2)}%;background:${escapeHtml(c.color)}" title="${escapeHtml(tip)}"></div>`;
      })
      .join("");

    legendEl.innerHTML = categories.map((c) => {
      const val = Number(c[mode] || 0);
      return `
        <span class="legend-item">
          <span class="dot" style="background:${escapeHtml(c.color)}"></span>
          <span>${escapeHtml(c.label)}</span>
          <strong>${escapeHtml(formatVal(val))}${escapeHtml(unitLabel)}</strong>
          <span class="muted">(${fmtPct(val, total)})</span>
        </span>
      `;
    }).join("");
  }

  function renderBarChart(containerId, items, labelKey, valueKey, subFn) {
    const el = document.getElementById(containerId);
    const top = items.filter((item) => item[valueKey] > 0).slice(0, 10);
    if (!top.length) {
      el.innerHTML = `<div class="empty-state">暂无可展示数据</div>`;
      return;
    }
    const maxVal = Math.max(...top.map((item) => item[valueKey]), 1);
    el.innerHTML = top.map((item) => {
      const pct = Math.max((item[valueKey] / maxVal) * 100, 1.5);
      return `
        <div class="bar-row">
          <div class="bar-label" title="${escapeHtml(item[labelKey])}">${escapeHtml(item[labelKey])}</div>
          <div class="bar-track"><div class="bar-fill" style="width:${pct.toFixed(1)}%"></div></div>
          <div class="bar-val">${escapeHtml(subFn(item))}</div>
        </div>
      `;
    }).join("");
  }

  function renderOverview() {
    renderBarChart(
      "chart-languages",
      data.languages || [],
      "language",
      "lines",
      (item) => `${fmtNum(item.lines)} 行 · ${fmtNum(item.files)} 文件`,
    );
    renderBarChart(
      "chart-modules",
      data.modules || [],
      "module",
      "code_lines",
      (item) => `${fmtNum(item.code_lines)} 代码行 · ${fmtNum(item.files)} 文件`,
    );

    const tbody = document.getElementById("tbody-categories");
    tbody.innerHTML = categories.map((c) => `
      <tr>
        <td>
          <span class="legend-item">
            <span class="dot" style="background:${escapeHtml(c.color)}"></span>
            <strong>${escapeHtml(c.label)}</strong>
          </span>
        </td>
        <td class="num">${fmtNum(c.files)}</td>
        <td class="num">${fmtPct(c.files, summary.total_files)}</td>
        <td class="num">${fmtNum(c.lines)}</td>
        <td class="num">${fmtNum(c.non_blank_lines)}</td>
        <td class="num">${fmtBytes(c.bytes)}</td>
      </tr>
    `).join("");
  }

  function renderLanguages() {
    const q = (document.getElementById("search-languages").value || "").trim().toLowerCase();
    const rows = (data.languages || [])
      .filter((r) => !q || r.language.toLowerCase().includes(q))
      .sort((a, b) => compareRows(a, b, state.langSort.key, state.langSort.dir));

    const totalLines = summary.total_lines || 0;
    const tbody = document.getElementById("tbody-languages");
    if (!rows.length) {
      tbody.innerHTML = `<tr><td colspan="7" class="empty-state">没有匹配的语言记录</td></tr>`;
      return;
    }
    tbody.innerHTML = rows.map((r) => {
      const pct = totalLines ? (r.lines / totalLines) * 100 : 0;
      return `
        <tr>
          <td><strong>${escapeHtml(r.language)}</strong></td>
          <td class="num">${fmtNum(r.files)}</td>
          <td class="num">${fmtNum(r.lines)}</td>
          <td class="num">${fmtNum(r.non_blank_lines)}</td>
          <td class="num">${fmtNum(r.blank_lines)}</td>
          <td class="num">${fmtBytes(r.bytes)}</td>
          <td>
            <div class="mini-bar-wrap">
              <div class="mini-bar"><span style="width:${Math.min(pct, 100).toFixed(1)}%"></span></div>
              <span class="num">${pct.toFixed(1)}%</span>
            </div>
          </td>
        </tr>
      `;
    }).join("");
  }

  function renderModules() {
    const q = (document.getElementById("search-modules").value || "").trim().toLowerCase();
    const rows = (data.modules || [])
      .filter((r) => !q || r.module.toLowerCase().includes(q))
      .sort((a, b) => compareRows(a, b, state.modSort.key, state.modSort.dir));

    const tbody = document.getElementById("tbody-modules");
    if (!rows.length) {
      tbody.innerHTML = `<tr><td colspan="8" class="empty-state">没有匹配的目录记录</td></tr>`;
      return;
    }
    tbody.innerHTML = rows.map((r) => `
      <tr>
        <td class="mono"><strong>${escapeHtml(r.module)}</strong></td>
        <td class="num">${fmtNum(r.files)}</td>
        <td class="num">${fmtNum(r.source_files)}</td>
        <td class="num">${fmtNum(r.test_files)}</td>
        <td class="num">${fmtNum(r.doc_files)}</td>
        <td class="num"><strong>${fmtNum(r.code_lines)}</strong></td>
        <td class="num">${fmtNum(r.total_lines)}</td>
        <td class="num">${fmtBytes(r.bytes)}</td>
      </tr>
    `).join("");
  }

  function initDocPills() {
    const formats = Array.from(new Set((data.docs || []).map((d) => d.format))).sort();
    const container = document.getElementById("doc-format-pills");
    const items = ["all", ...formats];
    container.innerHTML = items.map((fmt) => {
      const label = fmt === "all" ? `全部 (${(data.docs || []).length})` : fmt;
      const cls = fmt === state.docFormat ? "filter-pill active" : "filter-pill";
      return `<button type="button" class="${cls}" data-doc-fmt="${escapeHtml(fmt)}">${escapeHtml(label)}</button>`;
    }).join("");
    container.addEventListener("click", (event) => {
      const btn = event.target.closest("[data-doc-fmt]");
      if (!btn) {
        return;
      }
      state.docFormat = btn.dataset.docFmt;
      container.querySelectorAll(".filter-pill").forEach((el) => {
        el.classList.toggle("active", el === btn);
      });
      renderDocs();
    });
  }

  function renderDocs() {
    const q = (document.getElementById("search-docs").value || "").trim().toLowerCase();
    const rows = (data.docs || [])
      .filter((r) => state.docFormat === "all" || r.format === state.docFormat)
      .filter((r) => !q || r.title.toLowerCase().includes(q) || r.path.toLowerCase().includes(q))
      .sort((a, b) => compareRows(a, b, state.docSort.key, state.docSort.dir));

    const tbody = document.getElementById("tbody-docs");
    if (!rows.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="empty-state">没有匹配的文档</td></tr>`;
      return;
    }
    tbody.innerHTML = rows.map((r) => `
      <tr>
        <td><strong>${escapeHtml(r.title)}</strong></td>
        <td class="mono">${escapeHtml(r.path)}</td>
        <td><span class="badge">${escapeHtml(r.format)}</span></td>
        <td class="mono">${escapeHtml(r.module)}</td>
        <td class="num">${r.is_binary ? "—" : fmtNum(r.lines)}</td>
        <td class="num">${fmtBytes(r.bytes)}</td>
      </tr>
    `).join("");
  }

  function initFileFilters() {
    const limit = project.line_limit || 0;
    const noteEl = document.getElementById("files-note");
    const truncNote = data.files_truncated
      ? `（项目共 ${fmtNum(data.files_total_count)} 个文件，页面展示行数最高的 ${fmtNum((data.files || []).length)} 个）`
      : "";
    noteEl.textContent = limit > 0
      ? `默认按物理行数降序排列，超过 ${fmtNum(limit)} 行的文本文件将以橙色标签提示 ${truncNote}`
      : `默认按物理行数降序排列 ${truncNote}`;

    const overWrap = document.getElementById("over-limit-wrap");
    if (limit <= 0) {
      overWrap.style.display = "none";
    } else {
      document.getElementById("over-limit-label").textContent =
        `仅看超过 ${fmtNum(limit)} 行 (${fmtNum(summary.over_limit_files)})`;
    }

    const container = document.getElementById("file-category-pills");
    const pills = [
      { id: "all", label: `全部 (${fmtNum((data.files || []).length)})` },
      ...categories.map((c) => ({ id: c.id, label: `${c.label} (${fmtNum(c.files)})` })),
    ];
    container.innerHTML = pills.map((p) => {
      const cls = p.id === state.fileCategory ? "filter-pill active" : "filter-pill";
      return `<button type="button" class="${cls}" data-file-cat="${escapeHtml(p.id)}">${escapeHtml(p.label)}</button>`;
    }).join("");

    container.addEventListener("click", (event) => {
      const btn = event.target.closest("[data-file-cat]");
      if (!btn) {
        return;
      }
      state.fileCategory = btn.dataset.fileCat;
      container.querySelectorAll(".filter-pill").forEach((el) => {
        el.classList.toggle("active", el === btn);
      });
      renderFiles();
    });
  }

  function renderFiles() {
    const q = (document.getElementById("search-files").value || "").trim().toLowerCase();
    const rows = (data.files || [])
      .filter((r) => state.fileCategory === "all" || r.category === state.fileCategory)
      .filter((r) => !state.onlyOverLimit || r.over_limit)
      .filter((r) => !q || r.path.toLowerCase().includes(q) || r.language.toLowerCase().includes(q))
      .sort((a, b) => compareRows(a, b, state.fileSort.key, state.fileSort.dir));

    const tbody = document.getElementById("tbody-files");
    if (!rows.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="empty-state">没有符合筛选条件的文件</td></tr>`;
      return;
    }
    tbody.innerHTML = rows.slice(0, 500).map((r) => {
      const cat = categoryMap[r.category] || { label: r.category, color: "#7b8783" };
      const lineCell = r.is_binary
        ? `<span class="muted">二进制</span>`
        : r.over_limit
          ? `<span class="badge badge-warn">${fmtNum(r.lines)} 行</span>`
          : fmtNum(r.lines);
      return `
        <tr>
          <td class="mono">${escapeHtml(r.path)}</td>
          <td><span class="badge"><span class="dot" style="background:${escapeHtml(cat.color)}"></span>${escapeHtml(cat.label)}</span></td>
          <td>${escapeHtml(r.language)}</td>
          <td class="num">${lineCell}</td>
          <td class="num">${r.is_binary ? "—" : fmtNum(r.non_blank_lines)}</td>
          <td class="num">${fmtBytes(r.bytes)}</td>
        </tr>
      `;
    }).join("");
  }

  function bindSorting(tableId, sortState, renderFn) {
    const table = document.getElementById(tableId);
    const headers = table.querySelectorAll("th.sortable");
    const syncIndicators = () => {
      headers.forEach((th) => {
        th.classList.remove("sort-asc", "sort-desc");
        if (th.dataset.sort === sortState.key) {
          th.classList.add(sortState.dir === "asc" ? "sort-asc" : "sort-desc");
        }
      });
    };
    syncIndicators();
    headers.forEach((th) => {
      th.addEventListener("click", () => {
        const key = th.dataset.sort;
        if (sortState.key === key) {
          sortState.dir = sortState.dir === "asc" ? "desc" : "asc";
        } else {
          sortState.key = key;
          sortState.dir = th.classList.contains("num") ? "desc" : "asc";
        }
        syncIndicators();
        renderFn();
      });
    });
  }

  function bindControls() {
    document.querySelectorAll(".tab").forEach((btn) => {
      btn.addEventListener("click", () => {
        const target = btn.dataset.tab;
        document.querySelectorAll(".tab").forEach((t) => t.classList.toggle("active", t === btn));
        document.querySelectorAll(".tab-panel").forEach((p) => {
          p.classList.toggle("active", p.id === `panel-${target}`);
        });
      });
    });

    document.querySelectorAll("[data-comp-mode]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.compMode = btn.dataset.compMode;
        document.querySelectorAll("[data-comp-mode]").forEach((b) => b.classList.toggle("active", b === btn));
        renderComposition();
      });
    });

    document.getElementById("search-languages").addEventListener("input", renderLanguages);
    document.getElementById("search-modules").addEventListener("input", renderModules);
    document.getElementById("search-docs").addEventListener("input", renderDocs);
    document.getElementById("search-files").addEventListener("input", renderFiles);
    document.getElementById("filter-over-limit").addEventListener("change", (e) => {
      state.onlyOverLimit = Boolean(e.target.checked);
      renderFiles();
    });

    document.getElementById("btn-print").addEventListener("click", () => window.print());
    document.getElementById("btn-export-json").addEventListener("click", () => {
      const blob = new Blob([JSON.stringify(data, null, 2)], { type: "application/json;charset=utf-8" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `${project.name || "project"}-asset-inventory.json`;
      a.click();
      URL.revokeObjectURL(url);
      showToast("已导出 JSON 盘点数据");
    });
    document.getElementById("btn-copy-md").addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText(buildMarkdownSummary(data));
        showToast("已复制 Markdown 摘要到剪贴板");
      } catch (_) {
        showToast("当前浏览器环境限制剪贴板访问，可使用导出 JSON");
      }
    });
  }

  function init() {
    renderHeader();
    renderKpis();
    renderComposition();
    renderOverview();

    document.getElementById("count-languages").textContent = fmtNum((data.languages || []).length);
    document.getElementById("count-modules").textContent = fmtNum((data.modules || []).length);
    document.getElementById("count-docs").textContent = fmtNum((data.docs || []).length);
    document.getElementById("count-files").textContent = fmtNum((data.files || []).length);

    initDocPills();
    initFileFilters();
    bindSorting("table-languages", state.langSort, renderLanguages);
    bindSorting("table-modules", state.modSort, renderModules);
    bindSorting("table-docs", state.docSort, renderDocs);
    bindSorting("table-files", state.fileSort, renderFiles);
    renderLanguages();
    renderModules();
    renderDocs();
    renderFiles();
    bindControls();

    document.getElementById("report-footer").innerHTML = `
      <span>由 project-asset-inventory 生成 · 零外部依赖离线 HTML 报告</span>
      <span>总文本行 ${fmtNum(summary.total_lines)} · 有效非空行 ${fmtNum(summary.total_non_blank_lines)}</span>
    `;
  }

  init();
})();
