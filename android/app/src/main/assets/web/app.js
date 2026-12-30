(() => {
  const native = window.VibeSaveNative || null;

  const engineBadge = document.getElementById("engineBadge");
  const engineDot = document.getElementById("engineDot");
  const enginePillText = document.getElementById("enginePillText");

  const wallpaperDim = document.getElementById("wallpaperDim");
  const sakuraCanvas = document.getElementById("sakuraCanvas");

  const analyzeForm = document.getElementById("analyzeForm");
  const urlInput = document.getElementById("urlInput");
  const clearBtn = document.getElementById("clearBtn");
  const pasteBtn = document.getElementById("pasteBtn");
  const fetchBtn = document.getElementById("fetchBtn");
  const fetchBtnLabel = document.getElementById("fetchBtnLabel");
  const fetchBtnIcon = document.getElementById("fetchBtnIcon");
  const fetchSpinner = document.getElementById("fetchSpinner");

  const errorBox = document.getElementById("errorBox");
  const errorMsg = document.getElementById("errorMsg");
  const loadingCard = document.getElementById("loadingCard");
  const resultCard = document.getElementById("resultCard");

  const videoThumb = document.getElementById("videoThumb");
  const videoPlatform = document.getElementById("videoPlatform");
  const videoDuration = document.getElementById("videoDuration");
  const videoTitle = document.getElementById("videoTitle");
  const videoAuthor = document.getElementById("videoAuthor");
  const qualityGrid = document.getElementById("qualityGrid");

  const progressCard = document.getElementById("progressCard");
  const progStage = document.getElementById("progStage");
  const progPct = document.getElementById("progPct");
  const progFill = document.getElementById("progFill");
  const progSpeed = document.getElementById("progSpeed");
  const cancelBtn = document.getElementById("cancelBtn");

  const downloadBtn = document.getElementById("downloadBtn");
  const downloadBtnLabel = document.getElementById("downloadBtnLabel");
  const doneActions = document.getElementById("doneActions");
  const playLastBtn = document.getElementById("playLastBtn");
  const shareLastBtn = document.getElementById("shareLastBtn");
  const folderLastBtn = document.getElementById("folderLastBtn");

  const historyEmpty = document.getElementById("historyEmpty");
  const historyList = document.getElementById("historyList");
  const openDownloadsBtn = document.getElementById("openDownloadsBtn");
  const clearHistoryBtn = document.getElementById("clearHistoryBtn");

  const statusChip = document.getElementById("statusChip");
  const statYtDlpVer = document.getElementById("statYtDlpVer");
  const statFfmpeg = document.getElementById("statFfmpeg");
  const updateYtDlpBtn = document.getElementById("updateYtDlpBtn");
  const updateBtnLabel = document.getElementById("updateBtnLabel");
  const updateSpinner = document.getElementById("updateSpinner");
  const petalsToggle = document.getElementById("petalsToggle");
  const dimSlider = document.getElementById("dimSlider");
  const dimValueLabel = document.getElementById("dimValueLabel");
  const adModeBadge = document.getElementById("adModeBadge");
  const testAdBtn = document.getElementById("testAdBtn");

  const navBtns = document.querySelectorAll(".nav-btn");
  const tabPanels = document.querySelectorAll(".tab-panel");
  const toastEl = document.getElementById("toast");

  let activeTab = "tabDownload";
  let currentVideo = null;
  let selectedQuality = null;
  let activeJobId = null;
  let lastSavedItem = null;
  let toastTimer = null;
  let petalsEnabled = true;

  const FALLBACK_SVG =
    "data:image/svg+xml;utf8," +
    encodeURIComponent(
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 640 360">
        <defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#19083a"/><stop offset="100%" stop-color="#ff5ebc"/>
        </linearGradient></defs>
        <rect width="640" height="360" fill="url(#g)"/>
        <polygon points="292,144 292,216 358,180" fill="#FFFFFF"/>
      </svg>`
    );

  // ---------- Utility ----------
  function showToast(msg) {
    if (toastTimer) clearTimeout(toastTimer);
    toastEl.textContent = msg;
    toastEl.classList.remove("hidden");
    toastTimer = setTimeout(() => toastEl.classList.add("hidden"), 3000);
  }

  function showError(msg) {
    errorMsg.textContent = msg;
    errorBox.classList.remove("hidden");
  }

  function hideError() {
    errorBox.classList.add("hidden");
  }

  function syncClearBtn() {
    clearBtn.classList.toggle("hidden", !urlInput.value.trim());
  }

  function genJobId() {
    const arr = new Uint8Array(6);
    if (window.crypto && crypto.getRandomValues) {
      crypto.getRandomValues(arr);
    } else {
      for (let i = 0; i < 6; i++) arr[i] = Math.floor(Math.random() * 256);
    }
    return "vs_" + Array.from(arr, (b) => b.toString(16).padStart(2, "0")).join("");
  }

  function parsePayload(raw) {
    if (typeof raw === "string") {
      try { return JSON.parse(raw); } catch (_) { return {}; }
    }
    return raw || {};
  }

  function applyWallpaperBrightness(val) {
    const num = Number(val) || 55;
    dimValueLabel.textContent = `${num}%`;
    // Higher brightness = lower dark overlay opacity
    const overlayOpacity = Math.max(0.18, Math.min(1.0, (115 - num) / 90));
    wallpaperDim.style.opacity = overlayOpacity.toFixed(2);
  }

  function saveUiPrefs() {
    const obj = { petals: petalsEnabled, dim: Number(dimSlider.value) };
    try {
      if (native) native.savePrefs(JSON.stringify(obj));
      else localStorage.setItem("vs_prefs", JSON.stringify(obj));
    } catch (_) {}
  }

  function loadUiPrefs() {
    try {
      const raw = native ? native.loadPrefs() : (localStorage.getItem("vs_prefs") || "{}");
      const prefs = JSON.parse(raw || "{}");
      if (typeof prefs.petals === "boolean") petalsEnabled = prefs.petals;
      if (typeof prefs.dim === "number") dimSlider.value = String(prefs.dim);
    } catch (_) {}
    petalsToggle.checked = petalsEnabled;
    applyWallpaperBrightness(dimSlider.value);
    sakuraCanvas.style.display = petalsEnabled ? "block" : "none";
  }

  // ---------- Sakura Petals Animation ----------
  const ctx = sakuraCanvas.getContext("2d");
  const petals = [];
  let animFrame = null;

  function resizeCanvas() {
    sakuraCanvas.width = window.innerWidth;
    sakuraCanvas.height = window.innerHeight;
  }

  function createPetal() {
    return {
      x: Math.random() * (window.innerWidth || 400),
      y: -15 - Math.random() * (window.innerHeight || 700),
      r: 3.5 + Math.random() * 4.5,
      vx: -0.4 + Math.random() * 0.9,
      vy: 0.45 + Math.random() * 0.85,
      angle: Math.random() * Math.PI * 2,
      spin: (Math.random() - 0.5) * 0.03,
      alpha: 0.28 + Math.random() * 0.42,
    };
  }

  function initPetals() {
    resizeCanvas();
    petals.length = 0;
    const count = window.innerWidth > 600 ? 22 : 14;
    for (let i = 0; i < count; i++) {
      petals.push(createPetal());
    }
  }

  function drawPetals() {
    if (!petalsEnabled) {
      ctx.clearRect(0, 0, sakuraCanvas.width, sakuraCanvas.height);
      animFrame = null;
      return;
    }
    const w = sakuraCanvas.width;
    const h = sakuraCanvas.height;
    ctx.clearRect(0, 0, w, h);

    for (const p of petals) {
      p.x += p.vx + Math.sin(p.y * 0.015) * 0.35;
      p.y += p.vy;
      p.angle += p.spin;
      if (p.y > h + 20 || p.x < -30 || p.x > w + 30) {
        p.x = Math.random() * w;
        p.y = -15;
      }
      ctx.save();
      ctx.translate(p.x, p.y);
      ctx.rotate(p.angle);
      ctx.globalAlpha = p.alpha;
      ctx.fillStyle = "#ffc2eb";
      ctx.beginPath();
      ctx.ellipse(0, 0, p.r, p.r * 0.55, 0, 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();
    }
    animFrame = requestAnimationFrame(drawPetals);
  }

  window.addEventListener("resize", resizeCanvas);

  // ---------- Tabs ----------
  function switchTab(tabId) {
    activeTab = tabId;
    navBtns.forEach((b) => b.classList.toggle("active", b.dataset.tab === tabId));
    tabPanels.forEach((p) => p.classList.toggle("active", p.id === tabId));
    if (tabId === "tabLibrary") {
      renderHistory();
    }
  }

  navBtns.forEach((btn) => {
    btn.addEventListener("click", () => switchTab(btn.dataset.tab));
  });

  engineBadge.addEventListener("click", () => switchTab("tabEngine"));

  window.handleAndroidBack = () => {
    if (activeTab !== "tabDownload") {
      switchTab("tabDownload");
      return true;
    }
    return false;
  };

  // ---------- Engine State ----------
  function setEngineReadyUI(ok, version, ffmpegReady) {
    engineDot.classList.remove("warming", "ready", "error");
    if (ok) {
      engineDot.classList.add("ready");
      enginePillText.textContent = "yt-dlp Ready";
      statusChip.textContent = "READY";
      statusChip.className = "status-chip";
      statYtDlpVer.textContent = version || "embedded";
      statFfmpeg.textContent = ffmpegReady ? "Ready" : "Basic";
    } else {
      engineDot.classList.add("error");
      enginePillText.textContent = "Init Error";
      statusChip.textContent = "ERROR";
      statusChip.className = "status-chip test";
    }
  }

  window.onEngineReady = (raw) => {
    const data = parsePayload(raw);
    if (data.ok) {
      setEngineReadyUI(true, data.version, data.ffmpeg_ready);
    } else {
      setEngineReadyUI(false, "", false);
      showToast(data.error || "Local engine init issue");
    }
  };

  window.onSharedUrl = (raw) => {
    const data = parsePayload(raw);
    if (data.url) {
      switchTab("tabDownload");
      urlInput.value = data.url;
      syncClearBtn();
      showToast("Link received! Fetching video...");
      triggerAnalyze(data.url);
    }
  };

  // ---------- Analyze ----------
  function setFetching(loading) {
    fetchBtn.disabled = loading;
    fetchBtnLabel.textContent = loading ? "Fetching..." : "Fetch Video";
    fetchBtnIcon.classList.toggle("hidden", loading);
    fetchSpinner.classList.toggle("hidden", !loading);
    loadingCard.classList.toggle("hidden", !loading);
    if (loading) {
      resultCard.classList.add("hidden");
      hideError();
    }
  }

  function updateDownloadLabel() {
    if (!selectedQuality) {
      downloadBtnLabel.textContent = "Download";
      return;
    }
    const ext = (selectedQuality.ext || "mp4").toUpperCase();
    downloadBtnLabel.textContent = `Download ${selectedQuality.label} (${ext})`;
  }

  function renderQualities(list) {
    qualityGrid.innerHTML = "";
    if (!list || !list.length) return;
    selectedQuality = list.find((q) => q.id === "720p") || list[0];

    list.forEach((q) => {
      const btn = document.createElement("button");
      btn.type = "button";
      const isAudio = q.id === "audio";
      btn.className = "q-card" + (q.id === selectedQuality.id ? " active" : "") + (isAudio ? " full" : "");

      if (isAudio) {
        btn.innerHTML = `
          <div>
            <div class="q-title"></div>
            <div class="q-sub"></div>
          </div>
          <div style="display:flex;align-items:center;gap:8px;">
            <span class="q-size"></span>
            <span class="q-badge"></span>
          </div>
        `;
      } else {
        btn.innerHTML = `
          <div class="q-top">
            <span class="q-title"></span>
            <span class="q-badge"></span>
          </div>
          <div class="q-sub"></div>
          <div class="q-size"></div>
        `;
      }

      btn.querySelector(".q-title").textContent = q.label;
      btn.querySelector(".q-sub").textContent = q.sub || "";
      btn.querySelector(".q-badge").textContent = q.badge || (q.ext || "MP4").toUpperCase();
      btn.querySelector(".q-size").textContent = q.size_human || "";

      btn.addEventListener("click", () => {
        if (activeJobId) return;
        selectedQuality = q;
        qualityGrid.querySelectorAll(".q-card").forEach((el) => el.classList.remove("active"));
        btn.classList.add("active");
        updateDownloadLabel();
      });
      qualityGrid.appendChild(btn);
    });
    updateDownloadLabel();
  }

  function triggerAnalyze(rawUrl) {
    const clean = (rawUrl || "").trim();
    if (!clean) {
      showError("Please paste a video link first.");
      return;
    }
    if (!/^https?:\/\//i.test(clean)) {
      showError("Please paste a valid link starting with https:// or http://");
      return;
    }
    if (activeJobId) {
      showToast("Please wait for current download or cancel it.");
      return;
    }

    doneActions.classList.add("hidden");
    progressCard.classList.add("hidden");
    downloadBtn.disabled = false;
    setFetching(true);

    if (native) {
      native.analyzeUrl(clean);
    } else {
      setTimeout(() => {
        window.onAnalyzeResult(JSON.stringify({
          ok: true,
          data: {
            url: clean,
            title: "Anime Night Sky Tokyo — Preview Mode",
            uploader: "VibeSave Demo",
            platform: "Preview",
            duration_human: "03:42",
            thumb_url: "./anime_bg.jpg",
            qualities: [
              { id: "1080p", label: "1080p Full HD", sub: "MP4 • Crystal Clear", badge: "FHD", ext: "mp4", size_human: "48.2 MB" },
              { id: "720p", label: "720p HD", sub: "MP4 • Recommended", badge: "HD", ext: "mp4", size_human: "24.6 MB" },
              { id: "480p", label: "480p Standard", sub: "MP4 • Balanced", badge: "SD", ext: "mp4", size_human: "14.1 MB" },
              { id: "360p", label: "360p Fast", sub: "MP4 • Data Saver", badge: "FAST", ext: "mp4", size_human: "8.4 MB" },
              { id: "audio", label: "MP3 Audio", sub: "Audio Only • 192kbps", badge: "MP3", ext: "mp3", size_human: "4.2 MB" },
            ],
          },
        }));
      }, 650);
    }
  }

  window.onAnalyzeResult = (raw) => {
    const res = parsePayload(raw);
    setFetching(false);
    if (!res.ok) {
      showError(res.error || "Could not analyze this link.");
      return;
    }
    const d = res.data || {};
    currentVideo = d;
    videoThumb.onerror = () => { videoThumb.src = FALLBACK_SVG; };
    videoThumb.src = d.thumb_url || FALLBACK_SVG;
    videoPlatform.textContent = d.platform || "Video";
    videoDuration.textContent = d.duration_human || "Video";
    videoTitle.textContent = d.title || "Untitled Video";
    videoAuthor.textContent = d.uploader || "";
    renderQualities(d.qualities || []);
    resultCard.classList.remove("hidden");
  };

  // ---------- Download ----------
  function startDownload() {
    if (!currentVideo || !selectedQuality || activeJobId) return;
    hideError();
    const jobId = genJobId();
    activeJobId = jobId;
    downloadBtn.disabled = true;
    doneActions.classList.add("hidden");
    progressCard.classList.remove("hidden");
    progStage.textContent = "Starting local yt-dlp...";
    progPct.textContent = "3%";
    progFill.style.width = "3%";
    progSpeed.textContent = `${selectedQuality.label} • On-device`;

    if (native) {
      native.startDownload(
        jobId,
        currentVideo.url,
        selectedQuality.id,
        currentVideo.title || "Video",
        currentVideo.thumb_url || "",
        currentVideo.platform || ""
      );
    } else {
      showToast("Preview mode — install APK to run real local yt-dlp!");
      activeJobId = null;
      downloadBtn.disabled = false;
      progressCard.classList.add("hidden");
    }
  }

  window.onDownloadProgress = (raw) => {
    const p = parsePayload(raw);
    if (!activeJobId || p.job_id !== activeJobId) return;
    const pct = Math.min(100, Math.max(3, Math.round(p.progress || 0)));
    progStage.textContent = p.stage || "Downloading locally...";
    progPct.textContent = `${pct}%`;
    progFill.style.width = `${pct}%`;
    const parts = [];
    if (p.speed) parts.push(p.speed);
    if (p.eta) parts.push(`ETA ${p.eta}`);
    progSpeed.textContent = parts.length ? parts.join(" • ") : "On-device download";
  };

  window.onDownloadDone = (raw) => {
    const res = parsePayload(raw);
    activeJobId = null;
    downloadBtn.disabled = false;

    if (res.cancelled) {
      progressCard.classList.add("hidden");
      showToast("Download cancelled.");
      return;
    }
    if (!res.ok) {
      progressCard.classList.add("hidden");
      showError(res.error || "Download failed.");
      return;
    }

    lastSavedItem = res.item || null;
    progStage.textContent = "Saved to Downloads/VibeSave!";
    progPct.textContent = "100%";
    progFill.style.width = "100%";
    progSpeed.textContent = lastSavedItem && lastSavedItem.size_human
      ? `Complete • ${lastSavedItem.size_human}`
      : "Complete!";
    doneActions.classList.remove("hidden");
    showToast("Saved to your phone Gallery / Downloads!");
    renderHistory();
  };

  // ---------- History ----------
  function renderHistory() {
    let items = [];
    try {
      items = native ? JSON.parse(native.getHistory() || "[]") : [];
    } catch (_) {
      items = [];
    }
    historyList.innerHTML = "";
    if (!items.length) {
      historyEmpty.classList.remove("hidden");
      return;
    }
    historyEmpty.classList.add("hidden");
    items.forEach((item) => {
      const card = document.createElement("div");
      card.className = "hist-card";
      card.innerHTML = `
        <img class="hist-thumb" alt="" />
        <div class="hist-body">
          <div>
            <div class="hist-title"></div>
            <div class="hist-meta"></div>
          </div>
          <div class="hist-actions">
            <button type="button" class="hist-btn play">Play</button>
            <button type="button" class="hist-btn share">Share</button>
            <button type="button" class="hist-btn del">Remove</button>
          </div>
        </div>
      `;
      const img = card.querySelector(".hist-thumb");
      img.onerror = () => { img.src = FALLBACK_SVG; };
      img.src = item.thumb_url || FALLBACK_SVG;
      card.querySelector(".hist-title").textContent = item.title || item.filename || "Video";
      card.querySelector(".hist-meta").textContent =
        [item.platform, item.quality, item.size_human].filter(Boolean).join(" • ");

      card.querySelector(".play").addEventListener("click", () => {
        if (native && item.uri) native.openMedia(item.uri, item.mime || "video/mp4");
      });
      card.querySelector(".share").addEventListener("click", () => {
        if (native && item.uri) native.shareMedia(item.uri, item.mime || "video/mp4", item.title || "Video");
      });
      card.querySelector(".del").addEventListener("click", () => {
        if (native && item.id) {
          native.deleteHistoryItem(item.id);
          renderHistory();
          showToast("Removed from history");
        }
      });
      historyList.appendChild(card);
    });
  }

  // ---------- Events ----------
  analyzeForm.addEventListener("submit", (e) => {
    e.preventDefault();
    triggerAnalyze(urlInput.value);
  });

  urlInput.addEventListener("input", () => {
    syncClearBtn();
    hideError();
  });

  urlInput.addEventListener("paste", () => {
    setTimeout(() => {
      syncClearBtn();
      const val = urlInput.value.trim();
      if (/^https?:\/\/\S+/i.test(val)) triggerAnalyze(val);
    }, 60);
  });

  clearBtn.addEventListener("click", () => {
    urlInput.value = "";
    syncClearBtn();
    hideError();
    if (!activeJobId) {
      resultCard.classList.add("hidden");
      progressCard.classList.add("hidden");
    }
    urlInput.focus();
  });

  pasteBtn.addEventListener("click", async () => {
    let text = "";
    if (native) {
      text = native.readClipboard() || "";
    } else if (navigator.clipboard && navigator.clipboard.readText) {
      try { text = await navigator.clipboard.readText(); } catch (_) {}
    }
    if (text && text.trim()) {
      urlInput.value = text.trim();
      syncClearBtn();
      if (/^https?:\/\/\S+/i.test(text.trim())) {
        triggerAnalyze(text.trim());
      } else {
        showToast("Pasted from clipboard");
      }
    } else {
      showToast("Copy a video link first!");
    }
  });

  downloadBtn.addEventListener("click", startDownload);

  cancelBtn.addEventListener("click", () => {
    if (!activeJobId) return;
    const jid = activeJobId;
    if (native) native.cancelDownload(jid);
    progStage.textContent = "Cancelling...";
  });

  playLastBtn.addEventListener("click", () => {
    if (native && lastSavedItem && lastSavedItem.uri) {
      native.openMedia(lastSavedItem.uri, lastSavedItem.mime || "video/mp4");
    }
  });

  shareLastBtn.addEventListener("click", () => {
    if (native && lastSavedItem && lastSavedItem.uri) {
      native.shareMedia(lastSavedItem.uri, lastSavedItem.mime || "video/mp4", lastSavedItem.title || "Video");
    }
  });

  folderLastBtn.addEventListener("click", () => {
    if (native) native.openDownloadsFolder();
  });

  openDownloadsBtn.addEventListener("click", () => {
    if (native) native.openDownloadsFolder();
  });

  clearHistoryBtn.addEventListener("click", () => {
    if (native) {
      native.clearHistory();
      renderHistory();
      showToast("History cleared");
    }
  });

  updateYtDlpBtn.addEventListener("click", () => {
    if (!native) {
      showToast("Available inside Android APK");
      return;
    }
    updateYtDlpBtn.disabled = true;
    updateBtnLabel.textContent = "Updating yt-dlp...";
    updateSpinner.classList.remove("hidden");
    native.updateYtDlp();
  });

  window.onYtDlpUpdated = (raw) => {
    updateYtDlpBtn.disabled = false;
    updateBtnLabel.textContent = "Update yt-dlp Now";
    updateSpinner.classList.add("hidden");
    const res = parsePayload(raw);
    if (res.ok && res.data) {
      statYtDlpVer.textContent = res.data.version || "updated";
      showToast(`yt-dlp: ${res.data.status || "UPDATED"} (${res.data.version})`);
    } else {
      showToast(res.error || "Update failed — check internet.");
    }
  };

  petalsToggle.addEventListener("change", () => {
    petalsEnabled = petalsToggle.checked;
    sakuraCanvas.style.display = petalsEnabled ? "block" : "none";
    if (petalsEnabled && !animFrame) drawPetals();
    saveUiPrefs();
  });

  dimSlider.addEventListener("input", () => {
    applyWallpaperBrightness(dimSlider.value);
    saveUiPrefs();
  });

  testAdBtn.addEventListener("click", () => {
    if (native) {
      native.showTestInterstitial();
    } else {
      showToast("AdMob Interstitial works inside Android APK");
    }
  });

  // ---------- Boot ----------
  loadUiPrefs();
  initPetals();
  if (petalsEnabled) drawPetals();

  if (native) {
    try {
      const state = JSON.parse(native.getInitialState() || "{}");
      if (state.engine_ready) {
        setEngineReadyUI(true, state.ytdlp_version, state.ffmpeg_ready);
      }
      if (state.admob_test_mode === false) {
        adModeBadge.textContent = "LIVE IDs";
        adModeBadge.className = "status-chip";
      } else {
        adModeBadge.textContent = "TEST IDs";
        adModeBadge.className = "status-chip test";
      }
      if (state.pending_url) {
        urlInput.value = state.pending_url;
        syncClearBtn();
        triggerAnalyze(state.pending_url);
      }
    } catch (_) {}
  } else {
    setEngineReadyUI(true, "preview", true);
  }
})();
