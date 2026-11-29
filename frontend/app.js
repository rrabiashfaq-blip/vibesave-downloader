(() => {
  const analyzeForm = document.getElementById("analyzeForm");
  const urlInput = document.getElementById("videoUrlInput");
  const pasteBtn = document.getElementById("pasteBtn");
  const clearBtn = document.getElementById("clearBtn");
  const analyzeBtn = document.getElementById("analyzeBtn");
  const analyzeBtnLabel = document.getElementById("analyzeBtnLabel");
  const analyzeBtnArrow = document.getElementById("analyzeBtnArrow");
  const analyzeSpinner = document.getElementById("analyzeSpinner");

  const errorBanner = document.getElementById("errorBanner");
  const errorText = document.getElementById("errorText");
  const loadingCard = document.getElementById("loadingCard");
  const resultCard = document.getElementById("resultCard");

  const videoThumb = document.getElementById("videoThumb");
  const videoPlatform = document.getElementById("videoPlatform");
  const videoDuration = document.getElementById("videoDuration");
  const videoTitle = document.getElementById("videoTitle");
  const videoAuthor = document.getElementById("videoAuthor");
  const qualityGrid = document.getElementById("qualityGrid");

  const progressBox = document.getElementById("progressBox");
  const progressStage = document.getElementById("progressStage");
  const progressPercent = document.getElementById("progressPercent");
  const progressFill = document.getElementById("progressFill");
  const progressSpeed = document.getElementById("progressSpeed");
  const cancelJobBtn = document.getElementById("cancelJobBtn");

  const downloadBtn = document.getElementById("downloadBtn");
  const downloadBtnText = document.getElementById("downloadBtnText");
  const toastEl = document.getElementById("toast");

  let currentVideo = null;
  let selectedQuality = null;
  let activeJobId = null;
  let pollTimer = null;
  let toastTimer = null;

  const FALLBACK_SVG =
    "data:image/svg+xml;utf8," +
    encodeURIComponent(
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 640 360">
        <defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#1E0B3B"/><stop offset="100%" stop-color="#9333EA"/>
        </linearGradient></defs>
        <rect width="640" height="360" fill="url(#g)"/>
        <polygon points="295,148 295,212 352,180" fill="#FFFFFF"/>
      </svg>`
    );

  function randomHex12() {
    const arr = new Uint8Array(6);
    if (window.crypto && window.crypto.getRandomValues) {
      window.crypto.getRandomValues(arr);
    } else {
      for (let i = 0; i < 6; i++) arr[i] = Math.floor(Math.random() * 256);
    }
    return Array.from(arr, (b) => b.toString(16).padStart(2, "0")).join("");
  }

  function showToast(msg) {
    if (toastTimer) clearTimeout(toastTimer);
    toastEl.textContent = msg;
    toastEl.classList.remove("hidden");
    toastTimer = setTimeout(() => {
      toastEl.classList.add("hidden");
    }, 3200);
  }

  function showError(msg) {
    errorText.textContent = msg;
    errorBanner.classList.remove("hidden");
  }

  function hideError() {
    errorBanner.classList.add("hidden");
  }

  function syncInputButtons() {
    const hasVal = urlInput.value.trim().length > 0;
    clearBtn.classList.toggle("hidden", !hasVal);
  }

  function setAnalyzingState(loading) {
    analyzeBtn.disabled = loading;
    analyzeBtnLabel.textContent = loading ? "Fetching..." : "Get Video";
    analyzeBtnArrow.classList.toggle("hidden", loading);
    analyzeSpinner.classList.toggle("hidden", !loading);
    loadingCard.classList.toggle("hidden", !loading);
    if (loading) {
      resultCard.classList.add("hidden");
      hideError();
    }
  }

  function updateDownloadButtonLabel() {
    if (!selectedQuality) {
      downloadBtnText.textContent = "Download";
      return;
    }
    const extUpper = (selectedQuality.ext || "mp4").toUpperCase();
    downloadBtnText.textContent = `Download ${selectedQuality.label} (${extUpper})`;
  }

  function renderQualityOptions(qualities) {
    qualityGrid.innerHTML = "";
    if (!qualities || !qualities.length) return;

    selectedQuality = qualities.find((q) => q.id === "720p") || qualities[0];

    qualities.forEach((q) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "quality-option" + (q.id === selectedQuality.id ? " active" : "");
      btn.setAttribute("role", "radio");
      btn.setAttribute("aria-checked", q.id === selectedQuality.id ? "true" : "false");

      btn.innerHTML = `
        <div class="q-left">
          <span class="q-radio"></span>
          <div class="q-info">
            <span class="q-label"></span>
            <span class="q-sub"></span>
          </div>
        </div>
        <div class="q-right">
          <span class="q-badge"></span>
          <span class="q-size"></span>
        </div>
      `;

      btn.querySelector(".q-label").textContent = q.label;
      btn.querySelector(".q-sub").textContent = q.sub || "";
      btn.querySelector(".q-badge").textContent = q.badge || q.ext.toUpperCase();
      btn.querySelector(".q-size").textContent = q.size_human || "";

      btn.addEventListener("click", () => {
        if (activeJobId) return;
        selectedQuality = q;
        qualityGrid.querySelectorAll(".quality-option").forEach((el) => {
          el.classList.remove("active");
          el.setAttribute("aria-checked", "false");
        });
        btn.classList.add("active");
        btn.setAttribute("aria-checked", "true");
        updateDownloadButtonLabel();
      });

      qualityGrid.appendChild(btn);
    });

    updateDownloadButtonLabel();
  }

  function stopPolling() {
    if (pollTimer) {
      clearInterval(pollTimer);
      pollTimer = null;
    }
  }

  async function analyzeUrl(rawUrl) {
    const clean = (rawUrl || "").trim();
    if (!clean) {
      showError("Please paste a video link first.");
      urlInput.focus();
      return;
    }
    if (!/^https?:\/\//i.test(clean)) {
      showError("Please paste a valid link starting with https:// or http://");
      return;
    }

    stopPolling();
    activeJobId = null;
    progressBox.classList.add("hidden");
    downloadBtn.disabled = false;
    setAnalyzingState(true);

    try {
      const resp = await fetch("/api/analyze", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ url: clean }),
      });
      const data = await resp.json().catch(() => ({}));
      if (!resp.ok) {
        throw new Error(data.detail || "Unable to fetch video details from this URL.");
      }

      currentVideo = data;
      videoThumb.onerror = () => {
        videoThumb.src = FALLBACK_SVG;
      };
      videoThumb.src = data.thumb_url || FALLBACK_SVG;
      videoPlatform.textContent = data.platform || "Video";
      videoDuration.textContent = data.duration_human || "00:00";
      videoTitle.textContent = data.title || "Untitled Video";
      videoAuthor.textContent = data.uploader || "";

      renderQualityOptions(data.qualities || []);
      setAnalyzingState(false);
      resultCard.classList.remove("hidden");
      resultCard.scrollIntoView({ behavior: "smooth", block: "nearest" });
    } catch (err) {
      setAnalyzingState(false);
      showError(err.message || "Could not analyze this video link.");
    }
  }

  function triggerNativeAnchorDownload(downloadUrl, filename) {
    const a = document.createElement("a");
    a.href = downloadUrl;
    a.download = filename || "Video.mp4";
    a.rel = "noopener";
    document.body.appendChild(a);
    a.click();
    a.remove();
  }

  async function startDeviceDownload() {
    if (!currentVideo || !selectedQuality || activeJobId) return;

    hideError();
    const jobId = `dl_${randomHex12()}`;
    activeJobId = jobId;

    // If embedded inside an iframe preview, open direct attachment stream synchronously on user click
    // so browser escapes iframe download restriction and saves straight to device in 1 click!
    let openedStreamPopup = false;
    const inIframe = (() => {
      try {
        return window.self !== window.top;
      } catch (_) {
        return true;
      }
    })();

    if (inIframe) {
      const params = new URLSearchParams({
        job_id: jobId,
        url: currentVideo.url,
        quality: selectedQuality.id,
        title: currentVideo.title || "Video",
      });
      const directWin = window.open(`/api/direct?${params.toString()}`, "_blank");
      if (directWin) {
        openedStreamPopup = true;
      }
    }

    downloadBtn.disabled = true;
    progressBox.classList.remove("hidden");
    progressStage.textContent = "Starting download...";
    progressPercent.textContent = "4%";
    progressFill.style.width = "4%";
    progressSpeed.textContent = `${selectedQuality.label} • Saving to device`;

    try {
      const resp = await fetch("/api/prepare", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          job_id: jobId,
          url: currentVideo.url,
          quality: selectedQuality.id,
          title: currentVideo.title,
        }),
      });
      const job = await resp.json().catch(() => ({}));
      if (!resp.ok) {
        throw new Error(job.detail || "Could not start video download.");
      }

      pollTimer = setInterval(async () => {
        if (!activeJobId) return;
        try {
          const jr = await fetch(`/api/jobs/${encodeURIComponent(activeJobId)}`);
          if (!jr.ok) throw new Error("Download session expired.");
          const j = await jr.json();

          const pct = Math.min(100, Math.max(4, Math.round(j.progress || 0)));
          progressStage.textContent = j.stage || "Downloading...";
          progressPercent.textContent = `${pct}%`;
          progressFill.style.width = `${pct}%`;

          const metaParts = [];
          if (j.speed_human) metaParts.push(j.speed_human);
          if (j.eta_human) metaParts.push(`ETA ${j.eta_human}`);
          if (metaParts.length) {
            progressSpeed.textContent = metaParts.join(" • ");
          }

          if (j.status === "completed") {
            stopPolling();
            activeJobId = null;
            downloadBtn.disabled = false;
            progressStage.textContent = "Downloaded to your device!";
            progressPercent.textContent = "100%";
            progressFill.style.width = "100%";
            progressSpeed.textContent = j.size_human ? `Saved • ${j.size_human}` : "Completed";

            if (!openedStreamPopup) {
              triggerNativeAnchorDownload(j.download_url, j.filename);
            }
            showToast(`Downloading "${j.filename || "Video"}" to your device!`);
          } else if (j.status === "failed" || j.status === "cancelled") {
            stopPolling();
            activeJobId = null;
            downloadBtn.disabled = false;
            progressBox.classList.add("hidden");
            if (j.status === "failed") {
              showError(j.error || "Download failed. Please try another quality or link.");
            } else {
              showToast("Download cancelled.");
            }
          }
        } catch (pollErr) {
          stopPolling();
          activeJobId = null;
          downloadBtn.disabled = false;
          progressBox.classList.add("hidden");
          showError(pollErr.message || "Lost connection while preparing download.");
        }
      }, 550);
    } catch (err) {
      activeJobId = null;
      downloadBtn.disabled = false;
      progressBox.classList.add("hidden");
      showError(err.message || "Failed to start download.");
    }
  }

  urlInput.addEventListener("input", () => {
    syncInputButtons();
    hideError();
  });

  urlInput.addEventListener("paste", () => {
    setTimeout(() => {
      syncInputButtons();
      const pasted = urlInput.value.trim();
      if (/^https?:\/\/\S+/i.test(pasted)) {
        analyzeUrl(pasted);
      }
    }, 60);
  });

  pasteBtn.addEventListener("click", async () => {
    try {
      const text = await navigator.clipboard.readText();
      if (text && text.trim()) {
        urlInput.value = text.trim();
        syncInputButtons();
        if (/^https?:\/\/\S+/i.test(text.trim())) {
          analyzeUrl(text.trim());
        }
      } else {
        urlInput.focus();
        showToast("Paste your video link with Ctrl+V");
      }
    } catch (_) {
      urlInput.focus();
      showToast("Press Ctrl+V inside the box to paste your link");
    }
  });

  clearBtn.addEventListener("click", () => {
    stopPolling();
    activeJobId = null;
    currentVideo = null;
    selectedQuality = null;
    urlInput.value = "";
    syncInputButtons();
    hideError();
    resultCard.classList.add("hidden");
    progressBox.classList.add("hidden");
    urlInput.focus();
  });

  analyzeForm.addEventListener("submit", (e) => {
    e.preventDefault();
    analyzeUrl(urlInput.value);
  });

  downloadBtn.addEventListener("click", startDeviceDownload);

  cancelJobBtn.addEventListener("click", async () => {
    if (!activeJobId) return;
    const jid = activeJobId;
    stopPolling();
    activeJobId = null;
    downloadBtn.disabled = false;
    progressBox.classList.add("hidden");
    try {
      await fetch(`/api/jobs/${encodeURIComponent(jid)}/cancel`, { method: "POST" });
    } catch (_) {}
    showToast("Download cancelled.");
  });
})();
