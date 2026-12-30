/* FrankRail Road Atlas Visual Editor — Application Controller */
(function () {
  "use strict";

  const $ = (id) => document.getElementById(id);

  // Flag bit unpackers matching geometry.bin
  const getStyle = (f) => f & 0x0f;
  const getLayer = (f) => (f >> 4) & 0x03;
  const getOrigStatus = (f) => (f >> 6) & 0x03;

  const LAYER_ELEVATED = 2;
  const ORIG_UNNAMED = 0;
  const ORIG_DIRECT_SIGN = 1;
  const ORIG_INHERITED = 2;
  const ORIG_PROPOSED = 3;

  const COORD_RE = /^\s*(-?\d+(?:\.\d+)?)\s*[,，\s]+\s*(-?\d+(?:\.\d+)?)\s*$/;

  const state = {
    readonly: false,
    authRequired: false,
    authenticated: true,
    passcode: "",
    pendingAuthAction: null,
    bootstrap: null,
    meta: null,
    transit: null,
    idToIdx: new Map(),
    overrides: {}, // roadId -> { name_zh, name_en, hidden, centroid, updated_at }
    summary: { total: 0, renamed: 0, hidden: 0, preview: [] },

    // Selection & Inspector
    selectedIds: [], // ordered array of roadId (index 0 = primary)
    selectedDetail: null, // detail fetched for primary roadId
    sameNameIds: [],

    // Search & Filters
    query: "",
    filter: "all",
    viewportOnly: false,
    renderedItems: [],
    renderLimit: 80,
    stationSearchIdx: [],
    pinyinCache: new Map(),

    // Undo / Redo history (persisted compactly in localStorage across reload)
    undoStack: [],
    redoStack: [],

    // Pointer tracking for center vs cursor coordinate HUD
    pointerOnCanvas: false,

    // Active background job polling timer
    jobTimer: null,
  };

  const HISTORY_STORAGE_KEY = "frankrail_road_atlas_history_v1";
  const PASSCODE_STORAGE_KEY = "frankrail_road_atlas_passcode_v1";

  function loadStoredPasscode() {
    try {
      return localStorage.getItem(PASSCODE_STORAGE_KEY) || "";
    } catch (_) {
      return "";
    }
  }

  function saveStoredPasscode(val) {
    try {
      if (val) localStorage.setItem(PASSCODE_STORAGE_KEY, val);
      else localStorage.removeItem(PASSCODE_STORAGE_KEY);
    } catch (_) {}
  }

  let map = null;
  let searchDebounce = null;
  let viewDebounce = null;

  // ------------------------------------------------------------------
  // Helpers
  // ------------------------------------------------------------------
  function formatLength(meters) {
    if (meters >= 1000) return `${(meters / 1000).toFixed(2)} km`;
    return `${Math.round(meters)} m`;
  }

  function escapeHtml(str) {
    return String(str || "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function getPinyin(text) {
    if (!text) return { full: "", init: "" };
    let v = state.pinyinCache.get(text);
    if (!v) {
      v = window.FrankPinyin ? window.FrankPinyin.toPinyin(text) : { full: "", init: "" };
      state.pinyinCache.set(text, v);
    }
    return v;
  }

  function showToast(msg, kind) {
    const stack = $("toastStack");
    while (stack.children.length >= 2) {
      stack.firstElementChild.remove();
    }
    const el = document.createElement("div");
    el.className = "toast" + (kind ? " " + kind : "");
    el.textContent = msg;
    stack.appendChild(el);
    setTimeout(() => {
      el.style.opacity = "0";
      el.style.transition = "opacity 0.2s ease";
      setTimeout(() => el.remove(), 220);
    }, 2400);
  }

  function saveHistoryToStorage() {
    try {
      const payload = {
        undo: state.undoStack.slice(-50),
        redo: state.redoStack.slice(-50),
      };
      localStorage.setItem(HISTORY_STORAGE_KEY, JSON.stringify(payload));
    } catch (_) {
      // Ignore storage quota / private mode errors
    }
  }

  function _overrideMatches(actual, expected) {
    if (!actual && !expected) return true;
    if (!actual || !expected) return false;
    return (
      (actual.name_zh || "") === (expected.name_zh || "") &&
      (actual.name_en || "") === (expected.name_en || "") &&
      Boolean(actual.hidden) === Boolean(expected.hidden)
    );
  }

  function loadHistoryFromStorage() {
    try {
      const raw = localStorage.getItem(HISTORY_STORAGE_KEY);
      if (!raw) return;
      const parsed = JSON.parse(raw);
      const undo = parsed && Array.isArray(parsed.undo) ? parsed.undo.slice(-50) : [];
      const redo = parsed && Array.isArray(parsed.redo) ? parsed.redo.slice(-50) : [];
      // Verify top stack frame matches disk overrides (graceful reset if switched to a different file)
      let inSync = true;
      if (undo.length > 0) {
        const top = undo[undo.length - 1];
        if (!top || !Array.isArray(top.after) || !top.after.every((it) => _overrideMatches(state.overrides[it.id], it.override))) {
          inSync = false;
        }
      } else if (redo.length > 0) {
        const top = redo[redo.length - 1];
        if (!top || !Array.isArray(top.before) || !top.before.every((it) => _overrideMatches(state.overrides[it.id], it.override))) {
          inSync = false;
        }
      }
      if (inSync) {
        state.undoStack = undo;
        state.redoStack = redo;
      } else {
        state.undoStack = [];
        state.redoStack = [];
        localStorage.removeItem(HISTORY_STORAGE_KEY);
      }
    } catch (_) {
      state.undoStack = [];
      state.redoStack = [];
    }
  }

  function setCoordHud(wx, wz, isCursor) {
    const lbl = $("coordLabel");
    if (lbl) lbl.textContent = isCursor ? "坐标" : "中心";
    $("coordText").textContent = `X ${Math.round(wx)} · Z ${Math.round(wz)}`;
  }

  function updateBottomHudLayout() {
    const stage = $("mapStage");
    const strip = $("shortcutStrip");
    const hud = $("mapHudBottom");
    const pin = $("pinBanner");
    if (!stage || !strip || !hud) return;

    const pinVisible = pin && !pin.classList.contains("hidden");
    const stageW = stage.clientWidth;
    if (pinVisible || stageW < 880) {
      strip.classList.add("hidden");
      return;
    }

    // Temporarily reveal to check exact non-overlapping geometry against left HUD & right zoom buttons
    strip.classList.remove("hidden");
    const stageRect = stage.getBoundingClientRect();
    const hudRect = hud.getBoundingClientRect();
    const stripRect = strip.getBoundingClientRect();
    const rightLimit = stageRect.right - 64;
    if (stripRect.left < hudRect.right + 16 || stripRect.right > rightLimit) {
      strip.classList.add("hidden");
    }
  }

  async function reqJson(url, options) {
    const opts = Object.assign({ credentials: "same-origin" }, options || {});
    const hdrs = Object.assign({}, opts.headers || {});
    if (state.passcode && !hdrs["X-Editor-Token"]) {
      hdrs["X-Editor-Token"] = state.passcode;
    }
    opts.headers = hdrs;
    const resp = await fetch(url, opts);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      const err = new Error(data.error || "操作未能完成，请稍后重试");
      err.status = resp.status;
      err.authRequired = Boolean(data.auth_required);
      if (resp.status === 401 && state.authRequired && url !== "./api/auth/verify") {
        state.authenticated = false;
        state.passcode = "";
        saveStoredPasscode("");
        updateAuthUI();
      }
      throw err;
    }
    return data;
  }

  function canEditNow() {
    return !state.readonly && (!state.authRequired || state.authenticated);
  }

  function updateAuthUI() {
    const pill = $("btnAuthToggle");
    const lockIcon = $("authIconLock");
    const unlockIcon = $("authIconUnlock");
    const pillText = $("authPillText");
    const inlineHint = $("authInlineHint");

    if (pill) {
      if (!state.authRequired || state.readonly) {
        pill.classList.add("hidden");
      } else {
        pill.classList.remove("hidden");
        pill.classList.toggle("locked", !state.authenticated);
        pill.classList.toggle("unlocked", state.authenticated);
        if (lockIcon) lockIcon.classList.toggle("hidden", state.authenticated);
        if (unlockIcon) unlockIcon.classList.toggle("hidden", !state.authenticated);
        if (pillText) pillText.textContent = state.authenticated ? "已解锁编辑" : "解锁编辑";
        pill.title = state.authenticated
          ? "管理员编辑已解锁，点击可锁定退出编辑状态"
          : "输入管理员编辑口令以开启编辑";
      }
    }
    if (inlineHint) {
      inlineHint.classList.toggle("hidden", state.readonly || !state.authRequired || state.authenticated);
    }
    updateHistoryButtons();
  }

  function openAuthModal(onSuccess) {
    state.pendingAuthAction = typeof onSuccess === "function" ? onSuccess : null;
    $("authErrorBox").classList.add("hidden");
    $("authErrorBox").textContent = "";
    $("inputPasscode").value = "";
    $("btnSubmitAuth").disabled = false;
    $("authModal").classList.remove("hidden");
    setTimeout(() => $("inputPasscode").focus(), 40);
  }

  function closeAuthModal() {
    $("authModal").classList.add("hidden");
    state.pendingAuthAction = null;
  }

  function ensureEditAccess(actionFn) {
    if (state.readonly) {
      showToast("当前处于只读浏览模式，无法修改数据", "error");
      return false;
    }
    if (state.authRequired && !state.authenticated) {
      openAuthModal(actionFn);
      return false;
    }
    return true;
  }

  async function submitPasscodeForm(e) {
    if (e) e.preventDefault();
    const code = $("inputPasscode").value.trim();
    if (!code) {
      $("authErrorBox").textContent = "请输入管理员编辑口令";
      $("authErrorBox").classList.remove("hidden");
      $("inputPasscode").focus();
      return;
    }
    $("btnSubmitAuth").disabled = true;
    $("authErrorBox").classList.add("hidden");
    try {
      const res = await reqJson("./api/auth/verify", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ passcode: code }),
      });
      if (res.authenticated) {
        state.authenticated = true;
        state.passcode = code;
        saveStoredPasscode(code);
        updateAuthUI();
        const nextAct = state.pendingAuthAction;
        closeAuthModal();
        showToast("已解锁管理员编辑权限", "success");
        if (state.selectedIds.length > 0) {
          populateInspectorFast(state.selectedIds[0]);
        }
        if (typeof nextAct === "function") {
          nextAct();
        }
      }
    } catch (err) {
      $("authErrorBox").textContent = err.message || "编辑口令不正确，请重新输入";
      $("authErrorBox").classList.remove("hidden");
      $("inputPasscode").select();
    } finally {
      $("btnSubmitAuth").disabled = false;
    }
  }

  async function lockEditingSession() {
    try {
      await reqJson("./api/auth/logout", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });
    } catch (_) {}
    state.authenticated = false;
    state.passcode = "";
    saveStoredPasscode("");
    updateAuthUI();
    if (state.selectedIds.length > 0) {
      populateInspectorFast(state.selectedIds[0]);
    }
    showToast("已切换回公开只读浏览状态");
  }

  function getOrigName(idx) {
    const m = state.meta;
    return {
      zh: m.zh_dict[m.zh_idx[idx]] || "",
      en: m.en_dict[m.en_idx[idx]] || "",
    };
  }

  function getEffectiveRoad(idx) {
    const m = state.meta;
    const rid = m.ids[idx];
    const ov = state.overrides[rid];
    const origStatus = getOrigStatus(map.flags[idx]);
    if (ov) {
      return {
        id: rid,
        zh: ov.name_zh || "",
        en: ov.name_en || "",
        hidden: Boolean(ov.hidden),
        modified: true,
        origStatus,
      };
    }
    return {
      id: rid,
      zh: m.zh_dict[m.zh_idx[idx]] || "",
      en: m.en_dict[m.en_idx[idx]] || "",
      hidden: false,
      modified: false,
      origStatus,
    };
  }

  function updateScaleBar(zoom) {
    const candidates = [10, 20, 50, 100, 200, 500, 1000, 2000, 5000];
    let bestM = 100;
    for (let i = 0; i < candidates.length; i++) {
      const px = candidates[i] * zoom;
      if (px >= 56 && px <= 145) {
        bestM = candidates[i];
        break;
      }
      if (px < 56) bestM = candidates[i];
    }
    const pxW = Math.max(40, Math.min(160, Math.round(bestM * zoom)));
    $("scaleBarLine").style.width = pxW + "px";
    $("scaleLabel").textContent = bestM >= 1000 ? `${bestM / 1000} km` : `${bestM} m`;
  }

  function updatePendingCounters() {
    let modCnt = 0;
    let hidCnt = 0;
    const keys = Object.keys(state.overrides);
    for (let i = 0; i < keys.length; i++) {
      const ov = state.overrides[keys[i]];
      if (!ov) continue;
      modCnt++;
      if (ov.hidden) hidCnt++;
    }
    const badge = $("pendingBadge");
    $("pendingBadgeText").textContent = `已修改 ${modCnt} 条`;
    badge.classList.toggle("zero", modCnt === 0);
    $("cntModified").textContent = String(modCnt);
    $("cntHidden").textContent = String(hidCnt);
  }

  function updateHistoryButtons() {
    const disabled = !canEditNow();
    $("btnUndo").disabled = disabled || state.undoStack.length === 0;
    $("btnRedo").disabled = disabled || state.redoStack.length === 0;
  }

  // ------------------------------------------------------------------
  // Region Chips
  // ------------------------------------------------------------------
  function renderRegionBar(regions) {
    const bar = $("regionBar");
    bar.innerHTML = "";
    (regions || []).forEach((reg, idx) => {
      const btn = document.createElement("button");
      btn.className = "region-chip" + (idx === 0 ? " active" : "");
      btn.textContent = reg.name_zh;
      btn.title = `${reg.name_zh} · ${reg.name_en} (${reg.x}, ${reg.z})`;
      btn.addEventListener("click", () => {
        bar.querySelectorAll(".region-chip").forEach((b) => b.classList.remove("active"));
        btn.classList.add("active");
        setCoordHud(reg.x, reg.z, false);
        map.flyTo(reg.x, reg.z, reg.zoom || 0.65, 480);
      });
      bar.appendChild(btn);
    });
  }

  // ------------------------------------------------------------------
  // Left Sidebar Search, Filter & Grouped Road Directory
  // ------------------------------------------------------------------
  function refreshRoadList() {
    if (!state.meta || !map || map.roadCount === 0) return;

    const qRaw = state.query.trim();
    const ql = qRaw.toLowerCase();
    const flt = state.filter;
    const vpOnly = state.viewportOnly;
    const vp = vpOnly ? map.getViewportWorldBbox() : null;

    // 1. Check coordinate query (e.g. "677 -1686")
    const coordSlot = $("coordJumpSlot");
    coordSlot.innerHTML = "";
    const cm = COORD_RE.exec(qRaw);
    if (cm) {
      const tx = Math.round(parseFloat(cm[1]));
      const tz = Math.round(parseFloat(cm[2]));
      const card = document.createElement("div");
      card.className = "coord-jump-card";
      card.innerHTML = `
        <div>
          <div class="coord-jump-title">定位至坐标 (X ${tx}, Z ${tz})</div>
          <div class="coord-jump-sub">点击或按 Enter 飞跃至该位置并放置定位标记</div>
        </div>
        <span style="font-weight:700;color:#2563eb;">前往 →</span>
      `;
      card.addEventListener("click", () => jumpToCoord(tx, tz));
      coordSlot.appendChild(card);
    }

    // 2. Station matches when searching text
    const stSlot = $("stationHitsSlot");
    stSlot.innerHTML = "";
    if (ql && !cm) {
      const stMatches = [];
      for (let i = 0; i < state.stationSearchIdx.length; i++) {
        const s = state.stationSearchIdx[i];
        if (
          s.zhLo.includes(ql) ||
          s.enLo.includes(ql) ||
          (s.py.full && s.py.full.includes(ql)) ||
          (s.py.init && s.py.init.includes(ql))
        ) {
          stMatches.push(s);
          if (stMatches.length >= 6) break;
        }
      }
      if (stMatches.length > 0) {
        const block = document.createElement("div");
        block.className = "station-hits-block";
        block.innerHTML = `<div class="mini-section-title">轨道交通车站 (${stMatches.length})</div>`;
        for (const s of stMatches) {
          const row = document.createElement("div");
          row.className = "station-row";
          row.innerHTML = `
            <div class="station-row-left">
              <span class="station-dot" style="background:${escapeHtml(s.color)}"></span>
              <div style="min-width:0">
                <div class="station-name-zh">${escapeHtml(s.zh)}</div>
                <div class="station-name-en">${escapeHtml(s.en || "")}</div>
              </div>
            </div>
            <span style="font-size:11px;color:#64748b;font-family:var(--font-mono)">${s.x}, ${s.z}</span>
          `;
          row.addEventListener("click", () => {
            jumpToCoord(s.x, s.z, `${s.zh}站`, 1.0);
          });
          block.appendChild(row);
        }
        stSlot.appendChild(block);
      }
    }

    // 3. Filter & Group Roads across all 35,664 corridors
    const n = map.roadCount;
    const m = state.meta;
    const groups = new Map();
    const unnamed = [];
    const exactIdHits = [];
    const maxUnnamedKeep = 400;

    for (let i = 0; i < n; i++) {
      if (vp) {
        if (map.maxX[i] < vp[0] || map.minX[i] > vp[2] || map.maxZ[i] < vp[1] || map.minZ[i] > vp[3]) {
          continue;
        }
      }

      const eff = getEffectiveRoad(i);
      const layer = getLayer(map.flags[i]);

      if (flt === "modified" && !eff.modified) continue;
      if (flt === "proposed" && !(eff.origStatus === ORIG_PROPOSED && !eff.modified)) continue;
      if (flt === "elevated" && layer !== LAYER_ELEVATED) continue;
      if (flt === "unnamed" && (eff.zh || eff.en)) continue;
      if (flt === "hidden" && !eff.hidden) continue;

      if (ql && !cm) {
        const zhLo = eff.zh.toLowerCase();
        const enLo = eff.en.toLowerCase();
        const idLo = eff.id.toLowerCase();
        const py = eff.zh ? getPinyin(eff.zh) : { full: "", init: "" };
        const matched =
          zhLo.includes(ql) ||
          enLo.includes(ql) ||
          idLo.includes(ql) ||
          (py.full && py.full.includes(ql)) ||
          (py.init && py.init.includes(ql));
        if (!matched) continue;
        if (idLo === ql || idLo.startsWith(ql) && ql.startsWith("rd")) {
          exactIdHits.push(i);
        }
      }

      const len = map.lengthM[i];
      const bx0 = map.minX[i];
      const bz0 = map.minZ[i];
      const bx1 = map.maxX[i];
      const bz1 = map.maxZ[i];

      if (eff.zh && !(ql.startsWith("rd") && exactIdHits.length > 0)) {
        let g = groups.get(eff.zh);
        if (!g) {
          g = {
            key: eff.zh,
            zh: eff.zh,
            en: eff.en,
            ids: [eff.id],
            indices: [i],
            count: 1,
            lengthM: len,
            bbox: [bx0, bz0, bx1, bz1],
            modCount: eff.modified ? 1 : 0,
            hidCount: eff.hidden ? 1 : 0,
            elevCount: layer === LAYER_ELEVATED ? 1 : 0,
            origStatus: eff.origStatus,
            cluster: m.cl_dict[m.cl_idx[i]] || "",
            typeLabel: m.gm_dict[m.gm_idx[i]] || "",
          };
          groups.set(eff.zh, g);
        } else {
          g.ids.push(eff.id);
          g.indices.push(i);
          g.count++;
          g.lengthM += len;
          if (bx0 < g.bbox[0]) g.bbox[0] = bx0;
          if (bz0 < g.bbox[1]) g.bbox[1] = bz0;
          if (bx1 > g.bbox[2]) g.bbox[2] = bx1;
          if (bz1 > g.bbox[3]) g.bbox[3] = bz1;
          if (eff.modified) g.modCount++;
          if (eff.hidden) g.hidCount++;
          if (layer === LAYER_ELEVATED) g.elevCount++;
          if (eff.en && !g.en) g.en = eff.en;
        }
      } else if (unnamed.length < maxUnnamedKeep) {
        unnamed.push({
          key: eff.id,
          zh: eff.zh,
          en: eff.en,
          ids: [eff.id],
          indices: [i],
          count: 1,
          lengthM: len,
          bbox: [bx0, bz0, bx1, bz1],
          modCount: eff.modified ? 1 : 0,
          hidCount: eff.hidden ? 1 : 0,
          elevCount: layer === LAYER_ELEVATED ? 1 : 0,
          origStatus: eff.origStatus,
          cluster: m.cl_dict[m.cl_idx[i]] || "",
          typeLabel: m.gm_dict[m.gm_idx[i]] || "",
        });
      }
    }

    const groupedArr = Array.from(groups.values());
    groupedArr.sort((a, b) => {
      if (a.modCount !== b.modCount) return b.modCount - a.modCount;
      if (ql) {
        const aExact = a.zh.toLowerCase() === ql ? 1 : 0;
        const bExact = b.zh.toLowerCase() === ql ? 1 : 0;
        if (aExact !== bExact) return bExact - aExact;
      }
      return b.lengthM - a.lengthM;
    });

    unnamed.sort((a, b) => {
      if (a.modCount !== b.modCount) return b.modCount - a.modCount;
      return b.lengthM - a.lengthM;
    });

    let combined = groupedArr;
    if (flt === "unnamed" || ql.startsWith("rd") || groupedArr.length < 40) {
      combined = groupedArr.concat(unnamed);
    }

    state.renderedItems = combined;
    state.renderLimit = 80;
    const totalSegs = groupedArr.reduce((acc, g) => acc + g.count, 0) + unnamed.length;
    if (flt === "unnamed") {
      $("listSummary").textContent = `未命名路段（展示前 ${combined.length} 条最长路段）`;
    } else if (groupedArr.length > 0) {
      $("listSummary").textContent = `共 ${groupedArr.length} 条命名道路 · ${totalSegs.toLocaleString()} 段`;
    } else {
      $("listSummary").textContent = `匹配 ${combined.length} 条路段`;
    }

    renderRoadListSlice();
  }

  function renderRoadListSlice() {
    const container = $("roadListItems");
    const items = state.renderedItems;
    const lim = Math.min(items.length, state.renderLimit);

    if (items.length === 0) {
      container.innerHTML = `<div class="empty-state">当前条件下暂无匹配道路。<br/>可尝试清空搜索词或切换筛选标签。</div>`;
      $("btnLoadMore").classList.add("hidden");
      return;
    }

    const selPrimary = state.selectedIds[0] || "";
    const frag = document.createDocumentFragment();

    for (let i = 0; i < lim; i++) {
      const g = items[i];
      const row = document.createElement("div");
      const allHidden = g.hidCount === g.count && g.count > 0;
      const isSelected = g.ids.includes(selPrimary);
      row.className = "road-row" + (isSelected ? " selected" : "") + (allHidden ? " is-hidden" : "");

      let dotClass = "unnamed";
      if (allHidden) dotClass = "hidden-st";
      else if (g.modCount > 0) dotClass = "modified";
      else if (g.origStatus === ORIG_DIRECT_SIGN) dotClass = "sign";
      else if (g.origStatus === ORIG_INHERITED) dotClass = "inherited";
      else if (g.origStatus === ORIG_PROPOSED) dotClass = "proposed";

      const titleZh = g.zh || `未命名 · ${g.typeLabel || "路段"} (${g.key})`;
      const subText = g.en || `${g.cluster}${g.typeLabel ? " · " + g.typeLabel : ""}`;
      const badgeCls = g.elevCount > 0 ? "seg-pill elev" : "seg-pill";
      const segText = g.zh ? `${g.count} 段` : (g.elevCount > 0 ? "高架" : g.key);

      row.innerHTML = `
        <div class="road-row-main">
          <div class="road-row-top">
            <span class="origin-dot ${dotClass}"></span>
            <span class="road-row-zh">${escapeHtml(titleZh)}</span>
          </div>
          <div class="road-row-en">${escapeHtml(subText)}</div>
        </div>
        <div class="road-row-meta">
          <span class="${badgeCls}">${escapeHtml(segText)}</span>
          <span>${formatLength(g.lengthM)}</span>
        </div>
      `;

      row.addEventListener("click", () => {
        if (allHidden && !map.showHidden) {
          map.showHidden = true;
          $("btnLayerHidden").classList.add("active");
        }
        map.fitBounds(g.bbox, 110);
        // Select all segments of this named road group (or the single unnamed segment)
        selectCorridors(g.ids, { primaryId: g.ids[0] });
      });

      frag.appendChild(row);
    }

    container.innerHTML = "";
    container.appendChild(frag);

    const loadMoreBtn = $("btnLoadMore");
    if (lim < items.length) {
      loadMoreBtn.textContent = `加载更多道路（剩余 ${items.length - lim} 项）`;
      loadMoreBtn.classList.remove("hidden");
    } else {
      loadMoreBtn.classList.add("hidden");
    }
  }

  function jumpToCoord(x, z, label, targetZoom) {
    map.pin = { x, z, label: label || `X ${Math.round(x)} · Z ${Math.round(z)}` };
    $("pinBannerText").textContent = map.pin.label;
    $("pinBanner").classList.remove("hidden");
    setCoordHud(x, z, false);
    updateBottomHudLayout();
    map.flyTo(x, z, targetZoom || Math.max(map.zoom, 0.95), 460);
  }

  function clearPin() {
    map.pin = null;
    $("pinBanner").classList.add("hidden");
    updateBottomHudLayout();
    map.requestRender();
  }

  // ------------------------------------------------------------------
  // Selection & Right-Hand Inspector Drawer
  // ------------------------------------------------------------------
  async function selectCorridors(roadIds, opts) {
    const clean = [];
    const seen = new Set();
    for (const rid of roadIds || []) {
      if (state.idToIdx.has(rid) && !seen.has(rid)) {
        seen.add(rid);
        clean.push(rid);
      }
    }
    state.selectedIds = clean;
    map.selectedSet = new Set(clean.map((id) => state.idToIdx.get(id)));
    map.primarySelectedIdx = clean.length > 0 ? state.idToIdx.get(clean[0]) : -1;
    map.draftPreview = null;
    map.requestRender();

    if (clean.length === 0) {
      state.selectedDetail = null;
      state.sameNameIds = [];
      $("inspectorDrawer").classList.add("hidden");
      renderRoadListSlice();
      requestAnimationFrame(updateBottomHudLayout);
      return;
    }

    const primaryId = (opts && opts.primaryId && seen.has(opts.primaryId)) ? opts.primaryId : clean[0];
    if (clean[0] !== primaryId) {
      state.selectedIds = [primaryId, ...clean.filter((x) => x !== primaryId)];
    }
    map.primarySelectedIdx = state.idToIdx.get(primaryId);

    $("inspectorDrawer").classList.remove("hidden");
    renderRoadListSlice();
    requestAnimationFrame(updateBottomHudLayout);

    // Populate immediately from client index so drawer opens in 0ms
    populateInspectorFast(primaryId);

    // Then fetch rich metadata (connected exits, street signs, elevation min/max)
    try {
      const detail = await reqJson(`./api/corridor/${encodeURIComponent(primaryId)}`);
      if (state.selectedIds[0] !== primaryId) return; // stale selection
      state.selectedDetail = detail;
      state.sameNameIds = detail.same_name_ids || [primaryId];
      populateInspectorRich(detail);
    } catch (err) {
      showToast(err.message || "加载路段详情失败", "error");
    }
  }

  function populateInspectorFast(primaryId) {
    const idx = state.idToIdx.get(primaryId);
    if (idx == null) return;
    const eff = getEffectiveRoad(idx);
    const orig = getOrigName(idx);
    const count = state.selectedIds.length;

    $("inspRoadId").textContent = count > 1 ? `${primaryId} 等 ${count} 段` : primaryId;
    $("inspTitleZh").textContent = eff.zh || "未命名路段";
    $("inspTitleEn").textContent = eff.en || "Unnamed Corridor";

    const badge = $("inspBadge");
    let bKind = "unnamed";
    let bText = "未命名";
    if (eff.hidden) { bKind = "hidden"; bText = "已移出路网"; }
    else if (eff.modified) { bKind = "modified"; bText = "已手动审定"; }
    else if (eff.origStatus === ORIG_DIRECT_SIGN) { bKind = "sign"; bText = "实景路牌"; }
    else if (eff.origStatus === ORIG_INHERITED) { bKind = "inherited"; bText = "沿线继承"; }
    else if (eff.origStatus === ORIG_PROPOSED) { bKind = "proposed"; bText = "智能建议"; }
    badge.className = "status-badge " + bKind;
    badge.textContent = bText;

    // Multi-select banner
    const multiBanner = $("multiSelectBanner");
    if (count > 1) {
      let totLen = 0;
      for (const rid of state.selectedIds) {
        const ri = state.idToIdx.get(rid);
        if (ri != null) totLen += map.lengthM[ri];
      }
      $("multiCountText").textContent = `已同时选中 ${count} 条路段（批量编辑）`;
      $("multiLenText").textContent = `合计长度 ${formatLength(totLen)}`;
      multiBanner.classList.remove("hidden");
    } else {
      multiBanner.classList.add("hidden");
    }

    // Inputs
    $("inputNameZh").value = eff.zh;
    $("inputNameEn").value = eff.en;
    $("inputNameZh").disabled = state.readonly;
    $("inputNameEn").disabled = state.readonly;
    $("btnSaveEdit").disabled = state.readonly;
    $("sinwooWarn").classList.add("hidden");

    // Hide/Restore button state
    const allHidden = state.selectedIds.every((rid) => Boolean(state.overrides[rid] && state.overrides[rid].hidden));
    const btnHide = $("btnToggleHide");
    btnHide.disabled = state.readonly;
    if (allHidden) {
      btnHide.className = "btn btn-emerald-soft";
      $("btnToggleHideLabel").textContent = count > 1 ? `恢复这 ${count} 条路段` : "恢复至路网";
    } else {
      btnHide.className = "btn btn-danger-soft";
      $("btnToggleHideLabel").textContent = count > 1 ? `隐藏 / 移出这 ${count} 条假路` : "隐藏 / 移出此假路";
    }

    // Reset button & orig diff note
    const anyModified = state.selectedIds.some((rid) => Boolean(state.overrides[rid]));
    $("btnResetOriginal").disabled = state.readonly || !anyModified;
    const diffNote = $("origDiffNote");
    if (eff.modified) {
      const origDisp = orig.zh ? `${orig.zh}${orig.en ? " (" + orig.en + ")" : ""}` : "（原为未命名）";
      diffNote.textContent = `原始识别路名：${origDisp}`;
      diffNote.classList.remove("hidden");
    } else {
      diffNote.classList.add("hidden");
    }

    // Same-name count computed instantly on client
    let sameCnt = 0;
    let sameSelectedCnt = 0;
    if (eff.zh) {
      const selIdSet = new Set(state.selectedIds);
      for (let i = 0; i < map.roadCount; i++) {
        if (getEffectiveRoad(i).zh === eff.zh) {
          sameCnt++;
          if (selIdSet.has(state.meta.ids[i])) sameSelectedCnt++;
        }
      }
    }
    const btnSame = $("btnSelectSameName");
    if (eff.zh && sameCnt > 1 && sameSelectedCnt === sameCnt) {
      btnSame.disabled = true;
      $("btnSelectSameNameLabel").textContent = `已全选同名路段 (${sameCnt} 段)`;
    } else if (eff.zh && sameCnt > 1) {
      btnSame.disabled = false;
      $("btnSelectSameNameLabel").textContent = `选中同名整条路 (${sameCnt} 段)`;
    } else {
      btnSame.disabled = true;
      $("btnSelectSameNameLabel").textContent = eff.zh ? "同名仅此 1 段" : "无路名可聚合";
    }

    // Fast metadata
    $("metaLength").textContent = formatLength(map.lengthM[idx]);
    $("metaWidth").textContent = `${map.widthM[idx].toFixed(1)} m`;
    $("metaElev").textContent = `约 Y ${map.yMean[idx]}`;
    const lyr = getLayer(map.flags[idx]);
    $("metaLayer").textContent = lyr === 2 ? "高架 / 桥梁" : (lyr === 0 ? "地下 / 隧道" : "地面");
    $("metaType").textContent = state.meta.gm_dict[state.meta.gm_idx[idx]] || "普通道路";
    $("metaCluster").textContent = state.meta.cl_dict[state.meta.cl_idx[idx]] || "—";
    $("metaOrigin").textContent = bText;
  }

  function populateInspectorRich(d) {
    $("metaLength").textContent = formatLength(d.length_m);
    $("metaWidth").textContent = d.width_max_m > d.width_mean_m + 1
      ? `均 ${d.width_mean_m} m（宽至 ${d.width_max_m} m）`
      : `${d.width_mean_m} m`;
    $("metaElev").textContent = d.y_min === d.y_max
      ? `Y ${d.y_min}`
      : `Y ${d.y_min} ~ ${d.y_max}（均 ${Math.round(d.y_mean)}）`;
    $("metaLayer").textContent = d.layer_label;
    $("metaType").textContent = d.road_type;
    $("metaPass").textContent = d.passability_label;
    $("metaCluster").textContent = d.cluster_label;
    $("metaOrigin").textContent = d.badge_label;

    const basisBox = $("metaBasisBox");
    if (d.naming_basis) {
      basisBox.textContent = `参考说明：${d.naming_basis}`;
      basisBox.classList.remove("hidden");
    } else {
      basisBox.classList.add("hidden");
    }

    // Connected Exits
    const exSec = $("exitsSection");
    const exList = $("exitsList");
    exList.innerHTML = "";
    if (d.connected_exits && d.connected_exits.length > 0) {
      for (const ex of d.connected_exits) {
        const chip = document.createElement("button");
        chip.type = "button";
        chip.className = "exit-chip";
        chip.textContent = `${ex.station_zh} ${ex.exit_code} 口 · ${Math.round(ex.dist_m)}m`;
        chip.addEventListener("click", () => {
          jumpToCoord(ex.x, ex.z, `${ex.station_zh} ${ex.exit_code} 口`, 1.4);
        });
        exList.appendChild(chip);
      }
      exSec.classList.remove("hidden");
    } else {
      exSec.classList.add("hidden");
    }

    // Real Street Signs
    const sgSec = $("signsSection");
    const sgList = $("signsList");
    sgList.innerHTML = "";
    if (d.sign_evidence && d.sign_evidence.length > 0) {
      for (const sg of d.sign_evidence) {
        const card = document.createElement("div");
        card.className = "sign-card";
        card.innerHTML = `
          <div class="sign-card-meta">
            <span>距路段 ${sg.dist_m} 米</span>
            <span>(${sg.x}, ${sg.y}, ${sg.z})</span>
          </div>
          <div class="sign-card-text">${escapeHtml(sg.text)}</div>
        `;
        card.style.cursor = "pointer";
        card.title = "点击定位此路牌位置";
        card.addEventListener("click", () => {
          jumpToCoord(sg.x, sg.z, `路牌 (${sg.x}, ${sg.z})`, 1.5);
        });
        sgList.appendChild(card);
      }
      sgSec.classList.remove("hidden");
    } else {
      sgSec.classList.add("hidden");
    }
  }

  // ------------------------------------------------------------------
  // Persisted Edits + Undo / Redo Stack
  // ------------------------------------------------------------------
  function captureOverrideSnapshots(ids) {
    return ids.map((id) => ({
      id,
      override: state.overrides[id] ? { ...state.overrides[id] } : null,
    }));
  }

  function applyChangedMapLocally(changed) {
    for (const [rid, ov] of Object.entries(changed || {})) {
      if (ov === null) {
        delete state.overrides[rid];
      } else {
        state.overrides[rid] = ov;
      }
    }
  }

  async function commitEditItems(items, actionLabel) {
    if (state.readonly) {
      showToast("当前处于只读浏览模式，无法修改数据", "error");
      return;
    }
    const ids = items.map((it) => it.id);
    const before = captureOverrideSnapshots(ids);

    const res = await reqJson("./api/overrides", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ items }),
    });
    applyChangedMapLocally(res.changed);
    state.summary = res.summary || state.summary;

    const after = captureOverrideSnapshots(ids);
    state.undoStack.push({ label: actionLabel, before, after });
    if (state.undoStack.length > 50) state.undoStack.shift();
    state.redoStack = [];
    saveHistoryToStorage();

    map.draftPreview = null;
    updatePendingCounters();
    updateHistoryButtons();
    map.requestRender();
    refreshRoadList();
    if (state.selectedIds.length > 0) {
      populateInspectorFast(state.selectedIds[0]);
    }
    showToast(actionLabel, "success");
  }

  async function saveCurrentInspectorForm() {
    if (state.selectedIds.length === 0) return;
    if (!ensureEditAccess(() => saveCurrentInspectorForm())) return;
    const zh = $("inputNameZh").value.trim();
    const en = $("inputNameEn").value.trim();
    if (en.toLowerCase().includes("heart lake")) {
      $("sinwooWarn").classList.remove("hidden");
      showToast("“心湖”官方英文译名为 Sinwoo，请修改后再保存", "error");
      return;
    }
    const items = state.selectedIds.map((id) => ({
      id,
      name_zh: zh,
      name_en: en,
    }));
    const n = items.length;
    const label = n > 1
      ? `已批量保存 ${n} 条路段路名：${zh || "未命名"}`
      : `已保存路名：${zh || "未命名"}`;
    try {
      await commitEditItems(items, label);
    } catch (err) {
      if (err && err.status === 401) {
        openAuthModal(() => saveCurrentInspectorForm());
        return;
      }
      showToast(err.message || "保存失败", "error");
    }
  }

  async function toggleHideSelected() {
    if (state.selectedIds.length === 0) return;
    if (!ensureEditAccess(() => toggleHideSelected())) return;
    const allHidden = state.selectedIds.every((rid) => Boolean(state.overrides[rid] && state.overrides[rid].hidden));
    const nextHidden = !allHidden;
    const items = state.selectedIds.map((id) => ({ id, hidden: nextHidden }));
    const n = items.length;
    const label = nextHidden
      ? (n > 1 ? `已移出 ${n} 条假路` : "已将此路段移出路网")
      : (n > 1 ? `已恢复 ${n} 条路段显示` : "已恢复此路段显示");
    try {
      await commitEditItems(items, label);
      if (nextHidden && !map.showHidden) {
        // Keep selection visible or inform clearly
        showToast(`${label}（可开启“显示已隐藏”查看）`, "success");
      }
    } catch (err) {
      if (err && err.status === 401) {
        openAuthModal(() => toggleHideSelected());
        return;
      }
      showToast(err.message || "操作失败", "error");
    }
  }

  async function resetSelectedToOriginal() {
    if (state.selectedIds.length === 0 || state.readonly) return;
    if (!ensureEditAccess(() => resetSelectedToOriginal())) return;
    const ids = [...state.selectedIds];
    const before = captureOverrideSnapshots(ids);
    try {
      const res = await reqJson("./api/overrides/reset", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ids }),
      });
      applyChangedMapLocally(res.changed);
      state.summary = res.summary || state.summary;
      const after = captureOverrideSnapshots(ids);
      state.undoStack.push({ label: `恢复 ${ids.length} 条路段默认状态`, before, after });
      if (state.undoStack.length > 50) state.undoStack.shift();
      state.redoStack = [];
      saveHistoryToStorage();

      map.draftPreview = null;
      updatePendingCounters();
      updateHistoryButtons();
      map.requestRender();
      refreshRoadList();
      populateInspectorFast(state.selectedIds[0]);
      showToast(ids.length > 1 ? `已将 ${ids.length} 条路段恢复为默认路名` : "已恢复原始路名", "success");
    } catch (err) {
      if (err && err.status === 401) {
        openAuthModal(() => resetSelectedToOriginal());
        return;
      }
      showToast(err.message || "恢复默认失败", "error");
    }
  }

  async function performUndo() {
    if (!canEditNow() || state.undoStack.length === 0) return;
    const entry = state.undoStack.pop();
    try {
      const res = await reqJson("./api/overrides/snapshot", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ items: entry.before }),
      });
      applyChangedMapLocally(res.changed);
      state.summary = res.summary || state.summary;
      state.redoStack.push(entry);
      saveHistoryToStorage();
      updatePendingCounters();
      updateHistoryButtons();
      map.requestRender();
      refreshRoadList();
      if (state.selectedIds.length > 0) populateInspectorFast(state.selectedIds[0]);
      showToast(`已撤销：${entry.label}`);
    } catch (err) {
      state.undoStack.push(entry);
      showToast(err.message || "撤销失败", "error");
    }
  }

  async function performRedo() {
    if (!canEditNow() || state.redoStack.length === 0) return;
    const entry = state.redoStack.pop();
    try {
      const res = await reqJson("./api/overrides/snapshot", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ items: entry.after }),
      });
      applyChangedMapLocally(res.changed);
      state.summary = res.summary || state.summary;
      state.undoStack.push(entry);
      saveHistoryToStorage();
      updatePendingCounters();
      updateHistoryButtons();
      map.requestRender();
      refreshRoadList();
      if (state.selectedIds.length > 0) populateInspectorFast(state.selectedIds[0]);
      showToast(`已重做：${entry.label}`);
    } catch (err) {
      state.redoStack.push(entry);
      showToast(err.message || "重做失败", "error");
    }
  }

  // ------------------------------------------------------------------
  // Same-Name & Connected Adjacent Selection
  // ------------------------------------------------------------------
  async function selectAllSameName() {
    if (state.selectedIds.length === 0) return;
    const primaryId = state.selectedIds[0];
    const idx = state.idToIdx.get(primaryId);
    if (idx == null) return;
    const targetZh = getEffectiveRoad(idx).zh;
    if (!targetZh) {
      showToast("该路段暂无路名，可改用“选中连通相邻段”");
      return;
    }
    const matched = [];
    let minX = Infinity, minZ = Infinity, maxX = -Infinity, maxZ = -Infinity;
    for (let i = 0; i < map.roadCount; i++) {
      if (getEffectiveRoad(i).zh === targetZh) {
        matched.push(state.meta.ids[i]);
        if (map.minX[i] < minX) minX = map.minX[i];
        if (map.minZ[i] < minZ) minZ = map.minZ[i];
        if (map.maxX[i] > maxX) maxX = map.maxX[i];
        if (map.maxZ[i] > maxZ) maxZ = map.maxZ[i];
      }
    }
    if (matched.length > 0) {
      await selectCorridors(matched, { primaryId });
      map.fitBounds([minX, minZ, maxX, maxZ], 100);
      showToast(`已选中「${targetZh}」全线共 ${matched.length} 段`);
    }
  }

  async function selectConnectedAdjacent() {
    if (state.selectedIds.length === 0) return;
    const primaryId = state.selectedIds[0];
    const idx = state.idToIdx.get(primaryId);
    const targetZh = idx != null ? getEffectiveRoad(idx).zh : "";
    try {
      const res = await reqJson(`./api/corridor/${encodeURIComponent(primaryId)}/connected?mode=adjacent`);
      const ids = res.ids || [primaryId];
      if (ids.length <= 1) {
        if (targetZh && state.selectedIds.length > 1) {
          showToast("同层首尾相连仅此 1 段（已保留当前批量选择；跨层或非连续段请使用「选中同名整条路」）");
          return;
        }
        if (targetZh) {
          showToast("同层首尾相连仅此 1 段（其余同名路段位于不同空间层次或非首尾相接，可点「选中同名整条路」）");
        } else {
          showToast("该路段周围暂无同层首尾相连的未命名相邻段");
        }
        return;
      }
      await selectCorridors(ids, { primaryId });
      showToast(`已选中首尾相连的同层路段共 ${ids.length} 段`);
    } catch (err) {
      showToast(err.message || "查找相连路段失败", "error");
    }
  }

  // ------------------------------------------------------------------
  // Local Compile & Guarded Live Server Publish Modals
  // ------------------------------------------------------------------
  function stopJobWatch() {
    if (state.jobTimer) {
      clearInterval(state.jobTimer);
      state.jobTimer = null;
    }
  }

  async function openCompileDialog() {
    if (!ensureEditAccess(() => openCompileDialog())) return;
    try {
      const ovResp = await reqJson("./api/overrides");
      state.summary = ovResp.summary || state.summary;
    } catch (_) {
      // Keep local summary
    }
    const s = state.summary || {};
    $("cmpStatTotal").textContent = String(s.total || 0);
    $("cmpStatRenamed").textContent = String(s.renamed || 0);
    $("cmpStatHidden").textContent = String(s.hidden || 0);

    $("compileConfirmView").classList.remove("hidden");
    $("compileProgressView").classList.add("hidden");
    $("btnCancelCompile").classList.remove("hidden");
    $("btnCancelCompile").disabled = false;
    $("btnStartCompile").classList.remove("hidden");
    $("btnStartCompile").disabled = false;
    $("btnCompileDoneClose").classList.add("hidden");
    $("btnCompileDoneClose").disabled = true;
    $("compileModal").classList.remove("hidden");
  }

  async function startConfirmedCompile() {
    if (state.readonly) return;
    $("compileConfirmView").classList.add("hidden");
    $("compileProgressView").classList.remove("hidden");
    $("btnCancelCompile").classList.add("hidden");
    $("btnStartCompile").classList.add("hidden");
    $("btnCompileDoneClose").classList.remove("hidden");
    $("btnCompileDoneClose").disabled = true;

    $("compileStageText").textContent = "正在启动本地路网更新任务…";
    $("compileProgressFill").style.width = "6%";
    $("compilePercent").textContent = "6%";
    $("compileElapsed").textContent = "已耗时 0.0 秒";
    $("compileResultBox").classList.add("hidden");
    $("compileErrorBox").classList.add("hidden");

    try {
      const job = await reqJson("./api/compile", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: "{}",
      });
      watchJob(job.id, "compile");
    } catch (err) {
      $("compileStageText").textContent = "更新未能启动";
      $("compileErrorBox").textContent = err.message || "启动失败";
      $("compileErrorBox").classList.remove("hidden");
      $("btnCompileDoneClose").disabled = false;
    }
  }

  async function openPublishDialog() {
    if (!ensureEditAccess(() => openPublishDialog())) return;
    try {
      const ovResp = await reqJson("./api/overrides");
      state.summary = ovResp.summary || state.summary;
    } catch (_) {
      // Keep local summary
    }
    const s = state.summary;
    $("pubStatTotal").textContent = String(s.total || 0);
    $("pubStatRenamed").textContent = String(s.renamed || 0);
    $("pubStatHidden").textContent = String(s.hidden || 0);

    const listEl = $("publishPreviewList");
    listEl.innerHTML = "";
    if (!s.preview || s.preview.length === 0) {
      listEl.innerHTML = `<div style="padding:12px;text-align:center;color:#64748b;">当前暂无新增路名修改，若继续同步将重新打包并热更新默认路网。</div>`;
    } else {
      for (const item of s.preview) {
        const row = document.createElement("div");
        row.className = "pub-row";
        const cntSuffix = item.count && item.count > 1 ? ` · × ${item.count} 段` : "";
        if (item.hidden) {
          row.innerHTML = `
            <span><strong>${escapeHtml(item.orig_zh || item.id)}</strong>${escapeHtml(cntSuffix || (" (" + item.id + ")"))}</span>
            <span class="pub-row-tag hid">移出路网</span>
          `;
        } else {
          row.innerHTML = `
            <span>${escapeHtml(item.orig_zh || "未命名")} → <strong>${escapeHtml(item.name_zh || "未命名")}</strong>${escapeHtml(cntSuffix)}</span>
            <span class="pub-row-tag ren">已审定</span>
          `;
        }
        listEl.appendChild(row);
      }
    }

    $("publishConfirmView").classList.remove("hidden");
    $("publishProgressView").classList.add("hidden");
    $("chkConfirmPublish").checked = false;
    $("btnConfirmPublish").disabled = true;
    $("btnConfirmPublish").classList.remove("hidden");
    $("btnCancelPublish").textContent = "取消";
    $("btnCancelPublish").disabled = false;
    $("publishModal").classList.remove("hidden");
  }

  async function executePublish() {
    if (!$("chkConfirmPublish").checked) return;
    $("publishConfirmView").classList.add("hidden");
    $("publishProgressView").classList.remove("hidden");
    $("btnConfirmPublish").classList.add("hidden");
    $("btnCancelPublish").disabled = true;
    $("publishStageText").textContent = "正在创建备份并启动同步任务…";
    $("publishProgressFill").style.width = "6%";
    $("publishPercent").textContent = "6%";
    $("publishElapsed").textContent = "已耗时 0.0 秒";
    $("publishResultBox").classList.add("hidden");
    $("publishErrorBox").classList.add("hidden");

    try {
      const job = await reqJson("./api/publish", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ confirm: true }),
      });
      watchJob(job.id, "publish");
    } catch (err) {
      $("publishStageText").textContent = "同步未能启动";
      $("publishErrorBox").textContent = err.message || "同步失败";
      $("publishErrorBox").classList.remove("hidden");
      $("btnCancelPublish").textContent = "关闭";
      $("btnCancelPublish").disabled = false;
    }
  }

  function watchJob(jobId, mode) {
    stopJobWatch();
    const isPub = mode === "publish";
    const stageEl = $(isPub ? "publishStageText" : "compileStageText");
    const fillEl = $(isPub ? "publishProgressFill" : "compileProgressFill");
    const pctEl = $(isPub ? "publishPercent" : "compilePercent");
    const elapEl = $(isPub ? "publishElapsed" : "compileElapsed");
    const resEl = $(isPub ? "publishResultBox" : "compileResultBox");
    const errEl = $(isPub ? "publishErrorBox" : "compileErrorBox");
    const closeBtn = $(isPub ? "btnCancelPublish" : "btnCompileDoneClose");

    const check = async () => {
      try {
        const job = await reqJson(`./api/jobs/${encodeURIComponent(jobId)}`);
        stageEl.textContent = job.stage || "处理中…";
        fillEl.style.width = `${job.progress || 0}%`;
        pctEl.textContent = `${job.progress || 0}%`;
        elapEl.textContent = `已耗时 ${(job.elapsed_sec || 0).toFixed(1)} 秒`;

        if (job.status === "done") {
          stopJobWatch();
          const r = job.result || {};
          resEl.innerHTML = `
            <div><strong>${isPub ? "线上服务器热更新完成！" : "本地导航图谱更新完成！"}</strong></div>
            <div>生效路网路段：${(r.total_edges || 0).toLocaleString()} 条 · 关联出入口：${(r.total_exits || 0).toLocaleString()} 处</div>
            <div>本次应用改名：${r.renamed_count || 0} 条 · 已移出假路：${r.hidden_corridors || 0} 条</div>
            <div>图谱体积：${r.file_size_kb || 0} KB · 总耗时 ${r.compile_sec || job.elapsed_sec || 0} 秒</div>
          `;
          resEl.classList.remove("hidden");
          closeBtn.disabled = false;
          if (isPub) closeBtn.textContent = "完成";
          showToast(isPub ? "已成功热更新至线上游戏服" : "本地路网图谱更新完成", "success");
        } else if (job.status === "error") {
          stopJobWatch();
          errEl.textContent = job.error || "执行过程中出现错误";
          errEl.classList.remove("hidden");
          closeBtn.disabled = false;
          if (isPub) closeBtn.textContent = "关闭";
        }
      } catch (err) {
        stopJobWatch();
        errEl.textContent = err.message || "无法获取任务状态";
        errEl.classList.remove("hidden");
        closeBtn.disabled = false;
      }
    };

    state.jobTimer = setInterval(check, 650);
    check();
  }

  // ------------------------------------------------------------------
  // Event Wiring & Keyboard Shortcuts
  // ------------------------------------------------------------------
  function bindUI() {
    // Sidebar collapse
    $("btnToggleSidebar").addEventListener("click", () => {
      $("leftSidebar").classList.toggle("collapsed");
      setTimeout(() => map.resize(), 220);
    });

    // Search input
    const searchInput = $("searchInput");
    searchInput.addEventListener("input", () => {
      state.query = searchInput.value;
      const hasVal = state.query.length > 0;
      $("btnClearSearch").classList.toggle("hidden", !hasVal);
      $("searchKbdHint").classList.toggle("hidden", hasVal);
      clearTimeout(searchDebounce);
      searchDebounce = setTimeout(refreshRoadList, 90);
    });

    searchInput.addEventListener("keydown", (e) => {
      if (e.key === "Enter") {
        clearTimeout(searchDebounce);
        state.query = searchInput.value;
        const cm = COORD_RE.exec(searchInput.value.trim());
        if (cm) {
          e.preventDefault();
          jumpToCoord(Math.round(parseFloat(cm[1])), Math.round(parseFloat(cm[2])));
          return;
        }
        refreshRoadList();
        if (state.renderedItems.length > 0) {
          e.preventDefault();
          const first = state.renderedItems[0];
          map.fitBounds(first.bbox, 110);
          selectCorridors(first.ids, { primaryId: first.ids[0] });
        }
      }
    });

    $("btnClearSearch").addEventListener("click", () => {
      searchInput.value = "";
      state.query = "";
      $("btnClearSearch").classList.add("hidden");
      $("searchKbdHint").classList.remove("hidden");
      refreshRoadList();
      searchInput.focus();
    });

    // Filter pills
    $("filterPills").addEventListener("click", (e) => {
      const btn = e.target.closest(".pill");
      if (!btn) return;
      const flt = btn.dataset.filter;
      state.filter = flt;
      map.activeFilter = flt;
      $("filterPills").querySelectorAll(".pill").forEach((p) => p.classList.toggle("active", p === btn));
      if (flt === "hidden" && !map.showHidden) {
        map.showHidden = true;
        $("btnLayerHidden").classList.add("active");
      }
      map.requestRender();
      refreshRoadList();
    });

    $("chkViewportOnly").addEventListener("change", (e) => {
      state.viewportOnly = Boolean(e.target.checked);
      refreshRoadList();
    });

    $("btnLoadMore").addEventListener("click", () => {
      state.renderLimit += 100;
      renderRoadListSlice();
    });

    // Pending badge jumps to "已修改" filter
    $("pendingBadge").addEventListener("click", () => {
      $("leftSidebar").classList.remove("collapsed");
      state.filter = "modified";
      map.activeFilter = "modified";
      $("filterPills").querySelectorAll(".pill").forEach((p) => p.classList.toggle("active", p.dataset.filter === "modified"));
      map.requestRender();
      refreshRoadList();
      setTimeout(() => map.resize(), 220);
    });

    // Layer controls
    $("btnLayerTransit").addEventListener("click", (e) => {
      map.showTransit = !map.showTransit;
      e.currentTarget.classList.toggle("active", map.showTransit);
      map.requestRender();
    });

    $("btnLayerLabels").addEventListener("click", (e) => {
      map.showLabels = !map.showLabels;
      e.currentTarget.classList.toggle("active", map.showLabels);
      map.requestRender();
    });

    $("btnLayerTerrain").addEventListener("click", (e) => {
      map.showTerrain = !map.showTerrain;
      e.currentTarget.classList.toggle("active", map.showTerrain);
      if (map.showTerrain && map.basemaps.length === 0) {
        showToast("当前工作区暂无可用地形底图");
      }
      map.requestRender();
    });

    $("btnLayerHidden").addEventListener("click", (e) => {
      map.showHidden = !map.showHidden;
      e.currentTarget.classList.toggle("active", map.showHidden);
      map.requestRender();
    });

    $("btnToggleTheme").addEventListener("click", (e) => {
      map.darkMode = !map.darkMode;
      $("mapStage").classList.toggle("dark-map", map.darkMode);
      e.currentTarget.classList.toggle("active", map.darkMode);
      $("themeIcon").textContent = map.darkMode ? "☀" : "☾";
      $("themeLabel").textContent = map.darkMode ? "浅色地图" : "深色地图";
      map.requestRender();
    });

    $("btnLegend").addEventListener("click", () => {
      $("legendPopover").classList.toggle("hidden");
    });
    $("btnCloseLegend").addEventListener("click", () => {
      $("legendPopover").classList.add("hidden");
    });

    // Zoom & Fit buttons
    $("btnZoomIn").addEventListener("click", () => map.zoomBy(1.45));
    $("btnZoomOut").addEventListener("click", () => map.zoomBy(1 / 1.45));
    $("btnFitWorld").addEventListener("click", () => {
      $("regionBar").querySelectorAll(".region-chip").forEach((b) => b.classList.remove("active"));
      map.fitBounds(map.worldBbox, 60);
    });
    $("btnClearPin").addEventListener("click", clearPin);

    // Inspector interactions
    $("btnCloseInspector").addEventListener("click", () => selectCorridors([]));
    $("btnKeepPrimaryOnly").addEventListener("click", () => {
      if (state.selectedIds.length > 0) selectCorridors([state.selectedIds[0]]);
    });
    $("btnSelectSameName").addEventListener("click", selectAllSameName);
    $("btnSelectAdjacent").addEventListener("click", selectConnectedAdjacent);

    const onDraftInput = () => {
      const zh = $("inputNameZh").value.trim();
      const en = $("inputNameEn").value.trim();
      $("sinwooWarn").classList.toggle("hidden", !en.toLowerCase().includes("heart lake"));
      $("inspTitleZh").textContent = zh || "未命名路段";
      $("inspTitleEn").textContent = en || "Unnamed Corridor";
      map.draftPreview = { zh, en };
      map.requestRender();
    };
    $("inputNameZh").addEventListener("input", onDraftInput);
    $("inputNameEn").addEventListener("input", onDraftInput);

    $("editForm").addEventListener("submit", (e) => {
      e.preventDefault();
      saveCurrentInspectorForm();
    });
    $("btnToggleHide").addEventListener("click", toggleHideSelected);
    $("btnResetOriginal").addEventListener("click", resetSelectedToOriginal);

    // Undo / Redo / Compile / Publish
    $("btnUndo").addEventListener("click", performUndo);
    $("btnRedo").addEventListener("click", performRedo);
    $("btnCompile").addEventListener("click", openCompileDialog);
    $("btnStartCompile").addEventListener("click", startConfirmedCompile);
    $("btnPublish").addEventListener("click", openPublishDialog);

    // Compile Modal close
    const closeCompile = () => {
      const inProgress = !$("compileProgressView").classList.contains("hidden");
      if (!inProgress || !$("btnCompileDoneClose").disabled) {
        stopJobWatch();
        $("compileModal").classList.add("hidden");
      }
    };
    $("btnCancelCompile").addEventListener("click", closeCompile);
    $("btnCompileDoneClose").addEventListener("click", closeCompile);
    $("btnCloseCompileModal").addEventListener("click", closeCompile);

    // Publish Modal controls
    $("chkConfirmPublish").addEventListener("change", (e) => {
      $("btnConfirmPublish").disabled = !e.target.checked;
    });
    $("btnConfirmPublish").addEventListener("click", executePublish);
    const closePublish = () => {
      if (!$("btnCancelPublish").disabled) {
        stopJobWatch();
        $("publishModal").classList.add("hidden");
      }
    };
    $("btnCancelPublish").addEventListener("click", closePublish);
    $("btnClosePublishModal").addEventListener("click", closePublish);

    // Passcode auth modal & lock toggle
    $("btnAuthToggle").addEventListener("click", () => {
      if (state.authenticated) {
        lockEditingSession();
      } else {
        openAuthModal();
      }
    });
    $("authInlineHint").addEventListener("click", () => openAuthModal());
    $("authForm").addEventListener("submit", submitPasscodeForm);
    $("btnCancelAuth").addEventListener("click", closeAuthModal);
    $("btnCloseAuthModal").addEventListener("click", closeAuthModal);

    // Global keyboard shortcuts
    window.addEventListener("keydown", (e) => {
      const activeEl = document.activeElement;
      const tag = (activeEl && activeEl.tagName || "").toLowerCase();
      const isTyping = tag === "input" || tag === "textarea";
      const isInspectorCleanInput =
        (activeEl === $("inputNameZh") || activeEl === $("inputNameEn")) && !map.draftPreview;

      if ((e.ctrlKey || e.metaKey) && !e.altKey) {
        const k = e.key.toLowerCase();
        if (k === "z" && !e.shiftKey && (!isTyping || isInspectorCleanInput)) {
          e.preventDefault();
          performUndo();
          return;
        }
        if ((k === "y" || (k === "z" && e.shiftKey)) && (!isTyping || isInspectorCleanInput)) {
          e.preventDefault();
          performRedo();
          return;
        }
      }

      if (e.key === "Escape") {
        if (!$("authModal").classList.contains("hidden")) {
          closeAuthModal();
          return;
        }
        if (!$("publishModal").classList.contains("hidden")) {
          closePublish();
          return;
        }
        if (!$("compileModal").classList.contains("hidden")) {
          closeCompile();
          return;
        }
        if (!$("legendPopover").classList.contains("hidden")) {
          $("legendPopover").classList.add("hidden");
          return;
        }
        if (isTyping) {
          document.activeElement.blur();
          return;
        }
        if (state.selectedIds.length > 0) {
          selectCorridors([]);
        } else if (map.pin) {
          clearPin();
        }
        return;
      }

      if (!isTyping && e.key === "/") {
        e.preventDefault();
        $("leftSidebar").classList.remove("collapsed");
        $("searchInput").focus();
        $("searchInput").select();
        return;
      }

      if (!isTyping && (e.key === "h" || e.key === "H") && state.selectedIds.length > 0) {
        e.preventDefault();
        toggleHideSelected();
      }
    });

    window.addEventListener("resize", () => map && map.resize());
  }

  // ------------------------------------------------------------------
  // Bootstrap Initialization
  // ------------------------------------------------------------------
  async function init() {
    map = new window.RoadMapEngine($("mapCanvas"), {
      onCursorMove(wx, wz) {
        state.pointerOnCanvas = true;
        setCoordHud(wx, wz, true);
      },
      onCursorLeave() {
        state.pointerOnCanvas = false;
        if (map) setCoordHud(map.cx, map.cz, false);
      },
      onViewChange(_bbox, zoom) {
        updateScaleBar(zoom);
        if (!state.pointerOnCanvas && map) {
          setCoordHud(map.cx, map.cz, false);
        }
        updateBottomHudLayout();
        if (state.viewportOnly) {
          clearTimeout(viewDebounce);
          viewDebounce = setTimeout(refreshRoadList, 140);
        }
      },
      onHover(idx, sx, sy) {
        const tt = $("hoverTooltip");
        if (idx < 0 || !state.meta) {
          tt.classList.add("hidden");
          return;
        }
        const eff = getEffectiveRoad(idx);
        const typeLbl = state.meta.gm_dict[state.meta.gm_idx[idx]] || "路段";
        const lenStr = formatLength(map.lengthM[idx]);
        const title = eff.zh || `未命名 (${eff.id})`;
        const extra = eff.hidden ? " · 已移出" : (eff.modified ? " · 已审定" : "");
        tt.innerHTML = `
          <div class="tt-zh">${escapeHtml(title)}</div>
          <div class="tt-sub">${escapeHtml(typeLbl)} · ${lenStr}${extra}</div>
        `;
        tt.style.left = Math.min(map.cssW - 220, sx + 14) + "px";
        tt.style.top = Math.max(12, sy - 46) + "px";
        tt.classList.remove("hidden");
      },
      onClick(idx, ev) {
        if (idx < 0) {
          if (!ev.shiftKey) selectCorridors([]);
          return;
        }
        const rid = state.meta.ids[idx];
        if (ev.shiftKey && state.selectedIds.length > 0) {
          if (state.selectedIds.includes(rid)) {
            const next = state.selectedIds.filter((x) => x !== rid);
            selectCorridors(next);
          } else {
            selectCorridors([...state.selectedIds, rid], { primaryId: state.selectedIds[0] });
          }
        } else {
          selectCorridors([rid], { primaryId: rid });
        }
      },
    });

    map.getRoadState = (idx) => getEffectiveRoad(idx);
    bindUI();

    try {
      state.passcode = loadStoredPasscode();
      $("loadingSub").textContent = "正在加载全服路网与轨道参考数据…";
      const [boot, geomResp, meta, transit] = await Promise.all([
        reqJson("./api/bootstrap"),
        fetch("./api/geometry.bin", { credentials: "same-origin" }),
        reqJson("./api/meta.json"),
        reqJson("./api/transit.json"),
      ]);
      const geomBuf = await geomResp.arrayBuffer();

      state.bootstrap = boot;
      state.readonly = Boolean(boot.readonly);
      state.authRequired = Boolean(boot.auth_required);
      state.authenticated = boot.auth_required ? Boolean(boot.authenticated) : true;
      if (state.authRequired && !state.authenticated && state.passcode) {
        state.passcode = "";
        saveStoredPasscode("");
      }
      state.meta = meta;
      state.transit = transit;
      state.overrides = boot.overrides || {};
      state.summary = boot.summary || state.summary;

      for (let i = 0; i < meta.ids.length; i++) {
        state.idToIdx.set(meta.ids[i], i);
      }

      // Pre-index stations for instant search
      state.stationSearchIdx = (transit.stations || []).map((st) => ({
        zh: st[0] || "",
        en: st[1] || "",
        x: st[2],
        z: st[3],
        color: st[4] || "#2563eb",
        mode: st[5] || "metro",
        zhLo: (st[0] || "").toLowerCase(),
        enLo: (st[1] || "").toLowerCase(),
        py: getPinyin(st[0] || ""),
      }));

      map.worldBbox = meta.world_bbox || boot.world_bbox || map.worldBbox;
      map.loadGeometryBuffer(geomBuf);
      map.setTransitData(transit);
      map.setBasemaps(boot.basemaps || []);

      if (state.readonly) {
        $("readonlyBadge").classList.remove("hidden");
        $("btnCompile").disabled = true;
        $("btnPublish").disabled = true;
      }
      updateAuthUI();

      renderRegionBar(boot.regions || []);
      loadHistoryFromStorage();
      updatePendingCounters();
      updateHistoryButtons();

      // Land cleanly on 树园都会 core where road network & transit lines shine immediately
      const home = (boot.regions && boot.regions[0]) || { x: 36, z: -178, zoom: 0.85 };
      map.flyTo(home.x, home.z, 0.72, 0);
      setCoordHud(home.x, home.z, false);
      updateScaleBar(map.zoom);
      updateBottomHudLayout();

      refreshRoadList();

      const ov = $("loadingOverlay");
      ov.style.opacity = "0";
      setTimeout(() => ov.classList.add("hidden"), 250);
    } catch (err) {
      $("loadingSub").textContent = err.message || "载入失败，请刷新页面重试";
    }
  }

  document.addEventListener("DOMContentLoaded", init);
})();
