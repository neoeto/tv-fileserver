(() => {
  const TOKEN_KEY = "tvfs_auth_token";
  let authToken = localStorage.getItem(TOKEN_KEY) || "";
  let allFiles = [];
  let currentFilter = "all";
  let queueItems = [];
  let queueSeq = 1;
  let renameTarget = null;
  let confirmCallback = null;

  const $ = (id) => document.getElementById(id);

  function authHeaders(extra = {}) {
    const headers = { ...extra };
    if (authToken) headers["X-Auth-Token"] = authToken;
    return headers;
  }

  function formatBytes(bytes) {
    if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
    const units = ["B", "KB", "MB", "GB", "TB"];
    let idx = 0;
    let val = bytes;
    while (val >= 1024 && idx < units.length - 1) {
      val /= 1024;
      idx++;
    }
    return `${val >= 100 || idx === 0 ? val.toFixed(0) : val.toFixed(1)} ${units[idx]}`;
  }

  function formatTime(ms) {
    if (!ms) return "";
    const d = new Date(ms);
    const pad = (n) => String(n).padStart(2, "0");
    return `${d.getMonth() + 1}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function showToast(message, type = "info") {
    const container = $("toastContainer");
    const el = document.createElement("div");
    el.className = `toast ${type}`;
    el.textContent = message;
    container.appendChild(el);
    setTimeout(() => {
      el.remove();
    }, 3200);
  }

  function setOnline(online, text) {
    const badge = $("connectionBadge");
    badge.classList.remove("online", "offline");
    badge.classList.add(online ? "online" : "offline");
    $("connectionText").textContent = text;
  }

  function updateStorage(storage) {
    if (!storage) return;
    $("storageLabel").textContent = storage.storageLabel ? `存储空间 · ${storage.storageLabel}` : "存储空间";
    const total = storage.totalBytes || 0;
    const free = storage.freeBytes || 0;
    const used = Math.max(0, total - free);
    const pct = total > 0 ? Math.min(100, Math.round((used / total) * 100)) : 0;
    $("storageNumbers").textContent = `可用 ${formatBytes(free)} / 共 ${formatBytes(total)}`;
    $("storageFill").style.width = `${pct}%`;
  }

  async function apiFetch(url, options = {}) {
    const opts = {
      ...options,
      headers: authHeaders(options.headers || {}),
    };
    const resp = await fetch(url, opts);
    const data = await resp.json().catch(() => ({}));
    if (resp.status === 401) {
      openPinModal();
      throw new Error(data.error || "需要输入访问口令 (PIN)");
    }
    if (!resp.ok) {
      throw new Error(data.error || `请求失败 (${resp.status})`);
    }
    return data;
  }

  async function loadInfo() {
    try {
      const data = await apiFetch("/api/info");
      const dev = data.device || {};
      $("deviceName").textContent = dev.deviceName || "电视文件服务";
      $("deviceMeta").textContent = `${dev.model || ""} · Android ${dev.androidVersion || ""} · 端口 ${dev.port || location.port}`.replace(/^ · /, "");
      updateStorage(data.storage);
      $("installPermBanner").classList.toggle("hidden", dev.canInstallPackages !== false);
      setOnline(true, "已连接电视");

      if (data.pinRequired && !data.authorized) {
        openPinModal();
        return false;
      }
      closePinModal();
      return true;
    } catch (err) {
      setOnline(false, "连接断开");
      $("deviceMeta").textContent = err.message || "无法连接电视";
      return false;
    }
  }

  async function loadFiles() {
    try {
      const data = await apiFetch("/api/files");
      allFiles = data.files || [];
      if (data.storage) updateStorage(data.storage);
      renderFiles();
    } catch (err) {
      $("fileList").innerHTML = `<div class="empty-state">${escapeHtml(err.message)}</div>`;
    }
  }

  function renderFiles() {
    const apkCount = allFiles.filter((f) => f.category === "apk").length;
    const otherCount = allFiles.length - apkCount;
    $("countAll").textContent = allFiles.length;
    $("countApk").textContent = apkCount;
    $("countOther").textContent = otherCount;

    const filtered = allFiles.filter((f) => {
      if (currentFilter === "apk") return f.category === "apk";
      if (currentFilter === "other") return f.category !== "apk";
      return true;
    });

    const listEl = $("fileList");
    if (filtered.length === 0) {
      listEl.innerHTML = `<div class="empty-state">${allFiles.length === 0 ? "电视里还没有文件，点击上方按钮上传 APK 或其他文件吧" : "当前分类下没有文件"}</div>`;
      return;
    }

    listEl.innerHTML = filtered
      .map((f) => {
        const isApk = f.category === "apk";
        const needsRename = !!f.needsApkRename;
        const apk = f.apk || null;
        const title = apk && apk.appName ? `${apk.appName}` : f.name;
        const iconLabel = needsRename ? "APK" : (f.extension || "FILE").slice(0, 4).toUpperCase();
        const iconHtml =
          apk && apk.iconUrl
            ? `<img src="${escapeHtml(apk.iconUrl)}" alt="" onerror="this.remove()" />`
            : `<span>${escapeHtml(iconLabel)}</span>`;

        const badges = [];
        if (needsRename) {
          badges.push(`<span class="badge badge-warn">疑似误改后缀 · 可修复为 .apk</span>`);
        } else if (f.extension === "apk") {
          badges.push(`<span class="badge badge-apk">APK</span>`);
        }

        const metaParts = [];
        if (apk) {
          metaParts.push(`${apk.packageName} · v${apk.versionName || apk.versionCode}`);
          metaParts.push(`文件: ${f.name}`);
        }
        metaParts.push(formatBytes(f.sizeBytes));
        metaParts.push(formatTime(f.lastModifiedMs));

        const downloadUrl = `/api/files/download?name=${encodeURIComponent(f.name)}${authToken ? `&token=${encodeURIComponent(authToken)}` : ""}`;

        let primaryBtn = "";
        if (needsRename) {
          primaryBtn = `<button type="button" class="btn btn-warning btn-sm" data-action="install-fix" data-name="${escapeHtml(f.name)}">修复后缀并安装</button>`;
        } else if (f.extension === "apk") {
          primaryBtn = `<button type="button" class="btn btn-success btn-sm" data-action="install" data-name="${escapeHtml(f.name)}">推送到电视安装</button>`;
        }

        return `
          <div class="file-card ${isApk ? "is-apk" : ""} ${needsRename ? "needs-rename" : ""}">
            <div class="file-card-top">
              <div class="file-icon ${needsRename ? "warn" : isApk ? "apk" : ""}">${iconHtml}</div>
              <div class="file-info">
                <div class="file-title-row">
                  <span class="file-name">${escapeHtml(title)}</span>
                  ${badges.join("")}
                </div>
                <div class="file-meta">${escapeHtml(metaParts.join(" · "))}</div>
              </div>
            </div>
            <div class="file-actions">
              ${primaryBtn}
              <a class="btn btn-ghost btn-sm" href="${downloadUrl}" download>下载</a>
              <button type="button" class="btn btn-ghost btn-sm" data-action="rename" data-name="${escapeHtml(f.name)}">重命名</button>
              <button type="button" class="btn btn-ghost btn-sm" data-action="delete" data-name="${escapeHtml(f.name)}">删除</button>
            </div>
          </div>
        `;
      })
      .join("");
  }

  function renderQueue() {
    const section = $("queueSection");
    if (queueItems.length === 0) {
      section.classList.add("hidden");
      return;
    }
    section.classList.remove("hidden");
    $("queueList").innerHTML = queueItems
      .map((item) => {
        const cls = item.state === "done" ? "done" : item.state === "error" ? "error" : "";
        let statusText = "";
        if (item.state === "uploading") {
          statusText = `${item.percent}% · ${formatBytes(item.speed)}/s (${formatBytes(item.loaded)}/${formatBytes(item.total)})`;
        } else if (item.state === "pending") {
          statusText = "等待上传…";
        } else if (item.state === "done") {
          statusText = `已完成 · ${formatBytes(item.total)}`;
        } else if (item.state === "cancelled") {
          statusText = "已取消";
        } else {
          statusText = item.error || "上传失败";
        }
        return `
          <div class="queue-item">
            <div class="queue-top">
              <span class="queue-name">${escapeHtml(item.file.name)}</span>
              <div style="display:flex;align-items:center;gap:8px;">
                <span class="queue-status ${cls}">${escapeHtml(statusText)}</span>
                ${item.state === "uploading" ? `<button type="button" class="btn-link" data-cancel="${item.id}">取消</button>` : ""}
              </div>
            </div>
            <div class="progress-track">
              <div class="progress-bar ${cls}" style="width:${item.percent}%"></div>
            </div>
          </div>
        `;
      })
      .join("");
  }

  function enqueueFiles(fileList) {
    const files = Array.from(fileList || []);
    if (files.length === 0) return;
    for (const file of files) {
      queueItems.unshift({
        id: queueSeq++,
        file,
        state: "pending",
        percent: 0,
        loaded: 0,
        total: file.size,
        speed: 0,
        xhr: null,
      });
    }
    renderQueue();
    pumpQueue();
  }

  let uploadingNow = false;
  function pumpQueue() {
    if (uploadingNow) return;
    const next = [...queueItems].reverse().find((it) => it.state === "pending");
    if (!next) return;
    uploadingNow = true;
    uploadOne(next).finally(() => {
      uploadingNow = false;
      pumpQueue();
    });
  }

  function uploadOne(item) {
    return new Promise((resolve) => {
      item.state = "uploading";
      const startedAt = Date.now();
      const xhr = new XMLHttpRequest();
      item.xhr = xhr;

      const url = `/api/upload?name=${encodeURIComponent(item.file.name)}`;
      xhr.open("POST", url, true);
      xhr.setRequestHeader("Content-Type", "application/octet-stream");
      if (authToken) xhr.setRequestHeader("X-Auth-Token", authToken);

      xhr.upload.onprogress = (e) => {
        if (!e.lengthComputable) return;
        const elapsedSec = Math.max(0.1, (Date.now() - startedAt) / 1000);
        item.loaded = e.loaded;
        item.total = e.total || item.file.size;
        item.percent = Math.min(100, Math.round((e.loaded / item.total) * 100));
        item.speed = e.loaded / elapsedSec;
        renderQueue();
      };

      xhr.onload = () => {
        item.xhr = null;
        if (xhr.status >= 200 && xhr.status < 300) {
          item.state = "done";
          item.percent = 100;
          item.loaded = item.total;
          showToast(`已上传：${item.file.name}`, "success");
          loadFiles();
        } else if (xhr.status === 401) {
          item.state = "error";
          item.error = "需要输入 PIN";
          openPinModal();
        } else {
          let errMsg = `上传失败 (${xhr.status})`;
          try {
            const parsed = JSON.parse(xhr.responseText);
            if (parsed.error) errMsg = parsed.error;
          } catch (_) {}
          item.state = "error";
          item.error = errMsg;
          showToast(errMsg, "error");
        }
        renderQueue();
        resolve();
      };

      xhr.onerror = () => {
        item.xhr = null;
        item.state = "error";
        item.error = "网络中断";
        showToast(`上传失败：${item.file.name}`, "error");
        renderQueue();
        resolve();
      };

      xhr.onabort = () => {
        item.xhr = null;
        item.state = "cancelled";
        renderQueue();
        resolve();
      };

      renderQueue();
      xhr.send(item.file);
    });
  }

  // PIN modal
  function openPinModal() {
    $("pinError").classList.add("hidden");
    $("pinModal").classList.remove("hidden");
    setTimeout(() => $("pinInput").focus(), 50);
  }

  function closePinModal() {
    $("pinModal").classList.add("hidden");
    $("pinInput").value = "";
  }

  async function submitPin() {
    const pin = $("pinInput").value.trim();
    if (!pin) {
      $("pinError").textContent = "请输入口令";
      $("pinError").classList.remove("hidden");
      return;
    }
    try {
      const resp = await fetch("/api/auth/login", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ pin }),
      });
      const data = await resp.json().catch(() => ({}));
      if (!resp.ok) {
        $("pinError").textContent = data.error || "口令不正确";
        $("pinError").classList.remove("hidden");
        return;
      }
      authToken = data.token || "";
      localStorage.setItem(TOKEN_KEY, authToken);
      closePinModal();
      showToast("验证成功", "success");
      await loadInfo();
      await loadFiles();
    } catch (err) {
      $("pinError").textContent = err.message || "网络错误";
      $("pinError").classList.remove("hidden");
    }
  }

  // Rename modal
  function openRenameModal(name) {
    renameTarget = name;
    $("renameOldHint").textContent = `原文件名：${name}`;
    $("renameInput").value = name;
    $("renameError").classList.add("hidden");
    $("renameModal").classList.remove("hidden");
    setTimeout(() => {
      $("renameInput").focus();
      $("renameInput").select();
    }, 50);
  }

  async function saveRename() {
    const newName = $("renameInput").value.trim();
    if (!renameTarget || !newName) return;
    try {
      await apiFetch("/api/files/rename", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ oldName: renameTarget, newName }),
      });
      $("renameModal").classList.add("hidden");
      renameTarget = null;
      showToast("重命名成功", "success");
      loadFiles();
    } catch (err) {
      $("renameError").textContent = err.message;
      $("renameError").classList.remove("hidden");
    }
  }

  // Confirm modal
  function openConfirm(title, message, onOk) {
    $("confirmTitle").textContent = title;
    $("confirmMessage").textContent = message;
    confirmCallback = onOk;
    $("confirmModal").classList.remove("hidden");
  }

  // Events
  $("pickFileBtn").addEventListener("click", () => {
    const input = $("fileInput");
    input.removeAttribute("accept");
    input.value = "";
    input.click();
  });

  $("pickApkBtn").addEventListener("click", () => {
    const input = $("fileInput");
    input.setAttribute("accept", ".apk,.apk.1,.xapk,.apks,application/vnd.android.package-archive");
    input.value = "";
    input.click();
  });

  $("fileInput").addEventListener("change", (e) => {
    enqueueFiles(e.target.files);
  });

  const dropZone = $("dropZone");
  ["dragenter", "dragover"].forEach((evt) => {
    dropZone.addEventListener(evt, (e) => {
      e.preventDefault();
      e.stopPropagation();
      dropZone.classList.add("dragover");
    });
  });
  ["dragleave", "drop"].forEach((evt) => {
    dropZone.addEventListener(evt, (e) => {
      e.preventDefault();
      e.stopPropagation();
      dropZone.classList.remove("dragover");
    });
  });
  dropZone.addEventListener("drop", (e) => {
    if (e.dataTransfer && e.dataTransfer.files) {
      enqueueFiles(e.dataTransfer.files);
    }
  });

  $("clearDoneBtn").addEventListener("click", () => {
    queueItems = queueItems.filter((it) => it.state === "pending" || it.state === "uploading");
    renderQueue();
  });

  $("queueList").addEventListener("click", (e) => {
    const btn = e.target.closest("[data-cancel]");
    if (!btn) return;
    const id = Number(btn.getAttribute("data-cancel"));
    const item = queueItems.find((it) => it.id === id);
    if (item && item.xhr) item.xhr.abort();
  });

  $("refreshBtn").addEventListener("click", async () => {
    const ok = await loadInfo();
    if (ok) await loadFiles();
  });

  document.querySelectorAll(".tab").forEach((tab) => {
    tab.addEventListener("click", () => {
      document.querySelectorAll(".tab").forEach((t) => {
        t.classList.remove("active");
        t.setAttribute("aria-selected", "false");
      });
      tab.classList.add("active");
      tab.setAttribute("aria-selected", "true");
      currentFilter = tab.getAttribute("data-filter") || "all";
      renderFiles();
    });
  });

  $("fileList").addEventListener("click", async (e) => {
    const btn = e.target.closest("[data-action]");
    if (!btn) return;
    const action = btn.getAttribute("data-action");
    const name = btn.getAttribute("data-name");
    if (!name) return;

    if (action === "install" || action === "install-fix") {
      try {
        const res = await apiFetch("/api/files/install", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ name, fixExtension: action === "install-fix" }),
        });
        showToast(res.message || "已向电视推送安装请求", "success");
        if (action === "install-fix") loadFiles();
      } catch (err) {
        showToast(err.message, "error");
      }
    } else if (action === "rename") {
      openRenameModal(name);
    } else if (action === "delete") {
      openConfirm("删除文件", `确定要从电视删除「${name}」吗？此操作无法撤销。`, async () => {
        try {
          await apiFetch("/api/files/delete", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ name }),
          });
          showToast(`已删除：${name}`, "success");
          loadFiles();
        } catch (err) {
          showToast(err.message, "error");
        }
      });
    }
  });

  $("pinSubmitBtn").addEventListener("click", submitPin);
  $("pinInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") submitPin();
  });

  $("renameCancelBtn").addEventListener("click", () => $("renameModal").classList.add("hidden"));
  $("renameSaveBtn").addEventListener("click", saveRename);
  $("renameInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") saveRename();
  });

  $("confirmCancelBtn").addEventListener("click", () => {
    confirmCallback = null;
    $("confirmModal").classList.add("hidden");
  });
  $("confirmOkBtn").addEventListener("click", () => {
    const cb = confirmCallback;
    confirmCallback = null;
    $("confirmModal").classList.add("hidden");
    if (cb) cb();
  });

  // Boot
  (async () => {
    const ready = await loadInfo();
    if (ready) await loadFiles();
    setInterval(async () => {
      if (document.hidden || !$("pinModal").classList.contains("hidden")) return;
      await loadInfo();
    }, 15000);
  })();
})();
