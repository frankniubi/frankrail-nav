/* High-Performance HTML5 Canvas 2D Cartographic Map Engine (35k+ corridors at 60 FPS) */
(function (global) {
  "use strict";

  const STYLE_HIGHWAY = 0;
  const STYLE_ARTERIAL = 1;
  const STYLE_BRIDGE = 2;
  const STYLE_TUNNEL = 3;
  const STYLE_RAMP = 4;
  const STYLE_LOCAL = 5;
  const STYLE_PEDESTRIAN = 6;
  const STYLE_FROGLIGHT = 7;
  const STYLE_CANAL = 8;

  const GRID_CELL = 128; // World meters per spatial hash bucket

  const LIGHT_THEME = {
    bg: "#f4f3ec",
    gridMajor: "rgba(180, 177, 164, 0.42)",
    gridMinor: "rgba(202, 199, 187, 0.24)",
    gridText: "rgba(100, 116, 139, 0.65)",
    canalEdge: "#0284c7",
    canalCore: "#7dd3fc",
    tunnelCase: "#64748b",
    tunnelCore: "#cbd5e1",
    pedLine: "#10b981",
    frogLine: "#d97706",
    localCase: "#cbd5e1",
    localCore: "#ffffff",
    rampCase: "#d97706",
    rampCore: "#fef3c7",
    arterialCase: "#94a3b8",
    arterialCore: "#ffffff",
    highwayCase: "#b45309",
    highwayCore: "#fbbf24",
    bridgeCase: "#0284c7",
    bridgeCore: "#fef3c7",
    hiddenLine: "rgba(239, 68, 68, 0.72)",
    modifiedHalo: "rgba(16, 185, 129, 0.48)",
    hoverHalo: "rgba(14, 165, 233, 0.55)",
    selectHalo: "rgba(37, 99, 235, 0.35)",
    selectCore: "#2563eb",
    labelText: "#0f172a",
    labelSub: "#475569",
    labelHalo: "rgba(255, 255, 255, 0.94)",
    labelModText: "#065f46",
    stationFill: "#ffffff",
    stationText: "#1e293b",
    stationHalo: "rgba(244, 243, 236, 0.95)",
    transitAlpha: 0.46,
  };

  const DARK_THEME = {
    bg: "#121822",
    gridMajor: "rgba(71, 85, 105, 0.34)",
    gridMinor: "rgba(51, 65, 85, 0.22)",
    gridText: "rgba(148, 163, 184, 0.55)",
    canalEdge: "#0369a1",
    canalCore: "#38bdf8",
    tunnelCase: "#475569",
    tunnelCore: "#64748b",
    pedLine: "#34d399",
    frogLine: "#f59e0b",
    localCase: "#1e293b",
    localCore: "#475569",
    rampCase: "#92400e",
    rampCore: "#d97706",
    arterialCase: "#334155",
    arterialCore: "#94a3b8",
    highwayCase: "#92400e",
    highwayCore: "#f59e0b",
    bridgeCase: "#0369a1",
    bridgeCore: "#fde68a",
    hiddenLine: "rgba(248, 113, 113, 0.78)",
    modifiedHalo: "rgba(52, 211, 153, 0.52)",
    hoverHalo: "rgba(56, 189, 248, 0.65)",
    selectHalo: "rgba(96, 165, 250, 0.45)",
    selectCore: "#60a5fa",
    labelText: "#f1f5f9",
    labelSub: "#cbd5e1",
    labelHalo: "rgba(15, 23, 42, 0.92)",
    labelModText: "#6ee7b7",
    stationFill: "#0f172a",
    stationText: "#e2e8f0",
    stationHalo: "rgba(18, 24, 34, 0.92)",
    transitAlpha: 0.62,
  };

  function hashKey(gx, gz) {
    return (gx + 32768) * 65536 + (gz + 32768);
  }

  class RoadMapEngine {
    constructor(canvas, callbacks) {
      this.canvas = canvas;
      this.ctx = canvas.getContext("2d");
      this.cb = callbacks || {};

      // Viewport camera in world coordinates (Minecraft X = East, Z = South)
      this.cx = 36;
      this.cz = -178;
      this.zoom = 0.55; // screen pixels per world meter (block)
      this.minZoom = 0.025;
      this.maxZoom = 12.0;

      this.cssW = 800;
      this.cssH = 600;
      this.dpr = Math.min(window.devicePixelRatio || 1, 2);

      // Decoded geometry typed arrays
      this.roadCount = 0;
      this.ptOffset = null;
      this.ptCount = null;
      this.flags = null;
      this.minX = null;
      this.minZ = null;
      this.maxX = null;
      this.maxZ = null;
      this.lengthM = null;
      this.widthM = null;
      this.yMean = null;
      this.segCount = null;
      this.coords = null; // Int32Array [x0, z0, x1, z1, ...]
      this.midX = null;
      this.midZ = null;
      this.worldBbox = [-6700, -13600, 13600, 4850];

      // Spatial index: Map<cellHash, Int32Array | number[]>
      this.grid = new Map();
      this._seenStamp = null;
      this._stampCounter = 0;

      // Dynamic state supplied by app.js
      this.getRoadState = null; // (idx) => { zh, en, hidden, modified, origStatus }
      this.selectedSet = new Set(); // road indices
      this.primarySelectedIdx = -1;
      this.hoveredIdx = -1;
      this.draftPreview = null; // { zh, en } live preview while typing in inspector

      // Transit overlay
      this.stations = [];
      this.transitLines = [];

      // Terrain basemaps
      this.basemaps = []; // { id, bbox: [x0,z0,x1,z1], url, img, loaded, loading }

      // Coordinate pin
      this.pin = null; // { x, z, label }

      // Layer toggles
      this.showTransit = true;
      this.showLabels = true;
      this.showTerrain = false;
      this.showHidden = false;
      this.darkMode = false;
      this.activeFilter = "all"; // optional subtle dim/emphasis

      // Interaction state
      this.isDragging = false;
      this.dragMoved = false;
      this.dragStartX = 0;
      this.dragStartY = 0;
      this.dragStartCx = 0;
      this.dragStartCz = 0;
      this.lastMouseX = 0;
      this.lastMouseY = 0;

      // Animation state
      this.anim = null;
      this._rafId = 0;
      this._dirty = true;

      this._bindEvents();
      this.resize();
      if (typeof ResizeObserver !== "undefined" && this.canvas.parentElement) {
        this._ro = new ResizeObserver(() => this.resize());
        this._ro.observe(this.canvas.parentElement);
      }
    }

    loadGeometryBuffer(arrayBuffer) {
      const dv = new DataView(arrayBuffer);
      const magic = dv.getUint32(0, true);
      if (magic !== 0x46524544) {
        throw new Error("路网几何数据格式无效");
      }
      const n = dv.getUint32(8, true);
      const totalPts = dv.getUint32(12, true);

      this.roadCount = n;
      this.ptOffset = new Uint32Array(n);
      this.ptCount = new Uint16Array(n);
      this.flags = new Uint16Array(n);
      this.minX = new Int32Array(n);
      this.minZ = new Int32Array(n);
      this.maxX = new Int32Array(n);
      this.maxZ = new Int32Array(n);
      this.lengthM = new Float32Array(n);
      this.widthM = new Float32Array(n);
      this.yMean = new Int16Array(n);
      this.segCount = new Uint16Array(n);
      this.midX = new Float32Array(n);
      this.midZ = new Float32Array(n);
      this._seenStamp = new Uint32Array(n);

      let off = 16;
      for (let i = 0; i < n; i++) {
        this.ptOffset[i] = dv.getUint32(off, true);
        this.ptCount[i] = dv.getUint16(off + 4, true);
        this.flags[i] = dv.getUint16(off + 6, true);
        this.minX[i] = dv.getInt32(off + 8, true);
        this.minZ[i] = dv.getInt32(off + 12, true);
        this.maxX[i] = dv.getInt32(off + 16, true);
        this.maxZ[i] = dv.getInt32(off + 20, true);
        this.lengthM[i] = dv.getFloat32(off + 24, true);
        this.widthM[i] = dv.getFloat32(off + 28, true);
        this.yMean[i] = dv.getInt16(off + 32, true);
        this.segCount[i] = dv.getUint16(off + 34, true);
        off += 36;
      }

      this.coords = new Int32Array(arrayBuffer, off, totalPts * 2);

      // Build midpoints & spatial hash grid (O(N), ~15ms for 35k corridors!)
      const grid = new Map();
      const coords = this.coords;
      for (let i = 0; i < n; i++) {
        const po = this.ptOffset[i];
        const pc = this.ptCount[i];
        const mi = po + (pc >> 1);
        this.midX[i] = coords[mi * 2];
        this.midZ[i] = coords[mi * 2 + 1];

        const gx0 = Math.floor(this.minX[i] / GRID_CELL);
        const gx1 = Math.floor(this.maxX[i] / GRID_CELL);
        const gz0 = Math.floor(this.minZ[i] / GRID_CELL);
        const gz1 = Math.floor(this.maxZ[i] / GRID_CELL);
        // For huge highways spanning many cells, still insert along bbox cells (capped cleanly)
        if ((gx1 - gx0 + 1) * (gz1 - gz0 + 1) <= 120) {
          for (let gx = gx0; gx <= gx1; gx++) {
            for (let gz = gz0; gz <= gz1; gz++) {
              const hk = hashKey(gx, gz);
              let bucket = grid.get(hk);
              if (!bucket) {
                bucket = [i];
                grid.set(hk, bucket);
              } else {
                bucket.push(i);
              }
            }
          }
        } else {
          // Rasterize polyline cells so long diagonal highways don't bloat irrelevant tiles
          const added = new Set();
          for (let k = 0; k < pc; k++) {
            const x0 = coords[(po + k) * 2];
            const z0 = coords[(po + k) * 2 + 1];
            const gx = Math.floor(x0 / GRID_CELL);
            const gz = Math.floor(z0 / GRID_CELL);
            const hk = hashKey(gx, gz);
            if (!added.has(hk)) {
              added.add(hk);
              let bucket = grid.get(hk);
              if (!bucket) {
                bucket = [i];
                grid.set(hk, bucket);
              } else {
                bucket.push(i);
              }
            }
            if (k + 1 < pc) {
              const x1 = coords[(po + k + 1) * 2];
              const z1 = coords[(po + k + 1) * 2 + 1];
              const steps = Math.ceil(Math.hypot(x1 - x0, z1 - z0) / (GRID_CELL * 0.7));
              for (let s = 1; s < steps; s++) {
                const t = s / steps;
                const sgx = Math.floor((x0 + (x1 - x0) * t) / GRID_CELL);
                const sgz = Math.floor((z0 + (z1 - z0) * t) / GRID_CELL);
                const shk = hashKey(sgx, sgz);
                if (!added.has(shk)) {
                  added.add(shk);
                  let bucket = grid.get(shk);
                  if (!bucket) {
                    bucket = [i];
                    grid.set(shk, bucket);
                  } else {
                    bucket.push(i);
                  }
                }
              }
            }
          }
        }
      }
      this.grid = grid;
      this.requestRender();
    }

    setTransitData(data) {
      this.stations = (data && data.stations) || [];
      this.transitLines = (data && data.lines) || [];
      this.requestRender();
    }

    setBasemaps(list) {
      this.basemaps = (list || []).map((b) => ({
        id: b.id,
        label: b.label,
        bbox: b.bbox,
        url: b.url,
        img: null,
        loaded: false,
        loading: false,
      }));
    }

    _ensureBasemapsLoaded() {
      if (!this.showTerrain) return;
      for (const bm of this.basemaps) {
        if (bm.loaded || bm.loading) continue;
        bm.loading = true;
        const img = new Image();
        img.onload = () => {
          bm.img = img;
          bm.loaded = true;
          bm.loading = false;
          this.requestRender();
        };
        img.onerror = () => {
          bm.loading = false;
        };
        img.src = bm.url;
      }
    }

    resize() {
      const rect = this.canvas.parentElement.getBoundingClientRect();
      this.cssW = Math.max(100, Math.floor(rect.width));
      this.cssH = Math.max(100, Math.floor(rect.height));
      this.dpr = Math.min(window.devicePixelRatio || 1, 2);
      this.canvas.width = Math.floor(this.cssW * this.dpr);
      this.canvas.height = Math.floor(this.cssH * this.dpr);
      this.requestRender();
      if (this.cb.onViewChange) this.cb.onViewChange(this.getViewportWorldBbox(), this.zoom);
    }

    worldToScreenX(wx) {
      return (wx - this.cx) * this.zoom + this.cssW * 0.5;
    }

    worldToScreenY(wz) {
      return (wz - this.cz) * this.zoom + this.cssH * 0.5;
    }

    screenToWorld(sx, sy) {
      return {
        x: (sx - this.cssW * 0.5) / this.zoom + this.cx,
        z: (sy - this.cssH * 0.5) / this.zoom + this.cz,
      };
    }

    getViewportWorldBbox() {
      const halfW = (this.cssW * 0.5) / this.zoom;
      const halfH = (this.cssH * 0.5) / this.zoom;
      return [this.cx - halfW, this.cz - halfH, this.cx + halfW, this.cz + halfH];
    }

    flyTo(x, z, targetZoom, durationMs) {
      const dur = durationMs == null ? 420 : durationMs;
      const zClamped = Math.max(this.minZoom, Math.min(this.maxZoom, targetZoom || this.zoom));
      if (dur <= 0) {
        this.anim = null;
        this.cx = x;
        this.cz = z;
        this.zoom = zClamped;
        this.requestRender();
        if (this.cb.onViewChange) this.cb.onViewChange(this.getViewportWorldBbox(), this.zoom);
        return;
      }
      this.anim = {
        startTs: performance.now(),
        dur,
        x0: this.cx,
        z0: this.cz,
        zoom0: this.zoom,
        x1: x,
        z1: z,
        zoom1: zClamped,
      };
      this.requestRender();
    }

    fitBounds(bbox, paddingPx) {
      if (!bbox || bbox.length < 4) return;
      const pad = paddingPx == null ? 90 : paddingPx;
      const minX = bbox[0];
      const minZ = bbox[1];
      const maxX = bbox[2];
      const maxZ = bbox[3];
      const spanX = Math.max(40, maxX - minX);
      const spanZ = Math.max(40, maxZ - minZ);
      const zx = Math.max(100, this.cssW - pad * 2) / spanX;
      const zy = Math.max(100, this.cssH - pad * 2) / spanZ;
      const targetZoom = Math.max(this.minZoom, Math.min(2.2, Math.min(zx, zy)));
      this.flyTo((minX + maxX) * 0.5, (minZ + maxZ) * 0.5, targetZoom, 460);
    }

    zoomBy(factor, anchorSx, anchorSy) {
      const sx = anchorSx == null ? this.cssW * 0.5 : anchorSx;
      const sy = anchorSy == null ? this.cssH * 0.5 : anchorSy;
      const before = this.screenToWorld(sx, sy);
      const nextZoom = Math.max(this.minZoom, Math.min(this.maxZoom, this.zoom * factor));
      this.zoom = nextZoom;
      this.cx = before.x - (sx - this.cssW * 0.5) / this.zoom;
      this.cz = before.z - (sy - this.cssH * 0.5) / this.zoom;
      this.anim = null;
      this.requestRender();
      if (this.cb.onViewChange) this.cb.onViewChange(this.getViewportWorldBbox(), this.zoom);
    }

    requestRender() {
      this._dirty = true;
      if (!this._rafId) {
        this._rafId = requestAnimationFrame((ts) => this._frame(ts));
      }
    }

    _frame(ts) {
      this._rafId = 0;
      if (this.anim) {
        const t = Math.min(1, (ts - this.anim.startTs) / this.anim.dur);
        const ease = 1 - Math.pow(1 - t, 3);
        this.cx = this.anim.x0 + (this.anim.x1 - this.anim.x0) * ease;
        this.cz = this.anim.z0 + (this.anim.z1 - this.anim.z0) * ease;
        // Interpolate log-zoom for perceptually smooth camera glide
        const lz0 = Math.log(this.anim.zoom0);
        const lz1 = Math.log(this.anim.zoom1);
        this.zoom = Math.exp(lz0 + (lz1 - lz0) * ease);
        if (t >= 1) {
          this.anim = null;
          if (this.cb.onViewChange) this.cb.onViewChange(this.getViewportWorldBbox(), this.zoom);
        } else {
          this._dirty = true;
        }
      }

      if (this._dirty) {
        this._dirty = false;
        this.render();
      }
      if (this.anim || this._dirty) {
        this._rafId = requestAnimationFrame((nextTs) => this._frame(nextTs));
      }
    }

    queryViewportRoads(vx0, vz0, vx1, vz1) {
      const out = [];
      if (this.roadCount === 0) return out;
      this._stampCounter = (this._stampCounter + 1) >>> 0;
      if (this._stampCounter === 0) {
        this._seenStamp.fill(0);
        this._stampCounter = 1;
      }
      const stamp = this._stampCounter;
      const seen = this._seenStamp;

      const gx0 = Math.floor(vx0 / GRID_CELL);
      const gx1 = Math.floor(vx1 / GRID_CELL);
      const gz0 = Math.floor(vz0 / GRID_CELL);
      const gz1 = Math.floor(vz1 / GRID_CELL);

      // If viewport covers a huge area (very zoomed out), linear scan is faster than iterating 10k empty cells
      const cellCount = (gx1 - gx0 + 1) * (gz1 - gz0 + 1);
      if (cellCount > 3600) {
        for (let i = 0; i < this.roadCount; i++) {
          if (this.maxX[i] < vx0 || this.minX[i] > vx1 || this.maxZ[i] < vz0 || this.minZ[i] > vz1) continue;
          out.push(i);
        }
        return out;
      }

      const grid = this.grid;
      for (let gx = gx0; gx <= gx1; gx++) {
        for (let gz = gz0; gz <= gz1; gz++) {
          const bucket = grid.get(hashKey(gx, gz));
          if (!bucket) continue;
          for (let k = 0; k < bucket.length; k++) {
            const idx = bucket[k];
            if (seen[idx] === stamp) continue;
            seen[idx] = stamp;
            if (this.maxX[idx] < vx0 || this.minX[idx] > vx1 || this.maxZ[idx] < vz0 || this.minZ[idx] > vz1) continue;
            out.push(idx);
          }
        }
      }
      return out;
    }

    hitTest(sx, sy) {
      if (this.roadCount === 0) return -1;
      const w = this.screenToWorld(sx, sy);
      // Generous hit tolerance: at least 13 screen pixels!
      const pxTol = 13.0;
      const worldTol = Math.max(4.0, pxTol / this.zoom);
      const cands = this.queryViewportRoads(w.x - worldTol, w.z - worldTol, w.x + worldTol, w.z + worldTol);
      if (cands.length === 0) return -1;

      const coords = this.coords;
      let bestIdx = -1;
      let bestScore = Infinity;

      for (let ci = 0; ci < cands.length; ci++) {
        const idx = cands[ci];
        const st = this.getRoadState ? this.getRoadState(idx) : null;
        if (st && st.hidden && !this.showHidden) continue;

        // Skip invisible LOD micro-roads when zoomed far out unless selected/modified
        const style = this.flags[idx] & 0x0f;
        const isSpec = this.selectedSet.has(idx) || (st && st.modified);
        if (!isSpec && !this._passesLod(idx, style, st)) continue;

        const po = this.ptOffset[idx];
        const pc = this.ptCount[idx];
        let minD2 = Infinity;
        for (let k = 0; k < pc - 1; k++) {
          const x0 = coords[(po + k) * 2];
          const z0 = coords[(po + k) * 2 + 1];
          const x1 = coords[(po + k + 1) * 2];
          const z1 = coords[(po + k + 1) * 2 + 1];
          const dx = x1 - x0;
          const dz = z1 - z0;
          const l2 = dx * dx + dz * dz;
          let t = 0;
          if (l2 > 1e-6) {
            t = ((w.x - x0) * dx + (w.z - z0) * dz) / l2;
            if (t < 0) t = 0;
            else if (t > 1) t = 1;
          }
          const px = x0 + t * dx;
          const pz = z0 + t * dz;
          const d2 = (w.x - px) * (w.x - px) + (w.z - pz) * (w.z - pz);
          if (d2 < minD2) minD2 = d2;
        }
        const distPx = Math.sqrt(minD2) * this.zoom;
        const halfRenderW = Math.min(8, Math.max(1.5, this.widthM[idx] * this.zoom * 0.25));
        const effPx = Math.max(0, distPx - halfRenderW);
        if (effPx <= pxTol) {
          // Slightly prefer named & elevated/major roads on exact overlaps
          const priorityBias = (st && st.zh ? -1.4 : 0) + (style <= STYLE_BRIDGE ? -0.8 : 0);
          const score = effPx + priorityBias;
          if (score < bestScore) {
            bestScore = score;
            bestIdx = idx;
          }
        }
      }
      return bestIdx;
    }

    _passesLod(idx, style, st) {
      const z = this.zoom;
      if (z >= 0.24) return true;
      if (st && (st.modified || st.hidden)) return true;
      const len = this.lengthM[idx];
      if (z >= 0.10) {
        if (style === STYLE_HIGHWAY || style === STYLE_ARTERIAL || style === STYLE_BRIDGE || style === STYLE_CANAL) return len >= 14;
        if (st && st.zh) return len >= 18;
        return len >= 38;
      }
      // Full-world overview zoom (< 0.10 px/m): crisp trunk hierarchy
      if (style === STYLE_HIGHWAY || style === STYLE_BRIDGE) return len >= 30;
      if (style === STYLE_ARTERIAL || style === STYLE_CANAL) return len >= 55;
      if (st && st.zh) return len >= 70;
      return len >= 180;
    }

    render() {
      const ctx = this.ctx;
      const W = this.cssW;
      const H = this.cssH;
      const dpr = this.dpr;
      const theme = this.darkMode ? DARK_THEME : LIGHT_THEME;
      const zoom = this.zoom;
      const cx = this.cx;
      const cz = this.cz;
      const halfW = W * 0.5;
      const halfH = H * 0.5;

      ctx.save();
      ctx.scale(dpr, dpr);

      // 1. Background fill
      ctx.fillStyle = theme.bg;
      ctx.fillRect(0, 0, W, H);

      const vx0 = cx - halfW / zoom;
      const vz0 = cz - halfH / zoom;
      const vx1 = cx + halfW / zoom;
      const vz1 = cz + halfH / zoom;

      // 2. Optional local terrain basemaps (doowei / leewoowae / baked overview tiles)
      if (this.showTerrain && this.basemaps.length > 0) {
        this._ensureBasemapsLoaded();
        ctx.save();
        ctx.globalAlpha = this.darkMode ? 0.32 : 0.72;
        ctx.imageSmoothingEnabled = zoom < 1.5;
        for (const bm of this.basemaps) {
          if (!bm.loaded || !bm.img) continue;
          const [bx0, bz0, bx1, bz1] = bm.bbox;
          if (bx1 < vx0 || bx0 > vx1 || bz1 < vz0 || bz0 > vz1) continue;
          const sx0 = (bx0 - cx) * zoom + halfW;
          const sy0 = (bz0 - cz) * zoom + halfH;
          const sw = (bx1 - bx0) * zoom;
          const sh = (bz1 - bz0) * zoom;
          ctx.drawImage(bm.img, sx0, sy0, sw, sh);
        }
        ctx.restore();
      }

      // 3. Subtle cartographic coordinate grid
      this._drawGrid(ctx, theme, vx0, vz0, vx1, vz1);

      // 4. Optional MTR transit lines (drawn cleanly under roads or subtly integrated)
      if (this.showTransit && this.transitLines.length > 0) {
        this._drawTransitLines(ctx, theme, vx0, vz0, vx1, vz1);
      }

      // 5. Query & bucket visible corridors by render pass
      const visible = this.queryViewportRoads(vx0 - 20, vz0 - 20, vx1 + 20, vz1 + 20);
      const buckets = {
        dimmed: [],
        canal: [],
        tunnel: [],
        ped: [],
        frog: [],
        local: [],
        ramp: [],
        arterial: [],
        highway: [],
        bridge: [],
        hidden: [],
        modified: [],
      };
      const labelCands = [];

      const getState = this.getRoadState;
      const showHidden = this.showHidden;
      const flt = this.activeFilter || "all";

      for (let vi = 0; vi < visible.length; vi++) {
        const idx = visible[vi];
        const st = getState ? getState(idx) : { zh: "", en: "", hidden: false, modified: false, origStatus: 0 };
        const fBits = this.flags[idx];
        const style = fBits & 0x0f;
        const layer = (fBits >> 4) & 0x03;

        if (st.hidden) {
          if (showHidden || this.selectedSet.has(idx)) {
            buckets.hidden.push(idx);
            if (this.showLabels && (st.zh || (this.draftPreview && this.selectedSet.has(idx)))) {
              labelCands.push({ idx, st, style });
            }
          }
          continue;
        }
        if (!this.selectedSet.has(idx) && !this._passesLod(idx, style, st)) {
          continue;
        }

        // P2-2: Gently dim non-matching roads when a focused filter pill is active
        let matchesFilter = true;
        if (flt === "elevated") matchesFilter = layer === 2;
        else if (flt === "modified") matchesFilter = st.modified;
        else if (flt === "proposed") matchesFilter = st.origStatus === 3 && !st.modified;
        else if (flt === "unnamed") matchesFilter = !st.zh && !st.en;
        else if (flt === "hidden") matchesFilter = false;

        if (!matchesFilter && !this.selectedSet.has(idx)) {
          buckets.dimmed.push(idx);
          continue;
        }

        if (style === STYLE_CANAL) buckets.canal.push(idx);
        else if (style === STYLE_TUNNEL) buckets.tunnel.push(idx);
        else if (style === STYLE_PEDESTRIAN) buckets.ped.push(idx);
        else if (style === STYLE_FROGLIGHT) buckets.frog.push(idx);
        else if (style === STYLE_RAMP) buckets.ramp.push(idx);
        else if (style === STYLE_ARTERIAL) buckets.arterial.push(idx);
        else if (style === STYLE_HIGHWAY) buckets.highway.push(idx);
        else if (style === STYLE_BRIDGE) buckets.bridge.push(idx);
        else buckets.local.push(idx);

        if (st.modified) buckets.modified.push(idx);
        if (this.showLabels && (st.zh || (this.draftPreview && this.selectedSet.has(idx)))) {
          labelCands.push({ idx, st, style });
        }
      }

      const scaleFactor = Math.max(0.45, Math.min(2.6, Math.pow(zoom, 0.42)));
      ctx.lineCap = "round";
      ctx.lineJoin = "round";

      // Dimmed context roads when an active filter focuses on a subset
      if (buckets.dimmed.length > 0) {
        this._strokeBucketSingle(
          ctx,
          buckets.dimmed,
          this.darkMode ? "rgba(71, 85, 105, 0.24)" : "rgba(148, 163, 184, 0.26)",
          Math.max(1.0, 1.8 * scaleFactor)
        );
      }

      // Waterways / canals
      this._strokeBucketDual(ctx, buckets.canal, theme.canalEdge, theme.canalCore, 4.4 * scaleFactor, 2.4 * scaleFactor);

      // Tunnels (dashed slate)
      if (buckets.tunnel.length > 0) {
        ctx.save();
        ctx.setLineDash([Math.max(4, 6 * scaleFactor), Math.max(3, 4.5 * scaleFactor)]);
        this._strokeBucketSingle(ctx, buckets.tunnel, theme.tunnelCase, 3.6 * scaleFactor);
        this._strokeBucketSingle(ctx, buckets.tunnel, theme.tunnelCore, 1.8 * scaleFactor);
        ctx.restore();
      }

      // Pedestrian paths & froglight walkways
      if (buckets.ped.length > 0 && zoom >= 0.14) {
        ctx.save();
        ctx.setLineDash([2.5, 4]);
        this._strokeBucketSingle(ctx, buckets.ped, theme.pedLine, Math.max(1.2, 1.6 * scaleFactor));
        ctx.restore();
      }
      if (buckets.frog.length > 0 && zoom >= 0.12) {
        ctx.save();
        ctx.setLineDash([3, 3.5]);
        this._strokeBucketSingle(ctx, buckets.frog, theme.frogLine, Math.max(1.4, 2.0 * scaleFactor));
        ctx.restore();
      }

      // Local streets
      if (zoom >= 0.22) {
        this._strokeBucketDual(ctx, buckets.local, theme.localCase, theme.localCore, 3.4 * scaleFactor, 2.0 * scaleFactor);
      } else {
        this._strokeBucketSingle(ctx, buckets.local, theme.localCase, Math.max(0.9, 1.4 * scaleFactor));
      }

      // Ramps
      this._strokeBucketDual(ctx, buckets.ramp, theme.rampCase, theme.rampCore, 4.0 * scaleFactor, 2.2 * scaleFactor);

      // Arterials
      this._strokeBucketDual(ctx, buckets.arterial, theme.arterialCase, theme.arterialCore, 5.4 * scaleFactor, 3.4 * scaleFactor);

      // Highways
      this._strokeBucketDual(ctx, buckets.highway, theme.highwayCase, theme.highwayCore, 7.2 * scaleFactor, 4.8 * scaleFactor);

      // Bridges & Elevated Viaducts
      this._strokeBucketDual(ctx, buckets.bridge, theme.bridgeCase, theme.bridgeCore, 6.2 * scaleFactor, 3.8 * scaleFactor);

      // Hidden / removed roads (dashed coral-red when "Show Hidden" is active)
      if (buckets.hidden.length > 0) {
        ctx.save();
        ctx.setLineDash([6, 5]);
        this._strokeBucketSingle(ctx, buckets.hidden, theme.hiddenLine, Math.max(2.4, 3.4 * scaleFactor));
        ctx.restore();
      }

      // Modified / reviewed emerald accent halo
      if (buckets.modified.length > 0) {
        this._strokeBucketSingle(ctx, buckets.modified, theme.modifiedHalo, Math.max(7.0, 9.5 * scaleFactor));
        // Re-stroke core lightly so road hierarchy remains visible inside emerald halo
        this._strokeBucketSingle(ctx, buckets.modified, "#059669", Math.max(2.0, 2.6 * scaleFactor));
      }

      // Hovered road highlight
      if (this.hoveredIdx >= 0 && !this.selectedSet.has(this.hoveredIdx)) {
        this._strokeBucketSingle(ctx, [this.hoveredIdx], theme.hoverHalo, Math.max(10.0, 12.0 * scaleFactor));
      }

      // Selected road(s) vivid royal-blue glow + endpoint dots
      if (this.selectedSet.size > 0) {
        const selArr = Array.from(this.selectedSet);
        this._strokeBucketSingle(ctx, selArr, theme.selectHalo, Math.max(12.0, 15.0 * scaleFactor));
        this._strokeBucketSingle(ctx, selArr, theme.selectCore, Math.max(3.8, 4.8 * scaleFactor));
        // Draw crisp endpoint handles when <= 24 segments selected
        if (selArr.length <= 24) {
          ctx.fillStyle = "#ffffff";
          ctx.strokeStyle = theme.selectCore;
          ctx.lineWidth = 2;
          const coords = this.coords;
          for (let i = 0; i < selArr.length; i++) {
            const idx = selArr[i];
            const po = this.ptOffset[idx];
            const pc = this.ptCount[idx];
            const x0 = (coords[po * 2] - cx) * zoom + halfW;
            const y0 = (coords[po * 2 + 1] - cz) * zoom + halfH;
            const x1 = (coords[(po + pc - 1) * 2] - cx) * zoom + halfW;
            const y1 = (coords[(po + pc - 1) * 2 + 1] - cz) * zoom + halfH;
            ctx.beginPath();
            ctx.arc(x0, y0, 3.6, 0, Math.PI * 2);
            ctx.fill();
            ctx.stroke();
            ctx.beginPath();
            ctx.arc(x1, y1, 3.6, 0, Math.PI * 2);
            ctx.fill();
            ctx.stroke();
          }
        }
      }

      // 6. MTR Station markers & labels (collects label boxes so road labels NEVER overlap stations!)
      const sharedPlacedBoxes = [];
      if (this.showTransit && this.stations.length > 0) {
        this._drawTransitStations(ctx, theme, vx0, vz0, vx1, vz1, sharedPlacedBoxes);
      }

      // 7. Dynamic collision-free bilingual road labels
      if (this.showLabels && labelCands.length > 0) {
        this._drawRoadLabels(ctx, theme, labelCands, sharedPlacedBoxes);
      }

      // 8. Coordinate Jump Pin
      if (this.pin) {
        this._drawPin(ctx, this.pin);
      }

      ctx.restore();
    }

    _tracePolylinePath(ctx, indices) {
      const coords = this.coords;
      const ptOffset = this.ptOffset;
      const ptCount = this.ptCount;
      const cx = this.cx;
      const cz = this.cz;
      const zoom = this.zoom;
      const halfW = this.cssW * 0.5;
      const halfH = this.cssH * 0.5;

      ctx.beginPath();
      for (let i = 0; i < indices.length; i++) {
        const idx = indices[i];
        const po = ptOffset[idx];
        const pc = ptCount[idx];
        if (pc < 2) continue;
        let lastSx = (coords[po * 2] - cx) * zoom + halfW;
        let lastSy = (coords[po * 2 + 1] - cz) * zoom + halfH;
        ctx.moveTo(lastSx, lastSy);
        for (let k = 1; k < pc; k++) {
          const sx = (coords[(po + k) * 2] - cx) * zoom + halfW;
          const sy = (coords[(po + k) * 2 + 1] - cz) * zoom + halfH;
          // Skip sub-pixel jitter vertices except last point for blazing Canvas speed
          if (k === pc - 1 || Math.abs(sx - lastSx) + Math.abs(sy - lastSy) >= 1.2) {
            ctx.lineTo(sx, sy);
            lastSx = sx;
            lastSy = sy;
          }
        }
      }
    }

    _strokeBucketSingle(ctx, indices, color, lineWidth) {
      if (indices.length === 0) return;
      this._tracePolylinePath(ctx, indices);
      ctx.strokeStyle = color;
      ctx.lineWidth = lineWidth;
      ctx.stroke();
    }

    _strokeBucketDual(ctx, indices, casingColor, coreColor, casingWidth, coreWidth) {
      if (indices.length === 0) return;
      this._tracePolylinePath(ctx, indices);
      ctx.strokeStyle = casingColor;
      ctx.lineWidth = casingWidth;
      ctx.stroke();
      if (coreWidth >= 0.8) {
        ctx.strokeStyle = coreColor;
        ctx.lineWidth = coreWidth;
        ctx.stroke();
      }
    }

    _drawGrid(ctx, theme, vx0, vz0, vx1, vz1) {
      const targetPx = 110;
      const rawStep = targetPx / this.zoom;
      const steps = [16, 32, 64, 128, 256, 512, 1024, 2048, 4096];
      let step = steps[steps.length - 1];
      for (let i = 0; i < steps.length; i++) {
        if (steps[i] >= rawStep) {
          step = steps[i];
          break;
        }
      }

      const startX = Math.floor(vx0 / step) * step;
      const startZ = Math.floor(vz0 / step) * step;

      ctx.save();
      ctx.strokeStyle = theme.gridMajor;
      ctx.lineWidth = 1;
      ctx.beginPath();
      for (let wx = startX; wx <= vx1; wx += step) {
        const sx = Math.round(this.worldToScreenX(wx)) + 0.5;
        ctx.moveTo(sx, 0);
        ctx.lineTo(sx, this.cssH);
      }
      for (let wz = startZ; wz <= vz1; wz += step) {
        const sy = Math.round(this.worldToScreenY(wz)) + 0.5;
        ctx.moveTo(0, sy);
        ctx.lineTo(this.cssW, sy);
      }
      ctx.stroke();

      // Subtle edge coordinate ticks with soft halo, cleanly positioned below floating layer bar
      ctx.font = '500 10px ui-monospace, Consolas, monospace';
      ctx.textAlign = "left";
      ctx.textBaseline = "top";
      ctx.lineWidth = 3;
      ctx.strokeStyle = theme.labelHalo;
      ctx.fillStyle = theme.gridText;
      for (let wx = startX; wx <= vx1; wx += step) {
        const sx = this.worldToScreenX(wx);
        if (sx > 60 && sx < this.cssW - 50) {
          const tickY = sx < 470 ? 54 : 16;
          ctx.strokeText(String(wx), sx + 4, tickY);
          ctx.fillText(String(wx), sx + 4, tickY);
        }
      }
      ctx.restore();
    }

    _drawTransitLines(ctx, theme, vx0, vz0, vx1, vz1) {
      ctx.save();
      ctx.globalAlpha = theme.transitAlpha;
      ctx.lineCap = "round";
      ctx.lineJoin = "round";
      const cx = this.cx;
      const cz = this.cz;
      const zoom = this.zoom;
      const halfW = this.cssW * 0.5;
      const halfH = this.cssH * 0.5;

      // Group by color to cut draw calls
      const byColor = new Map();
      for (let i = 0; i < this.transitLines.length; i++) {
        const seg = this.transitLines[i];
        const p = seg.p;
        // Quick endpoint/mid bbox reject
        let minX = p[0], maxX = p[0], minZ = p[1], maxZ = p[1];
        for (let k = 2; k < p.length; k += 2) {
          if (p[k] < minX) minX = p[k];
          if (p[k] > maxX) maxX = p[k];
          if (p[k + 1] < minZ) minZ = p[k + 1];
          if (p[k + 1] > maxZ) maxZ = p[k + 1];
        }
        if (maxX < vx0 || minX > vx1 || maxZ < vz0 || minZ > vz1) continue;
        let arr = byColor.get(seg.c);
        if (!arr) {
          arr = [p];
          byColor.set(seg.c, arr);
        } else {
          arr.push(p);
        }
      }

      ctx.lineWidth = Math.max(1.5, Math.min(3.5, zoom * 2.2));
      for (const [color, polylines] of byColor.entries()) {
        ctx.beginPath();
        for (let i = 0; i < polylines.length; i++) {
          const p = polylines[i];
          ctx.moveTo((p[0] - cx) * zoom + halfW, (p[1] - cz) * zoom + halfH);
          for (let k = 2; k < p.length; k += 2) {
            ctx.lineTo((p[k] - cx) * zoom + halfW, (p[k + 1] - cz) * zoom + halfH);
          }
        }
        ctx.strokeStyle = color;
        ctx.stroke();
      }
      ctx.restore();
    }

    _drawTransitStations(ctx, theme, vx0, vz0, vx1, vz1, sharedPlaced) {
      const zoom = this.zoom;
      const showStLabels = zoom >= 0.12;
      const r = zoom >= 0.4 ? 4.4 : 3.2;
      const W = this.cssW;
      const H = this.cssH;

      ctx.save();
      ctx.font = '600 11px "PingFang SC", "Microsoft YaHei", sans-serif';
      ctx.textAlign = "left";
      ctx.textBaseline = "middle";

      const placed = sharedPlaced || [];
      const visStations = [];

      // Pass 1: draw all crisp station markers and record their footprints
      for (let i = 0; i < this.stations.length; i++) {
        const st = this.stations[i];
        const wx = st[2];
        const wz = st[3];
        if (wx < vx0 - 40 || wx > vx1 + 40 || wz < vz0 - 40 || wz > vz1 + 40) continue;
        if (!st[6] && zoom < 0.35) continue;

        const sx = this.worldToScreenX(wx);
        const sy = this.worldToScreenY(wz);

        ctx.beginPath();
        ctx.arc(sx, sy, r, 0, Math.PI * 2);
        ctx.fillStyle = theme.stationFill;
        ctx.fill();
        ctx.lineWidth = 2;
        ctx.strokeStyle = st[4] || "#2563eb";
        ctx.stroke();

        const dotIdx = placed.length;
        placed.push([sx - r - 1, sy - r - 1, sx + r + 1, sy + r + 1]);
        visStations.push({ st, sx, sy, dotIdx });
      }

      // Pass 2: draw collision-free station names (never colliding with other dots or labels)
      if (showStLabels) {
        for (let vi = 0; vi < visStations.length; vi++) {
          const { st, sx, sy, dotIdx } = visStations[vi];
          if (!st[0] || sy < 62 || sy > H - 46 || sx < 10 || sx > W - 44) continue;
          const label = st[0];
          const tw = ctx.measureText(label).width;
          const bx0 = sx + r + 4;
          const by0 = sy - 7;
          const bx1 = bx0 + tw + 4;
          const by1 = sy + 7;
          let collides = false;
          for (let j = 0; j < placed.length; j++) {
            if (j === dotIdx) continue;
            const p = placed[j];
            if (!(bx1 + 2 < p[0] || bx0 - 2 > p[2] || by1 + 2 < p[1] || by0 - 2 > p[3])) {
              collides = true;
              break;
            }
          }
          if (!collides) {
            placed.push([bx0, by0, bx1, by1]);
            ctx.lineWidth = 3.2;
            ctx.strokeStyle = theme.stationHalo;
            ctx.strokeText(label, bx0, sy);
            ctx.fillStyle = theme.stationText;
            ctx.fillText(label, bx0, sy);
          }
        }
      }
      ctx.restore();
    }

    _drawRoadLabels(ctx, theme, cands, sharedPlaced) {
      const zoom = this.zoom;
      const showBilingual = zoom >= 0.52;
      const W = this.cssW;
      const H = this.cssH;

      // Priority sort: primary selected first, then other selected, modified, major roads, longer segments
      const primIdx = this.primarySelectedIdx;
      cands.sort((a, b) => {
        const pa0 = a.idx === primIdx ? 2 : (this.selectedSet.has(a.idx) ? 1 : 0);
        const pb0 = b.idx === primIdx ? 2 : (this.selectedSet.has(b.idx) ? 1 : 0);
        if (pa0 !== pb0) return pb0 - pa0;
        const ma = a.st.modified ? 1 : 0;
        const mb = b.st.modified ? 1 : 0;
        if (ma !== mb) return mb - ma;
        const pa = a.style <= STYLE_BRIDGE ? 1 : 0;
        const pb = b.style <= STYLE_BRIDGE ? 1 : 0;
        if (pa !== pb) return pb - pa;
        return this.lengthM[b.idx] - this.lengthM[a.idx];
      });

      const placedBoxes = sharedPlaced ? sharedPlaced.slice() : [];
      const placedNames = new Map(); // name -> list of [sx, sy] to avoid repeating same name tightly
      const minSameNameDist = 230;
      const maxLabels = zoom >= 0.45 ? 90 : (zoom >= 0.16 ? 55 : 32);
      let drawn = 0;

      ctx.save();
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";

      for (let i = 0; i < cands.length && drawn < maxLabels; i++) {
        const item = cands[i];
        const idx = item.idx;
        const isSel = this.selectedSet.has(idx);
        const isPrimarySel = idx === primIdx;
        let zh = item.st.zh;
        let en = item.st.en;

        // Live instant preview while user types in right inspector!
        if (isSel && this.draftPreview) {
          zh = this.draftPreview.zh;
          en = this.draftPreview.en;
        }
        if (!zh && !en) continue;

        const sx = this.worldToScreenX(this.midX[idx]);
        const sy = this.worldToScreenY(this.midZ[idx]);
        if (sx < 34 || sx > W - 34 || sy < 62 || sy > H - 48) continue;

        // Deduplicate same-name labels within screen distance (only primary selected bypasses)
        const nameKey = zh || en;
        if (!isPrimarySel) {
          const prevPts = placedNames.get(nameKey);
          if (prevPts) {
            let tooClose = false;
            for (let k = 0; k < prevPts.length; k++) {
              if (Math.hypot(sx - prevPts[k][0], sy - prevPts[k][1]) < minSameNameDist) {
                tooClose = true;
                break;
              }
            }
            if (tooClose) continue;
          }
        }

        const isMajor = item.style === STYLE_HIGHWAY || item.style === STYLE_BRIDGE || item.style === STYLE_ARTERIAL;
        const fontSize = isSel ? 12.5 : (isMajor ? 11.5 : 10.5);
        const mainText = zh || en;
        const subText = showBilingual && zh && en ? en : "";

        ctx.font = `${isSel || isMajor ? "700" : "600"} ${fontSize}px "PingFang SC", "Microsoft YaHei", sans-serif`;
        const mainW = ctx.measureText(mainText).width;
        let subW = 0;
        if (subText) {
          ctx.font = '500 9.5px "Segoe UI", system-ui, sans-serif';
          subW = ctx.measureText(subText).width;
        }

        const boxW = Math.max(mainW, subW) + (item.st.modified ? 18 : 10);
        const boxH = subText ? 26 : 16;
        const x0 = sx - boxW * 0.5;
        const y0 = sy - boxH * 0.5;
        const x1 = sx + boxW * 0.5;
        const y1 = sy + boxH * 0.5;

        // Only the primary selected segment bypasses collision; secondary selected segments stay cleanly non-overlapping!
        if (!isPrimarySel) {
          let hit = false;
          for (let j = 0; j < placedBoxes.length; j++) {
            const b = placedBoxes[j];
            if (!(x1 + 4 < b[0] || x0 - 4 > b[2] || y1 + 3 < b[1] || y0 - 3 > b[3])) {
              hit = true;
              break;
            }
          }
          if (hit) continue;
        }

        placedBoxes.push([x0, y0, x1, y1]);
        const list = placedNames.get(nameKey);
        if (list) list.push([sx, sy]);
        else placedNames.set(nameKey, [[sx, sy]]);
        drawn++;

        // Selected label gets crisp pill badge so live preview pops unmistakably
        if (isSel) {
          ctx.fillStyle = "rgba(37, 99, 235, 0.94)";
          this._roundRect(ctx, x0 - 3, y0 - 2, boxW + 6, boxH + 4, 7);
          ctx.fill();
          ctx.font = `700 ${fontSize}px "PingFang SC", "Microsoft YaHei", sans-serif`;
          ctx.fillStyle = "#ffffff";
          ctx.fillText(mainText, sx, subText ? sy - 5.5 : sy);
          if (subText) {
            ctx.font = '500 9.5px "Segoe UI", system-ui, sans-serif';
            ctx.fillStyle = "rgba(219, 234, 254, 0.95)";
            ctx.fillText(subText, sx, sy + 7.5);
          }
          continue;
        }

        // Standard cartographic haloed label
        const textY = subText ? sy - 5 : sy;
        ctx.font = `${isMajor ? "700" : "600"} ${fontSize}px "PingFang SC", "Microsoft YaHei", sans-serif`;
        ctx.lineWidth = 3.5;
        ctx.strokeStyle = theme.labelHalo;
        ctx.strokeText(mainText, sx, textY);
        ctx.fillStyle = item.st.hidden
          ? "#dc2626"
          : (item.st.modified ? theme.labelModText : theme.labelText);
        ctx.fillText(mainText, sx, textY);

        if (item.st.modified && !item.st.hidden) {
          ctx.beginPath();
          ctx.arc(sx - mainW * 0.5 - 6, textY, 3, 0, Math.PI * 2);
          ctx.fillStyle = "#10b981";
          ctx.fill();
        }

        if (subText) {
          ctx.font = '500 9.5px "Segoe UI", system-ui, sans-serif';
          ctx.lineWidth = 3;
          ctx.strokeStyle = theme.labelHalo;
          ctx.strokeText(subText, sx, sy + 7.5);
          ctx.fillStyle = theme.labelSub;
          ctx.fillText(subText, sx, sy + 7.5);
        }
      }

      ctx.restore();
    }

    _drawPin(ctx, pin) {
      const sx = this.worldToScreenX(pin.x);
      const sy = this.worldToScreenY(pin.z);
      ctx.save();
      // Soft outer radar ring
      ctx.beginPath();
      ctx.arc(sx, sy, 15, 0, Math.PI * 2);
      ctx.fillStyle = "rgba(37, 99, 235, 0.16)";
      ctx.fill();
      ctx.lineWidth = 1.6;
      ctx.strokeStyle = "rgba(37, 99, 235, 0.55)";
      ctx.stroke();

      // Inner pin dot
      ctx.beginPath();
      ctx.arc(sx, sy, 5.5, 0, Math.PI * 2);
      ctx.fillStyle = "#2563eb";
      ctx.fill();
      ctx.lineWidth = 2;
      ctx.strokeStyle = "#ffffff";
      ctx.stroke();

      // Offset pin tag cleanly above pin tip with subtle pointer stem so underlying road labels stay legible
      const tag = pin.label || `X ${Math.round(pin.x)} · Z ${Math.round(pin.z)}`;
      ctx.font = '600 11.5px "PingFang SC", "Microsoft YaHei", sans-serif';
      const tw = ctx.measureText(tag).width + 14;
      const tx = sx - tw * 0.5;
      const ty = sy - 44;
      ctx.beginPath();
      ctx.moveTo(sx, sy - 7);
      ctx.lineTo(sx, ty + 22);
      ctx.strokeStyle = "rgba(15, 23, 42, 0.72)";
      ctx.lineWidth = 1.6;
      ctx.stroke();

      ctx.fillStyle = "rgba(15, 23, 42, 0.92)";
      this._roundRect(ctx, tx, ty, tw, 22, 6);
      ctx.fill();
      ctx.fillStyle = "#ffffff";
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      ctx.fillText(tag, sx, ty + 11);
      ctx.restore();
    }

    _roundRect(ctx, x, y, w, h, r) {
      ctx.beginPath();
      ctx.moveTo(x + r, y);
      ctx.arcTo(x + w, y, x + w, y + h, r);
      ctx.arcTo(x + w, y + h, x, y + h, r);
      ctx.arcTo(x, y + h, x, y, r);
      ctx.arcTo(x, y, x + w, y, r);
      ctx.closePath();
    }

    _bindEvents() {
      const c = this.canvas;

      c.addEventListener("mousedown", (e) => {
        if (e.button !== 0) return;
        this.isDragging = true;
        this.dragMoved = false;
        this.dragStartX = e.clientX;
        this.dragStartY = e.clientY;
        this.dragStartCx = this.cx;
        this.dragStartCz = this.cz;
        this.anim = null;
        c.classList.add("dragging");
      });

      window.addEventListener("mousemove", (e) => {
        const rect = c.getBoundingClientRect();
        const sx = e.clientX - rect.left;
        const sy = e.clientY - rect.top;
        this.lastMouseX = sx;
        this.lastMouseY = sy;

        if (this.isDragging) {
          const dx = e.clientX - this.dragStartX;
          const dy = e.clientY - this.dragStartY;
          if (Math.abs(dx) + Math.abs(dy) > 3) {
            this.dragMoved = true;
          }
          this.cx = this.dragStartCx - dx / this.zoom;
          this.cz = this.dragStartCz - dy / this.zoom;
          this.requestRender();
          if (this.cb.onCursorMove) {
            const w = this.screenToWorld(sx, sy);
            this.cb.onCursorMove(w.x, w.z);
          }
          return;
        }

        if (sx >= 0 && sy >= 0 && sx <= this.cssW && sy <= this.cssH) {
          const w = this.screenToWorld(sx, sy);
          if (this.cb.onCursorMove) this.cb.onCursorMove(w.x, w.z);

          const hit = this.hitTest(sx, sy);
          if (hit !== this.hoveredIdx) {
            this.hoveredIdx = hit;
            c.classList.toggle("hovering", hit >= 0);
            this.requestRender();
          }
          if (this.cb.onHover) this.cb.onHover(hit, sx, sy);
        }
      });

      window.addEventListener("mouseup", (e) => {
        if (!this.isDragging) return;
        this.isDragging = false;
        c.classList.remove("dragging");

        if (this.dragMoved) {
          if (this.cb.onViewChange) this.cb.onViewChange(this.getViewportWorldBbox(), this.zoom);
          return;
        }
        const rect = c.getBoundingClientRect();
        const sx = e.clientX - rect.left;
        const sy = e.clientY - rect.top;
        if (sx >= 0 && sy >= 0 && sx <= this.cssW && sy <= this.cssH) {
          const hit = this.hitTest(sx, sy);
          if (this.cb.onClick) this.cb.onClick(hit, { shiftKey: e.shiftKey });
        }
      });

      c.addEventListener("mouseleave", () => {
        if (this.hoveredIdx >= 0) {
          this.hoveredIdx = -1;
          c.classList.remove("hovering");
          this.requestRender();
          if (this.cb.onHover) this.cb.onHover(-1, 0, 0);
        }
        if (this.cb.onCursorLeave) this.cb.onCursorLeave();
      });

      c.addEventListener("wheel", (e) => {
        e.preventDefault();
        const rect = c.getBoundingClientRect();
        const sx = e.clientX - rect.left;
        const sy = e.clientY - rect.top;
        const factor = e.deltaY < 0 ? 1.24 : 1 / 1.24;
        this.zoomBy(factor, sx, sy);
      }, { passive: false });

      c.addEventListener("dblclick", (e) => {
        const rect = c.getBoundingClientRect();
        const sx = e.clientX - rect.left;
        const sy = e.clientY - rect.top;
        const hit = this.hitTest(sx, sy);
        if (hit < 0) {
          this.zoomBy(1.8, sx, sy);
        }
      });
    }
  }

  global.RoadMapEngine = RoadMapEngine;
})(window);
