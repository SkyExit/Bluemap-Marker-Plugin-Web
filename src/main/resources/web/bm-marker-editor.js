/**
 * BlueMap Web Marker Studio (bm-marker-editor.js)
 * Interactive in-map marker creator (Shapes, Extrudes, POIs, Lines) for BlueMap 5.x.
 */
(() => {
  if (window.__BM_MARKER_EDITOR_LOADED__) return;
  window.__BM_MARKER_EDITOR_LOADED__ = true;

  const PREVIEW_SET_ID = "bm-editor-preview-set";
  const PREVIEW_MARKER_ID = "bm-ed-preview-marker";
  const VERTEX_BADGE_OFFSET = 1.15;
  const TOKEN_STORAGE_KEY = "bm_editor_admin_token";
  const SESSION_STORAGE_KEY = "bm_editor_player_session";
  const MAX_TEXT_LENGTH = 128;
  const MAX_LINE_NAME_LENGTH = 32;
  const SSB_COLOR_PRESETS = [
    "#e11d48", "#f97316", "#eab308", "#84cc16", "#16a34a",
    "#06b6d4", "#2563eb", "#7c3aed", "#db2777", "#b5bd00"
  ];

  const url = new URL(window.location.href);
  const usersPage = window.__BM_EDITOR_MODE === "users" || /^\/users(?:\/|$)/.test(url.pathname);
  const adminPage = window.__BM_EDITOR_MODE === "admin" || /^\/admin(?:\/|$)/.test(url.pathname)
    || url.searchParams.has("admin") || url.searchParams.has("token");
  if (!usersPage && !adminPage) {
    hookMarkerPopups();
    return;
  }
  const defaultLoginMode = usersPage ? "guest" : "admin";

  const urlToken = url.searchParams.get("token")?.trim() || "";
  if (url.searchParams.has("token")) {
    url.searchParams.delete("token");
    history.replaceState(history.state, "", url);
  }
  let savedToken = urlToken;
  let savedSession = "";
  try {
    if (usersPage) savedSession = sessionStorage.getItem(SESSION_STORAGE_KEY) || "";
    if (adminPage && !savedToken) savedToken = localStorage.getItem(TOKEN_STORAGE_KEY) || "";
  } catch (_) {}

  const state = {
    panelOpen: false,
    activeTab: "create", // "create" | "train" | "saved"
    pickingEnabled: true,
    snapCenter: true,
    type: "shape", // "shape" | "extrude" | "poi" | "line" | "station"
    mapId: "world",
    draftMapId: null,
    setId: "2",
    setLabel: "Bases",
    setCustomEdited: false,
    editing: null,
    pendingCreate: null,
    saving: false,
    label: "Base",
    detail: "",
    points: [], // Array of { x, y, z }
    holes: [],
    // Shape & Extrude & Line properties
    shapeY: 67,
    shapeMinY: 60,
    shapeMaxY: 95,
    lineColorHex: "#3b82f6",
    autoLineColor: true,
    lineOpacity: 1.0,
    fillColorHex: "#3b82f6",
    poiColor: "#3b82f6",
    fillOpacity: 0.35,
    lineWidth: 2,
    depthTest: false,
    // POI properties
    icon: "spawn.png",
    anchorX: 16,
    anchorY: 16,
    minDistance: 0,
    maxDistance: 10000000,
    listed: true,
    // Station & Train network state
    stationLines: [],
    quickLineName: "",
    quickLineColor: "#b5bd00",
    editingTrainLineId: null,
    trainLineName: "",
    trainLineColor: "#b5bd00",
    trainLineLoop: false,
    trainSettingsSpacing: 6,
    trainSettingsWidth: 4,
    trainSettingsStyle: "octilinear",
    train: {
      lines: [],
      stations: [],
      settings: { lineSpacing: 6, lineWidth: 4, routeStyle: "octilinear" },
      setId: "3",
      setLabel: "Train"
    },
    // JSON view mode
    jsonMode: "full", // "full" | "append" | "single"
    editToken: savedToken,
    adminToken: "",
    session: savedSession,
    role: null,
    username: "",
    defaultColor: "#3b82f6",
    loginName: "",
    loginMode: defaultLoginMode,
    loginError: "",
    signingIn: false,
    // Server data
    existingMarkers: {},
    exportMarkers: {},
    markersMapId: null,
    availableIcons: ["spawn.png", "assets/poi.svg"],
    protectedMarkers: ["world:1:1"],
    defaultSets: {
      poi: { id: "1", label: "SPAWN" },
      shape: { id: "2", label: "Bases" },
      extrude: { id: "2", label: "Bases" },
      line: { id: "2", label: "Bases" },
      train: { id: "3", label: "Train" }
    }
  };

  let previewMarkerSet = null;
  let hiddenSavedMarker = null;
  const previewVertices = [];
  let vertexGeometry;
  let vertexMaterial;
  let pointDrag = null;
  let refreshSequence = 0;

  // Utility: hex (#rrggbb) + alpha -> { r, g, b, a }
  function hexToRgbaObj(hex, alpha) {
    const clean = (hex || "#3b82f6").replace("#", "");
    const num = parseInt(clean.length === 3
      ? clean.split("").map(c => c + c).join("")
      : clean, 16) || 0;
    return {
      r: (num >> 16) & 255,
      g: (num >> 8) & 255,
      b: num & 255,
      a: Number(parseFloat(alpha ?? 1).toFixed(2))
    };
  }

  function rgbaObjToHex(c) {
    if (!c) return "#3b82f6";
    const r = Math.max(0, Math.min(255, c.r || 0)).toString(16).padStart(2, "0");
    const g = Math.max(0, Math.min(255, c.g || 0)).toString(16).padStart(2, "0");
    const b = Math.max(0, Math.min(255, c.b || 0)).toString(16).padStart(2, "0");
    return `#${r}${g}${b}`;
  }

  function borderColorFromFill(hex) {
    const { r, g, b } = hexToRgbaObj(hex);
    const peak = Math.max(r, g, b);
    // Darken the brightest channel and reduce the others further to increase saturation.
    const shade = channel => Math.max(0, Math.round(peak * 0.8 - (peak - channel) * 0.92));
    return rgbaObjToHex({ r: shade(r), g: shade(g), b: shade(b) });
  }

  function currentLineColor() {
    return state.type !== "line" && state.autoLineColor
      ? borderColorFromFill(state.fillColorHex)
      : state.lineColorHex;
  }

  function roundCoord(n) {
    return Math.round(Number(n) * 100) / 100;
  }

  function getActiveMapId() {
    return window.bluemap?.mapViewer?.map?.data?.id || state.mapId || "world";
  }

  function isProtectedMarker(mapId, setId, markerId) {
    const key = `${mapId}:${setId}:${markerId}`.toLowerCase();
    return state.protectedMarkers.some(p => p.toLowerCase() === key) ||
      (key === "world:1:1");
  }

  function compareLineNames(a, b) {
    const s1 = String(a ?? "");
    const s2 = String(b ?? "");
    let i = 0, j = 0;
    while (i < s1.length && j < s2.length) {
      const c1 = s1[i], c2 = s2[j];
      const d1 = c1 >= "0" && c1 <= "9";
      const d2 = c2 >= "0" && c2 <= "9";
      if (d1 && d2) {
        const start1 = i; while (i < s1.length && s1[i] >= "0" && s1[i] <= "9") i++;
        const start2 = j; while (j < s2.length && s2[j] >= "0" && s2[j] <= "9") j++;
        let z1 = start1; while (z1 < i - 1 && s1[z1] === "0") z1++;
        let z2 = start2; while (z2 < j - 1 && s2[z2] === "0") z2++;
        const len1 = i - z1, len2 = j - z2;
        if (len1 !== len2) return len1 - len2;
        for (let k = 0; k < len1; k++) {
          if (s1[z1 + k] !== s2[z2 + k]) return s1[z1 + k] < s2[z2 + k] ? -1 : 1;
        }
        if ((i - start1) !== (j - start2)) return (i - start1) - (j - start2);
      } else {
        const lc1 = c1.toLowerCase(), lc2 = c2.toLowerCase();
        if (lc1 !== lc2) return lc1 < lc2 ? -1 : 1;
        i++; j++;
      }
    }
    if (s1.length !== s2.length) return s1.length - s2.length;
    return s1 < s2 ? -1 : s1 > s2 ? 1 : 0;
  }

  function badgeTextColor(hex) {
    const clean = String(hex || "").replace("#", "");
    if (clean.length !== 6) return "#ffffff";
    const num = parseInt(clean, 16) || 0;
    const r = (num >> 16) & 255;
    const g = (num >> 8) & 255;
    const b = num & 255;
    return (0.299 * r + 0.587 * g + 0.114 * b) > 155 ? "#111827" : "#ffffff";
  }

  function renderTrainBadge(line) {
    const fg = badgeTextColor(line.color);
    return `<span class="bm-train-badge" style="background:${escapeHtml(line.color)};color:${fg};">${escapeHtml(line.name)}</span>`;
  }

  function stationIconMeta(lineIds) {
    const selected = (lineIds || [])
      .map(id => state.train.lines.find(l => l.id === id))
      .filter(Boolean)
      .sort((a, b) => compareLineNames(a.name, b.name));
    const count = Math.min(8, selected.length);
    const spec = count === 0
      ? "none"
      : selected.slice(0, count).map(l => l.color.replace("#", "").toLowerCase()).join("-");
    const width = count === 0 ? 24 : count === 1 ? 22 : 16 + count * 10;
    const height = count === 0 ? 24 : 22;
    return {
      icon: `api/bm-editor/station-icon/${spec}.svg`,
      anchorX: Math.floor(width / 2),
      anchorY: Math.floor(height / 2)
    };
  }

  function getSetLabel(setId) {
    const savedSet = state.markersMapId === getActiveMapId() ? state.existingMarkers?.[setId] : null;
    return savedSet?.label
      || Object.values(state.defaultSets).find(set => set.id === setId)?.label
      || (setId === "1" ? "SPAWN" : setId === "2" ? "Bases" : setId === "3" ? "Train" : setId);
  }

  function applySmartDefaultsForType(newType, preservePoints = true) {
    state.type = newType;
    const trainSetId = state.defaultSets.train?.id || "3";
    if (!state.setCustomEdited) {
      const standard = newType === "poi" ? "1" : newType === "station" ? trainSetId : "2";
      state.setId = state.role === "admin" ? state.defaultSets[newType]?.id || standard : standard;
      state.setLabel = getSetLabel(state.setId);
    }
    if (newType === "poi" || newType === "station") {
      if (newType === "station") {
        if (!state.editing && (state.label === "Base" || state.label === "SPAWN")) {
          state.label = "";
        }
      } else if (state.role === "admin" && !state.editing && (state.label === "Base" || !state.label)) {
        state.label = "SPAWN";
      }
      if (!preservePoints && state.points.length > 1) {
        state.points = [state.points[state.points.length - 1]];
      }
    } else if (state.role === "admin" && !state.editing) {
      if (state.label === "SPAWN" || !state.label) state.label = "Base";
    }
  }

  function startNewMarker(type = "shape") {
    state.editing = null;
    state.pendingCreate = null;
    state.draftMapId = null;
    state.setCustomEdited = false;
    state.points = [];
    state.holes = [];
    state.stationLines = [];
    state.quickLineName = "";
    state.label = (state.role === "guest" || type === "station") ? "" : "Base";
    state.detail = "";
    state.lineColorHex = state.defaultColor;
    state.autoLineColor = true;
    state.fillColorHex = state.defaultColor;
    state.poiColor = state.defaultColor;
    state.lineOpacity = 1;
    state.fillOpacity = 0.35;
    state.lineWidth = 2;
    state.depthTest = false;
    state.icon = "spawn.png";
    state.anchorX = 16;
    state.anchorY = 16;
    state.listed = true;
    state.minDistance = 0;
    state.maxDistance = 10000000;
    applySmartDefaultsForType(type, false);
  }

  function usesColorPin() {
    return state.role === "guest" || state.editing?.playerOwned === true;
  }

  function calculateCenterPosition(pts, fallbackY) {
    if (!pts || pts.length === 0) {
      return { x: 0, y: fallbackY || 64, z: 0 };
    }
    let minX = Infinity, maxX = -Infinity;
    let minZ = Infinity, maxZ = -Infinity;
    let sumY = 0;
    for (const p of pts) {
      if (p.x < minX) minX = p.x;
      if (p.x > maxX) maxX = p.x;
      if (p.z < minZ) minZ = p.z;
      if (p.z > maxZ) maxZ = p.z;
      sumY += (p.y ?? fallbackY ?? 64);
    }
    return {
      x: roundCoord((minX + maxX) / 2),
      y: roundCoord(fallbackY !== undefined ? fallbackY : sumY / pts.length),
      z: roundCoord((minZ + maxZ) / 2)
    };
  }

  /**
   * Builds the exact BlueMap Marker JSON object for the current editor state.
   */
  function buildMarkerObject() {
    const label = (state.label || "Marker").trim();
    const detail = (state.detail || label).trim();
    const minDistance = Number(state.minDistance) || 0.0;
    const maxDistance = Number(state.maxDistance) || 10000000.0;

    if (state.type === "station") {
      const pt = state.points[0] || { x: 0, y: 67, z: 0 };
      const meta = stationIconMeta(state.stationLines);
      return {
        classes: [],
        detail,
        icon: meta.icon,
        anchor: { x: meta.anchorX, y: meta.anchorY },
        minDistance,
        maxDistance,
        type: "poi",
        label,
        position: {
          x: roundCoord(pt.x),
          y: roundCoord(pt.y),
          z: roundCoord(pt.z)
        },
        sorting: 0,
        listed: !!state.listed
      };
    }

    if (state.type === "poi") {
      const pt = state.points[0] || { x: 0, y: 67, z: 0 };
      return {
        classes: [],
        detail,
        icon: usesColorPin() ? `api/bm-editor/poi-icon/${state.poiColor.slice(1)}.svg` : (state.icon || "spawn.png").trim(),
        anchor: {
          x: usesColorPin() ? 12 : Math.round(Number(state.anchorX) || 16),
          y: usesColorPin() ? 28 : Math.round(Number(state.anchorY) || 16)
        },
        minDistance,
        maxDistance,
        type: "poi",
        label,
        position: {
          x: roundCoord(pt.x),
          y: roundCoord(pt.y),
          z: roundCoord(pt.z)
        },
        sorting: 0,
        listed: !!state.listed
      };
    }

    if (state.type === "line") {
      const linePts = state.points.map(p => ({
        x: roundCoord(p.x),
        y: roundCoord(p.y),
        z: roundCoord(p.z)
      }));
      const center = calculateCenterPosition(linePts);
      return {
        detail,
        link: null,
        newTab: false,
        depthTest: !!state.depthTest,
        lineWidth: Math.max(1, Math.round(Number(state.lineWidth) || 2)),
        lineColor: hexToRgbaObj(currentLineColor(), state.lineOpacity),
        line: linePts,
        minDistance,
        maxDistance,
        type: "line",
        label,
        position: center,
        sorting: 0,
        listed: !!state.listed
      };
    }

    const shapePts = state.points.map(p => ({
      x: roundCoord(p.x),
      z: roundCoord(p.z)
    }));

    if (state.type === "extrude") {
      const minY = Number(state.shapeMinY) || 60.0;
      const maxY = Number(state.shapeMaxY) || 95.0;
      const center = calculateCenterPosition(state.points, (minY + maxY) / 2);
      return {
        detail,
        link: null,
        newTab: false,
        depthTest: !!state.depthTest,
        lineWidth: Math.max(1, Math.round(Number(state.lineWidth) || 2)),
        lineColor: hexToRgbaObj(currentLineColor(), state.lineOpacity),
        fillColor: hexToRgbaObj(state.fillColorHex, state.fillOpacity),
        holes: state.holes,
        shapeMinY: minY,
        shapeMaxY: maxY,
        shape: shapePts,
        minDistance,
        maxDistance,
        type: "extrude",
        label,
        position: center,
        sorting: 0,
        listed: !!state.listed
      };
    }

    // Default: "shape"
    const shapeY = Number(state.shapeY) || 67.0;
    const center = calculateCenterPosition(state.points, shapeY);
    return {
      detail,
      link: null,
      newTab: false,
      depthTest: !!state.depthTest,
      lineWidth: Math.max(1, Math.round(Number(state.lineWidth) || 2)),
      lineColor: hexToRgbaObj(currentLineColor(), state.lineOpacity),
      fillColor: hexToRgbaObj(state.fillColorHex, state.fillOpacity),
      holes: state.holes,
      shapeY,
      shape: shapePts,
      minDistance,
      maxDistance,
      type: "shape",
      label,
      position: center,
      sorting: 0,
      listed: !!state.listed
    };
  }

  function buildJsonExportText() {
    const sets = state.markersMapId === getActiveMapId() ? state.exportMarkers : {};
    const setId = state.setId;
    if (state.jsonMode === "single") {
      const saved = state.editing;
      const marker = saved && sets[saved.setId]?.markers?.[saved.id];
      return JSON.stringify(marker ? { [saved.id]: marker } : {}, null, 2);
    }
    if (state.jsonMode === "append") {
      return JSON.stringify(sets[setId] ? { [setId]: sets[setId] } : {}, null, 2);
    }
    return JSON.stringify(sets, null, 2);
  }

  /**
   * Toast notification using Popover API (manual) with fallback.
   */
  function showToast(message, variant = "success") {
    let stack = document.getElementById("bm-editor-toast-stack");
    if (!stack) {
      stack = document.createElement("div");
      stack.id = "bm-editor-toast-stack";
      document.body.appendChild(stack);
    }

    const toast = document.createElement("div");
    const supportsPopover = "popover" in HTMLElement.prototype;
    const toastId = "bm-toast-" + Date.now() + "-" + Math.floor(Math.random() * 1000);
    toast.id = toastId;

    if (supportsPopover) {
      toast.setAttribute("popover", "manual");
      toast.className = `bm-ed-toast ${variant}`;
    } else {
      toast.className = `bm-ed-toast-fallback bm-ed-toast ${variant}`;
    }

    const textSpan = document.createElement("span");
    textSpan.textContent = message;

    const closeBtn = document.createElement("button");
    closeBtn.type = "button";
    closeBtn.className = "bm-ed-toast-close";
    closeBtn.textContent = "✕";
    if (supportsPopover) {
      closeBtn.setAttribute("popovertarget", toastId);
      closeBtn.setAttribute("popovertargetaction", "hide");
    }
    closeBtn.addEventListener("click", () => {
      if (supportsPopover && typeof toast.hidePopover === "function") {
        try { toast.hidePopover(); } catch (_) {}
      }
      toast.remove();
    });

    toast.appendChild(textSpan);
    toast.appendChild(closeBtn);
    stack.appendChild(toast);

    if (supportsPopover && typeof toast.showPopover === "function") {
      try { toast.showPopover(); } catch (_) {}
    }

    setTimeout(() => {
      if (supportsPopover && typeof toast.hidePopover === "function") {
        try { toast.hidePopover(); } catch (_) {}
      }
      toast.remove();
    }, 3600);
  }

  function update3DPreview() {
    const viewer = window.bluemap?.mapViewer;
    const BM = window.BlueMap;
    if (!viewer?.markers || !BM) return;

    const visible = state.role && state.panelOpen && state.activeTab === "create"
      && state.draftMapId === getActiveMapId();
    if (pointDrag && (!visible || state.type !== pointDrag.type
        || state.points[pointDrag.index] !== pointDrag.point)) {
      stopPointDrag(true);
    }

    if (previewMarkerSet !== viewer.markers.markerSets.get(PREVIEW_SET_ID) || !previewMarkerSet) {
      previewMarkerSet = new BM.MarkerSet(PREVIEW_SET_ID);
      previewMarkerSet.data.label = "Editor Preview";
      previewMarkerSet.data.toggleable = false;
      viewer.markers.add(previewMarkerSet);
      previewVertices.length = 0;
    }

    const count = visible ? state.points.length : 0;
    while (previewVertices.length > count) {
      const { badge, cube } = previewVertices.pop();
      previewMarkerSet.remove(badge, cube);
    }
    for (let index = 0; index < count; index++) {
      if (!previewVertices[index]) previewVertices[index] = createPreviewVertex(BM, viewer, index);
      positionPreviewVertex(index);
    }
    updatePreviewMarker(count);
    syncSavedMarkerVisibility(viewer.markers);
    viewer.redraw();
  }

  function syncSavedMarkerVisibility(markerRoot) {
    const editing = state.editing;
    const hasPreview = markerRoot.markerSets.get(PREVIEW_SET_ID)?.markers.has(PREVIEW_MARKER_ID);
    const savedMarker = editing && hasPreview && state.draftMapId === getActiveMapId()
      ? markerRoot.markerSets.get(editing.setId)?.markers.get(editing.id)
      : undefined;
    if (savedMarker === hiddenSavedMarker?.marker) return;

    if (hiddenSavedMarker) {
      hiddenSavedMarker.marker.visible = hiddenSavedMarker.wasVisible;
      hiddenSavedMarker = null;
    }
    if (savedMarker) {
      hiddenSavedMarker = { marker: savedMarker, wasVisible: savedMarker.visible };
      savedMarker.visible = false;
    }
  }

  function createPreviewVertex(BM, viewer, index) {
    const badge = new BM.HtmlMarker(`bm-ed-vtx-${index + 1}`);
    badge.updateFromData({
      type: "html",
      html: `<div class="bm-editor-vertex-badge" title="Drag point ${index + 1}">${index + 1}</div>`,
      classes: [],
      listed: false
    });
    badge.elementObject.disableDepthTest = true;
    const handle = badge.element.firstElementChild;
    bindPointHandle(handle, viewer, BM.Three, index);

    const Three = BM.Three;
    vertexGeometry ??= new Three.BoxGeometry(1.03, 1.03, 1.03);
    vertexMaterial ??= new Three.MeshBasicMaterial({
      color: 0x22c55e, opacity: 0.55, transparent: true, depthTest: false
    });
    const cube = new Three.Mesh(vertexGeometry, vertexMaterial);
    cube.onClick = () => false;
    previewMarkerSet.add(cube, badge);
    return { badge, cube };
  }

  function positionPreviewVertex(index) {
    const point = state.points[index];
    const { badge, cube } = previewVertices[index];
    const y = state.type === "shape" ? Number(state.shapeY) || 67
      : state.type === "extrude" ? Number(state.shapeMaxY) || 95
      : point.y;
    badge.position.set(point.x, y + VERTEX_BADGE_OFFSET, point.z);
    cube.position.set(Math.floor(point.x) + 0.5, Math.floor(y) + 0.5, Math.floor(point.z) + 0.5);
  }

  function updatePreviewMarker(count) {
    const previous = previewMarkerSet.markers.get(PREVIEW_MARKER_ID);
    const minimum = (state.type === "poi" || state.type === "station") ? 1 : 2;
    if (count < minimum) {
      if (previous) previewMarkerSet.remove(previous);
      return;
    }

    let data = buildMarkerObject();
    if (count === 2 && (data.type === "shape" || data.type === "extrude")) {
      const y = (data.shapeMaxY ?? data.shapeY) + 0.05;
      data = {
        ...data,
        type: "line",
        line: data.shape.map(point => ({ ...point, y })),
        lineWidth: Math.max(2, data.lineWidth),
        depthTest: false
      };
    }
    const geometry = (previous?.border || previous?.line)?.geometry;
    previewMarkerSet.updateMarkerFromData(PREVIEW_MARKER_ID, { ...data, listed: false });
    const marker = previewMarkerSet.markers.get(PREVIEW_MARKER_ID);
    // BlueMap replaces line geometries without disposing them when points change.
    if (marker === previous && geometry !== (marker.border || marker.line)?.geometry) geometry?.dispose();
    marker.onClick = () => false;
  }

  function bindPointHandle(handle, viewer, Three, index) {
    // BlueMap also uses mouse and touch events for camera controls and map clicks.
    for (const type of ["mousedown", "touchstart", "click", "dblclick"]) {
      handle.addEventListener(type, event => event.stopPropagation());
    }
    handle.addEventListener("pointerdown", event => {
      event.stopPropagation();
      if (event.button !== 0 || !event.isPrimary || state.saving || pointDrag) return;
      event.preventDefault();

      const point = state.points[index];
      const raycaster = new Three.Raycaster();
      const plane = new Three.Plane(new Three.Vector3(0, 1, 0), -previewVertices[index].badge.position.y);
      const screen = new Three.Vector2();
      const project = (event, target) => {
        const bounds = viewer.rootElement.getBoundingClientRect();
        const x = (event.clientX - bounds.left) / bounds.width;
        const y = (event.clientY - bounds.top) / bounds.height;
        if (x < 0 || x > 1 || y < 0 || y > 1) return null;
        viewer.camera.updateMatrixWorld();
        raycaster.setFromCamera(screen.set(2 * x - 1, 1 - 2 * y), viewer.camera);
        return raycaster.ray.intersectPlane(plane, target);
      };
      const origin = project(event, new Three.Vector3());
      if (!origin) return;

      handle.setPointerCapture(event.pointerId);
      handle.classList.add("is-dragging");
      pointDrag = {
        handle, viewer, index, point, type: state.type, pointerId: event.pointerId,
        project, origin, hit: new Three.Vector3(), x: point.x, z: point.z,
        clientX: event.clientX, clientY: event.clientY, moved: false, frame: 0, event: null
      };
    });

    handle.addEventListener("pointermove", event => {
      const drag = pointDrag;
      if (drag?.pointerId !== event.pointerId) return;
      event.stopPropagation();
      drag.event = event;
      if (!drag.frame) {
        drag.frame = requestAnimationFrame(() => {
          drag.frame = 0;
          updateDraggedPoint(drag, drag.event);
        });
      }
    });

    for (const type of ["pointerup", "pointercancel", "lostpointercapture"]) {
      handle.addEventListener(type, event => {
        const drag = pointDrag;
        if (drag?.pointerId !== event.pointerId) return;
        event.stopPropagation();
        const cancelled = event.type !== "pointerup";
        if (!cancelled) updateDraggedPoint(drag, event);
        stopPointDrag(cancelled);
        if (cancelled && drag.moved) {
          update3DPreview();
          syncPointInputs(drag.index);
        }
      });
    }
  }

  function updateDraggedPoint(drag, event) {
    if (!drag.moved && Math.hypot(event.clientX - drag.clientX, event.clientY - drag.clientY) < 3) return;
    const hit = drag.project(event, drag.hit);
    if (!hit) return;

    drag.moved = true;
    const offset = state.snapCenter ? 0.5 : 0;
    const x = Math.floor(drag.x + (hit.x - drag.origin.x)) + offset;
    const z = Math.floor(drag.z + (hit.z - drag.origin.z)) + offset;
    if (x === drag.point.x && z === drag.point.z) return;
    drag.point.x = x;
    drag.point.z = z;
    positionPreviewVertex(drag.index);
    updatePreviewMarker(state.points.length);
    syncPointInputs(drag.index);
    drag.viewer.redraw();
  }

  function syncPointInputs(index) {
    const row = document.querySelector(`#bm-editor-left-panel [data-pt-index="${index}"]`);
    if (!row) return;
    row.querySelector(".bm-ed-pt-x").value = state.points[index].x;
    row.querySelector(".bm-ed-pt-z").value = state.points[index].z;
  }

  function stopPointDrag(cancelled) {
    const drag = pointDrag;
    pointDrag = null;
    cancelAnimationFrame(drag.frame);
    if (cancelled) {
      drag.point.x = drag.x;
      drag.point.z = drag.z;
    }
    drag.handle.classList.remove("is-dragging");
    if (drag.handle.hasPointerCapture(drag.pointerId)) drag.handle.releasePointerCapture(drag.pointerId);
  }

  function authHeaders() {
    if (state.role === "admin") return { "X-BM-Token": state.adminToken };
    if (state.session) return { Authorization: `Bearer ${state.session}` };
    return {};
  }

  async function editorRequest(path, { method = "GET", data, headers = authHeaders() } = {}) {
    if (data) {
      // BlueMap 5.29 can consume a coalesced body while reading the request headers.
      const bytes = new TextEncoder().encode(JSON.stringify(data));
      let raw = "";
      for (const byte of bytes) raw += String.fromCharCode(byte);
      headers = { ...headers, "X-BM-Payload": btoa(raw) };
    }
    const response = await fetch(`/api/bm-editor/${path}`, {
      method,
      cache: "no-store",
      headers
    });
    const result = await response.json();
    if (!response.ok || result.ok === false) {
      const error = new Error(result.error || `HTTP ${response.status}`);
      error.status = response.status;
      error.code = result.code;
      throw error;
    }
    return result;
  }

  async function signIn(mode, resume = false) {
    if (state.signingIn) return;
    state.signingIn = true;
    state.loginError = "";
    renderLeftPanel();
    try {
      let identity;
      if (mode === "admin") {
        const token = state.editToken.trim();
        if (!token) throw new Error("Enter your admin token.");
        identity = await editorRequest("verify", { method: "POST", headers: { "X-BM-Token": token } });
        state.adminToken = token;
        state.session = "";
        try {
          if (adminPage) localStorage.setItem(TOKEN_STORAGE_KEY, token);
          sessionStorage.removeItem(SESSION_STORAGE_KEY);
        } catch (_) {}
      } else {
        const username = state.loginName.trim();
        if (!resume && !username) throw new Error("Enter your Minecraft name.");
        identity = resume ? await editorRequest("session")
          : await editorRequest("login", { method: "POST", data: { username }, headers: {} });
        state.session = identity.session || state.session;
        try { sessionStorage.setItem(SESSION_STORAGE_KEY, state.session); } catch (_) {}
      }
      state.role = identity.role;
      state.username = identity.username;
      state.defaultColor = identity.defaultColor || "#3b82f6";
      state.activeTab = "create";
      startNewMarker();
      refreshServerData();
    } catch (error) {
      state.loginError = error.message;
      if (resume && (error.status === 401 || error.status === 403)) {
        state.session = "";
        try { sessionStorage.removeItem(SESSION_STORAGE_KEY); } catch (_) {}
      }
    } finally {
      state.signingIn = false;
      renderLeftPanel();
    }
  }

  function clearLogin(message = "") {
    refreshSequence++;
    state.role = null;
    state.adminToken = "";
    state.editToken = "";
    state.session = "";
    state.defaultColor = "#3b82f6";
    state.loginMode = defaultLoginMode;
    state.loginError = message;
    state.existingMarkers = {};
    state.exportMarkers = {};
    state.markersMapId = null;
    try {
      if (adminPage) localStorage.removeItem(TOKEN_STORAGE_KEY);
      sessionStorage.removeItem(SESSION_STORAGE_KEY);
    } catch (_) {}
    startNewMarker();
    update3DPreview();
    renderLeftPanel();
  }

  function signOut() {
    if (state.session) editorRequest("logout", { method: "POST" }).catch(() => {});
    clearLogin();
  }

  async function loadEditorSettings() {
    try {
      const data = await editorRequest("status");
      state.mapId = data.defaultMap || state.mapId;
      if (data.defaultSets) state.defaultSets = data.defaultSets;
      if (data.trainDefaults) {
        state.train.settings = { ...data.trainDefaults };
        state.trainSettingsSpacing = data.trainDefaults.lineSpacing;
        state.trainSettingsWidth = data.trainDefaults.lineWidth;
        state.trainSettingsStyle = data.trainDefaults.routeStyle;
      }
      if (data.icons?.length) state.availableIcons = data.icons;
      if (data.protectedMarkers) state.protectedMarkers = data.protectedMarkers;
    } catch (error) {
      showToast(`Could not load editor settings: ${error.message}`, "error");
    }
  }

  async function refreshServerData() {
    if (!state.role) return;
    const mapId = getActiveMapId();
    const sequence = ++refreshSequence;
    const query = `?map=${encodeURIComponent(mapId)}`;
    try {
      const [editorData, exportData] = await Promise.all([
        editorRequest(`claims${query}`),
        state.role === "admin" ? editorRequest(`markers${query}`) : Promise.resolve({})
      ]);
      if (sequence !== refreshSequence || mapId !== getActiveMapId()) return;
      state.existingMarkers = editorData.sets;
      if (editorData.train) {
        applyTrainData(editorData.train, state.activeTab !== "train");
      }
      state.exportMarkers = exportData;
      state.markersMapId = mapId;
      renderLeftPanel();
    } catch (error) {
      if (sequence !== refreshSequence) return;
      if (error.status === 401) clearLogin(error.message);
      else showToast(`Could not load claims: ${error.message}`, "error");
    }
  }

  function applyTrainData(trainData, syncSettingsInputs = true) {
    if (!trainData) return;
    state.train = {
      lines: Array.isArray(trainData.lines) ? trainData.lines : [],
      stations: Array.isArray(trainData.stations) ? trainData.stations : [],
      settings: trainData.settings || { lineSpacing: 6, lineWidth: 4, routeStyle: "octilinear" },
      setId: trainData.setId || "3",
      setLabel: trainData.setLabel || "Train"
    };
    const validIds = new Set(state.train.lines.map(l => l.id));
    state.stationLines = state.stationLines.filter(id => validIds.has(id));
    if (syncSettingsInputs) {
      state.trainSettingsSpacing = state.train.settings.lineSpacing;
      state.trainSettingsWidth = state.train.settings.lineWidth;
      state.trainSettingsStyle = state.train.settings.routeStyle;
    }
  }

  async function saveTrainLineRequest(payload) {
    const mapId = getActiveMapId();
    state.saving = true;
    renderLeftPanel();
    try {
      const data = await editorRequest("train/line/upsert", {
        method: "POST",
        data: { mapId, ...payload }
      });
      if (data.train) applyTrainData(data.train, false);
      await refreshMapMarkers(mapId);
      return data;
    } finally {
      state.saving = false;
      update3DPreview();
      renderLeftPanel();
    }
  }

  async function deleteTrainLineRequest(lineId) {
    const mapId = getActiveMapId();
    state.saving = true;
    renderLeftPanel();
    try {
      const data = await editorRequest("train/line/delete", {
        method: "POST",
        data: { mapId, lineId }
      });
      if (data.train) applyTrainData(data.train, false);
      if (state.editingTrainLineId === lineId) {
        state.editingTrainLineId = null;
        state.trainLineName = "";
        state.trainLineLoop = false;
      }
      await Promise.all([refreshMapMarkers(mapId), refreshServerData()]);
      showToast("Deleted train line.");
    } catch (error) {
      handleMutationError("Could not delete train line", error);
    } finally {
      state.saving = false;
      update3DPreview();
      renderLeftPanel();
    }
  }

  async function saveTrainSettingsRequest() {
    const mapId = getActiveMapId();
    state.saving = true;
    renderLeftPanel();
    try {
      const data = await editorRequest("train/settings", {
        method: "POST",
        data: {
          mapId,
          lineSpacing: Number(state.trainSettingsSpacing) || 6,
          lineWidth: Math.round(Number(state.trainSettingsWidth) || 4),
          routeStyle: state.trainSettingsStyle || "octilinear"
        }
      });
      if (data.train) applyTrainData(data.train, true);
      await refreshMapMarkers(mapId);
      showToast("Updated train network style.");
    } catch (error) {
      handleMutationError("Could not update train settings", error);
    } finally {
      state.saving = false;
      renderLeftPanel();
    }
  }

  async function refreshMapMarkers(mapId) {
    try {
      const response = await fetch(`maps/${encodeURIComponent(mapId)}/live/markers.json`, { cache: "no-store" });
      if (!response.ok) return;
      const markers = await response.json();
      if (mapId !== getActiveMapId()) return;
      window.bluemap?.markerFileManager?.updateFromData(markers);
      window.bluemap?.mapViewer?.redraw();
    } catch (_) {
      // BlueMap also refreshes this marker data through its normal live updates.
    }
  }

  function newRequestId() {
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 15) | 64;
    bytes[8] = (bytes[8] & 63) | 128;
    const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, "0")).join("");
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
  }

  async function submitMarkerToServer() {
    if (!state.role || state.saving || pointDrag) return;
    const mapId = getActiveMapId();
    if (state.draftMapId && state.draftMapId !== mapId) {
      showToast("Return to the draft's map or start a new marker.", "error");
      return;
    }
    if (!state.label.trim()) {
      showToast(state.type === "station" ? "Enter a name for the station." : "Enter a name for the claim.", "error");
      return;
    }
    const minPoints = (state.type === "poi" || state.type === "station") ? 1 : state.type === "line" ? 2 : 3;
    if (state.points.length < minPoints) {
      showToast(`Select at least ${minPoints} point${minPoints === 1 ? "" : "s"} on the map.`, "error");
      return;
    }

    const marker = buildMarkerObject();
    const isStation = state.type === "station";
    const payload = {
      mapId, setId: state.setId, marker,
      color: (state.type === "poi" || isStation) ? state.poiColor : state.type === "line" ? state.lineColorHex : state.fillColorHex
    };
    if (isStation) {
      payload.kind = "station";
      payload.trainLines = [...state.stationLines];
    }
    if (state.role === "admin" && state.setLabel.trim()) payload.setLabel = state.setLabel.trim();
    if (state.editing) {
      payload.markerId = state.editing.id;
      if (state.editing.revision == null) payload.legacy = true;
      else payload.revision = state.editing.revision;
    } else {
      const draft = JSON.stringify(payload);
      if (state.pendingCreate?.draft !== draft) {
        state.pendingCreate = { draft, requestId: newRequestId() };
      }
      payload.requestId = state.pendingCreate.requestId;
    }

    state.saving = true;
    renderLeftPanel();
    try {
      const data = await editorRequest("upsert", { method: "POST", data: payload });
      showToast(`Saved “${marker.label}” to BlueMap.`);
      await Promise.all([refreshMapMarkers(data.mapId), refreshServerData()]);
      startNewMarker(state.type);
    } catch (error) {
      handleMutationError("Could not save claim", error);
    } finally {
      state.saving = false;
      update3DPreview();
      renderLeftPanel();
    }
  }

  function handleMutationError(label, error) {
    if (error.status === 401) {
      clearLogin(error.message);
      return;
    }
    showToast(`${label}: ${error.message}`, "error");
    if (error.code === "revision_conflict") refreshServerData();
  }

  async function deleteSavedMarker(mapId, setId, markerId) {
    if (!state.role || state.saving || mapId !== getActiveMapId() || mapId !== state.markersMapId) return;
    const marker = state.existingMarkers[setId]?.markers?.[markerId];
    if (!marker || (!marker.claim && isProtectedMarker(mapId, setId, markerId))) return;
    const data = { mapId, setId, markerId };
    if (marker.claim) data.revision = marker.claim.revision;
    else data.legacy = true;
    state.saving = true;
    renderLeftPanel();
    try {
      await editorRequest("delete", { method: "POST", data });
      if (state.editing?.id === markerId && state.editing.setId === setId) startNewMarker();
      showToast(`Deleted “${marker.label || markerId}”.`);
      await Promise.all([refreshMapMarkers(mapId), refreshServerData()]);
    } catch (error) {
      handleMutationError("Could not delete claim", error);
    } finally {
      state.saving = false;
      update3DPreview();
      renderLeftPanel();
    }
  }

  function addBlockPoint(rawBlock) {
    if (!state.role || state.saving) return;
    const mapId = getActiveMapId();
    if (state.draftMapId && state.draftMapId !== mapId) {
      showToast("Return to the draft's map or start a new marker.", "error");
      return;
    }
    state.draftMapId = mapId;
    const offset = state.snapCenter ? 0.5 : 0;
    const pt = {
      x: roundCoord(Number(rawBlock.x) + offset),
      y: roundCoord(Number(rawBlock.y ?? state.shapeY ?? 67)),
      z: roundCoord(Number(rawBlock.z) + offset)
    };

    if (state.points.length === 0 && rawBlock.hasY) {
      state.shapeY = Math.round(Number(rawBlock.y));
      state.shapeMinY = Math.round(Number(rawBlock.y)) - 2;
      state.shapeMaxY = Math.round(Number(rawBlock.y)) + 20;
    }

    if (state.type === "poi" || state.type === "station") {
      state.points = [pt];
    } else {
      state.points.push(pt);
    }

    update3DPreview();
    renderLeftPanel();
  }

  function stopMapEventPropagation(el) {
    for (const evtName of [
      "pointerdown", "pointerup", "mousedown", "mouseup", "click", "dblclick",
      "touchstart", "touchend", "wheel", "contextmenu",
      "keydown", "keyup", "keypress"
    ]) {
      el.addEventListener(evtName, e => e.stopPropagation());
    }
    el.addEventListener("focusin", () => {
      // Stop any active BlueMap keyboard movement when focusing an input inside our UI
      window.dispatchEvent(new Event("blur"));
    });
  }

  /**
   * Injects "+ Add Marker" & type selector into BlueMap's block click popup (#bm-marker-bm-popup).
   */
  function decorateBlockPopup(clickedBlock) {
    const popupEl = window.bluemap?.popupMarker?.element;
    if (!popupEl) return;

    const oldBox = popupEl.querySelector(".bm-popup-editor-box");
    if (oldBox) oldBox.remove();
    if (!state.role || state.saving) return;

    const box = document.createElement("div");
    box.className = "bm-popup-editor-box";
    stopMapEventPropagation(box);

    if (state.panelOpen && state.activeTab === "create" && state.pickingEnabled) {
      const statusRow = document.createElement("div");
      statusRow.className = "bm-popup-picking-status";
      const count = state.points.length;
      const lastPt = state.points[count - 1] || clickedBlock;
      statusRow.innerHTML = `<span>✓ Point #${count} (${lastPt.x}, ${lastPt.y}, ${lastPt.z})</span>`;

      const undoBtn = document.createElement("button");
      undoBtn.type = "button";
      undoBtn.className = "bm-popup-mini-btn";
      undoBtn.textContent = "↩ Undo";
      undoBtn.addEventListener("click", e => {
        e.stopPropagation();
        state.points.pop();
        update3DPreview();
        renderLeftPanel();
        window.bluemap?.popupMarker?.close();
      });

      statusRow.appendChild(undoBtn);
      box.appendChild(statusRow);
      popupEl.appendChild(box);
      return;
    }

    const addBtn = document.createElement("button");
    addBtn.type = "button";
    addBtn.id = "bm-popup-add-marker-btn";
    addBtn.className = "bm-popup-btn";
    addBtn.textContent = "＋ Add Marker";

    const typeGrid = document.createElement("div");
    typeGrid.className = "bm-popup-type-grid";
    typeGrid.hidden = true;

    const types = [
      { id: "shape", label: "⬡ Shape" },
      { id: "extrude", label: "⬢ Extrude" },
      { id: "poi", label: "📍 POI" },
      { id: "line", label: "╱ Line" },
      { id: "station", label: "🚇 Station" }
    ];

    types.forEach(t => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "bm-popup-type-btn";
      btn.dataset.bmType = t.id;
      btn.textContent = t.label;
      btn.addEventListener("click", e => {
        e.stopPropagation();
        startNewMarker(t.id);
        state.panelOpen = true;
        state.activeTab = "create";
        state.pickingEnabled = true;
        addBlockPoint(clickedBlock);
        openLeftPanel();
      });
      typeGrid.appendChild(btn);
    });

    addBtn.addEventListener("click", e => {
      e.stopPropagation();
      typeGrid.hidden = !typeGrid.hidden;
      addBtn.textContent = typeGrid.hidden ? "＋ Add Marker" : "▾ Select Marker Type:";
    });

    box.appendChild(addBtn);
    box.appendChild(typeGrid);
    popupEl.appendChild(box);
  }

  /**
   * Builds and updates the Persistent Left Window (#bm-editor-left-panel).
   */
  function ensureLeftPanelExists() {
    let launcher = document.getElementById("bm-editor-launcher-btn");
    if (!launcher) {
      launcher = document.createElement("button");
      launcher.type = "button";
      launcher.id = "bm-editor-launcher-btn";
      launcher.innerHTML = `<span>⬡ Marker Studio</span>`;
      launcher.title = "Open BlueMap Marker Studio";
      launcher.addEventListener("click", () => {
        state.panelOpen = true;
        openLeftPanel();
      });
      document.body.appendChild(launcher);
    }

    let panel = document.getElementById("bm-editor-left-panel");
    if (!panel) {
      panel = document.createElement("aside");
      panel.id = "bm-editor-left-panel";
      panel.hidden = true;
      stopMapEventPropagation(panel);
      document.body.appendChild(panel);
    }
    return { launcher, panel };
  }

  function openLeftPanel() {
    const { launcher, panel } = ensureLeftPanelExists();
    state.panelOpen = true;
    launcher.hidden = true;
    panel.hidden = false;
    refreshServerData();
    update3DPreview();
    renderLeftPanel();
  }

  function closeLeftPanel() {
    const { launcher, panel } = ensureLeftPanelExists();
    state.panelOpen = false;
    panel.hidden = true;
    launcher.hidden = false;
    update3DPreview();
  }

  function renderLogin(panel) {
    const guest = usersPage && state.loginMode === "guest";
    panel.innerHTML = `
      <div class="bm-ed-header">
        <div class="bm-ed-title-wrap"><span>⬡ Marker Studio</span></div>
        <button type="button" class="bm-ed-icon-btn" data-close-editor aria-label="Close Studio">✕</button>
      </div>
      <form class="bm-ed-token-bar" id="bm-ed-login-form">
        <div class="bm-ed-field">
          <label for="bm-ed-sign-in-input">${guest ? "Minecraft name" : "Admin token"}</label>
          <input id="bm-ed-sign-in-input"
            type="${guest ? "text" : "password"}"
            value="${escapeHtml(guest ? state.loginName : state.editToken)}"
            autocomplete="${guest ? "username" : "off"}" ${guest ? 'maxlength="16"' : ""} spellcheck="false" required>
        </div>
        ${state.loginError ? `<p class="bm-ed-login-error" role="alert">${escapeHtml(state.loginError)}</p>` : ""}
        <div class="bm-ed-btn-row">
          <button type="submit" class="bm-ed-btn-secondary" ${state.signingIn ? "disabled" : ""}>Sign in</button>
          ${usersPage
            ? `<button type="button" class="bm-ed-btn-secondary" id="bm-ed-login-mode" ${state.signingIn ? "disabled" : ""}>
                 ${guest ? "Use admin token" : "Use Minecraft name"}
               </button>`
            : `<a class="bm-ed-link" href="/users">Sign in with a Minecraft name</a>`}
        </div>
      </form>
    `;
    const input = panel.querySelector("#bm-ed-sign-in-input");
    input.addEventListener("input", () => {
      if (guest) state.loginName = input.value;
      else state.editToken = input.value;
    });
    panel.querySelector("#bm-ed-login-form").addEventListener("submit", event => {
      event.preventDefault();
      signIn(guest ? "guest" : "admin");
    });
    panel.querySelector("#bm-ed-login-mode")?.addEventListener("click", () => {
      state.loginMode = guest ? "admin" : "guest";
      state.loginError = "";
      renderLeftPanel();
      panel.querySelector("#bm-ed-sign-in-input").focus();
    });
    panel.querySelector("[data-close-editor]").addEventListener("click", closeLeftPanel);
  }

  function renderLeftPanel() {
    const { launcher, panel } = ensureLeftPanelExists();
    launcher.hidden = state.panelOpen;
    panel.hidden = !state.panelOpen;
    if (!state.panelOpen) return;
    if (!state.role) {
      renderLogin(panel);
      return;
    }

    const mapId = getActiveMapId();
    const admin = state.role === "admin";
    const trainSetId = state.defaultSets.train?.id || "3";
    const existingSetEntries = state.markersMapId === mapId ? Object.entries(state.existingMarkers) : [];
    const setIds = new Set(["1", "2", trainSetId]);
    if (admin) {
      existingSetEntries.forEach(([id]) => setIds.add(id));
      Object.values(state.defaultSets).forEach(set => setIds.add(set.id));
    }
    setIds.add(state.setId);
    const setOptionsHtml = Array.from(setIds, id => {
      const label = id === "1" ? "POI" : id === "2" ? "Bases" : id === trainSetId ? (state.defaultSets.train?.label || "Train") : getSetLabel(id);
      return `<option value="${escapeHtml(id)}" ${state.setId === id ? "selected" : ""}>
        ${escapeHtml(id)} – ${escapeHtml(label)}</option>`;
    }).join("");

    const pointsHtml = state.points.length === 0
      ? `<div style="font-size:0.76rem;color:var(--bm-ed-muted);text-align:center;padding:0.45rem 0;">Left-click any block on the map to add positions.</div>`
      : state.points.map((pt, i) => `
          <div class="bm-ed-point-item" data-pt-index="${i}">
            <span class="bm-ed-point-idx">${i + 1}</span>
            <input type="number" step="0.5" class="bm-ed-pt-x" data-idx="${i}" value="${pt.x}" title="X coordinate">
            <input type="number" step="1" class="bm-ed-pt-y" data-idx="${i}" value="${pt.y}" title="Y coordinate">
            <input type="number" step="0.5" class="bm-ed-pt-z" data-idx="${i}" value="${pt.z}" title="Z coordinate">
            <button type="button" class="bm-ed-point-del" data-del-idx="${i}" title="Remove point #${i + 1}">✕</button>
          </div>
        `).join("");

    let typeSpecificHtml = "";
    if (state.type === "station") {
      const lineTogglesHtml = state.train.lines.length === 0
        ? `<div class="bm-ed-point-hint">No train lines yet. Create one below (e.g. U8).</div>`
        : `<div class="bm-train-line-picker">${state.train.lines.map(line => {
            const active = state.stationLines.includes(line.id);
            return `<button type="button" class="bm-train-line-toggle ${active ? "active" : ""}" data-toggle-station-line="${escapeHtml(line.id)}" style="--bm-line-color:${escapeHtml(line.color)};">
              <span class="bm-train-check">${active ? "✓" : ""}</span>
              ${renderTrainBadge(line)}
            </button>`;
          }).join("")}</div>`;
      const swatchesHtml = SSB_COLOR_PRESETS.map(c =>
        `<button type="button" class="bm-train-swatch ${state.quickLineColor.toLowerCase() === c ? "active" : ""}" data-quick-color="${c}" style="background:${c};" title="${c}" aria-label="Color ${c}"></button>`
      ).join("");
      typeSpecificHtml = `
        <div class="bm-ed-section">
          <div class="bm-ed-section-title">
            <span>Train Lines at this Station</span>
            <span>${state.stationLines.length} selected</span>
          </div>
          ${lineTogglesHtml}
          <div class="bm-train-quick-add">
            <div class="bm-ed-field" style="flex:1;">
              <label for="bm-train-quick-name">Quick-add new line</label>
              <div class="bm-ed-btn-row">
                <input id="bm-train-quick-name" type="text" maxlength="${MAX_LINE_NAME_LENGTH}" value="${escapeHtml(state.quickLineName)}" placeholder="e.g. U8">
                <input id="bm-train-quick-color" type="color" value="${escapeHtml(state.quickLineColor)}" title="Line color">
                <button type="button" id="bm-train-quick-add-btn" class="bm-ed-btn-secondary" style="flex:0 0 auto;white-space:nowrap;">+ Add</button>
              </div>
            </div>
            <div class="bm-train-swatches">${swatchesHtml}</div>
          </div>
        </div>
      `;
    } else if (state.type === "poi" && usesColorPin()) {
      typeSpecificHtml = `
        <div class="bm-ed-section">
          <div class="bm-ed-field">
            <label for="bm-ed-poi-color">Pin color</label>
            <input id="bm-ed-poi-color" type="color" value="${escapeHtml(state.poiColor)}">
          </div>
        </div>`;
    } else if (state.type === "poi") {
      const iconChips = state.availableIcons.map(ic =>
        `<button type="button" class="bm-ed-chip" data-icon-pick="${escapeHtml(ic)}">${escapeHtml(ic)}</button>`
      ).join("");
      typeSpecificHtml = `
        <div class="bm-ed-section">
          <div class="bm-ed-section-title"><span>POI Icon & Anchor</span></div>
          <div class="bm-ed-field">
            <label for="bm-ed-icon-input">Icon Path / URL</label>
            <input id="bm-ed-icon-input" type="text" maxlength="${MAX_TEXT_LENGTH}" value="${escapeHtml(state.icon)}" placeholder="spawn.png">
          </div>
          <div class="bm-ed-icon-chips">${iconChips}</div>
          <div class="bm-ed-grid-2">
            <div class="bm-ed-field">
              <label for="bm-ed-anchor-x">Anchor X (px)</label>
              <input id="bm-ed-anchor-x" type="number" value="${state.anchorX}">
            </div>
            <div class="bm-ed-field">
              <label for="bm-ed-anchor-y">Anchor Y (px)</label>
              <input id="bm-ed-anchor-y" type="number" value="${state.anchorY}">
            </div>
          </div>
        </div>
      `;
    } else {
      const heightInputsHtml = state.type === "extrude"
        ? `
          <div class="bm-ed-grid-2">
            <div class="bm-ed-field">
              <label for="bm-ed-min-y">Bottom Y (shapeMinY)</label>
              <input id="bm-ed-min-y" type="number" step="1" value="${state.shapeMinY}">
            </div>
            <div class="bm-ed-field">
              <label for="bm-ed-max-y">Top Y (shapeMaxY)</label>
              <input id="bm-ed-max-y" type="number" step="1" value="${state.shapeMaxY}">
            </div>
          </div>
        `
        : state.type === "shape"
        ? `
          <div class="bm-ed-grid-2">
            <div class="bm-ed-field">
              <label for="bm-ed-shape-y">Height Y (shapeY)</label>
              <input id="bm-ed-shape-y" type="number" step="1" value="${state.shapeY}">
            </div>
            <div class="bm-ed-field">
              <label for="bm-ed-line-width">Line Width (px)</label>
              <input id="bm-ed-line-width" type="number" min="1" max="20" value="${state.lineWidth}">
            </div>
          </div>
        `
        : `
          <div class="bm-ed-field">
            <label for="bm-ed-line-width">Line Width (px)</label>
            <input id="bm-ed-line-width" type="number" min="1" max="20" value="${state.lineWidth}">
          </div>
        `;

      const fillRowHtml = state.type !== "line"
        ? `
          <div class="bm-ed-field">
            <label>Fill Color & Opacity (${Math.round(state.fillOpacity * 100)}%)</label>
            <div class="bm-ed-color-row">
              <input id="bm-ed-fill-color" type="color" value="${state.fillColorHex}">
              <input id="bm-ed-fill-opacity" type="range" min="0" max="1" step="0.05" value="${state.fillOpacity}">
            </div>
          </div>
        `
        : "";

      const strokeLabel = state.type === "line" ? "Line" : "Border";
      typeSpecificHtml = `
        <div class="bm-ed-section">
          <div class="bm-ed-section-title"><span>Style & Elevation</span></div>
          ${heightInputsHtml}
          ${fillRowHtml}
          <div class="bm-ed-field">
            <label>${strokeLabel} Color & Opacity (${Math.round(state.lineOpacity * 100)}%)</label>
            <div class="bm-ed-color-row">
              <input id="bm-ed-line-color" type="color" aria-label="${strokeLabel} color" value="${currentLineColor()}">
              <input id="bm-ed-line-opacity" type="range" min="0" max="1" step="0.05" value="${state.lineOpacity}">
            </div>
            ${state.type !== "line" ? `<label class="bm-ed-checkbox-label">
              <input id="bm-ed-auto-line-color" type="checkbox" ${state.autoLineColor ? "checked" : ""}>
              <span>Match border to fill</span>
            </label>` : ""}
          </div>
          <div class="bm-ed-checkbox-row">
            <label class="bm-ed-checkbox-label">
              <input id="bm-ed-depth-test" type="checkbox" ${state.depthTest ? "checked" : ""}>
              <span>3D Depth Test (hide behind terrain)</span>
            </label>
          </div>
        </div>
      `;
    }

    // Saved Markers Tab HTML
    const savedSetsHtml = existingSetEntries.length === 0
      ? `<div style="color:var(--bm-ed-muted);text-align:center;padding:1rem;">No marker sets found on this map.</div>`
      : existingSetEntries.map(([sId, sObj]) => {
          const mEntries = Object.entries(sObj?.markers || {});
          const mListHtml = mEntries.length === 0
            ? `<div style="font-size:0.74rem;color:var(--bm-ed-muted);padding:0.2rem 0.4rem;">Empty set (0 markers)</div>`
            : mEntries.map(([mId, mObj]) => {
                const prot = !mObj.claim && isProtectedMarker(mapId, sId, mId);
                const supported = ["poi", "shape", "extrude", "line"].includes(mObj.type);
                const isStation = mObj.claim?.kind === "station";
                const servingBadges = isStation && Array.isArray(mObj.claim?.trainLines) && mObj.claim.trainLines.length
                  ? `<div class="bm-train-saved-badges">${mObj.claim.trainLines.map(lid => {
                      const line = state.train.lines.find(l => l.id === lid);
                      return line ? renderTrainBadge(line) : "";
                    }).join("")}</div>`
                  : "";
                return `
                  <div class="bm-ed-saved-marker">
                    <div>
                      <strong>#${escapeHtml(mId)} ${escapeHtml(mObj.label || mId)}</strong>
                      <span style="font-size:0.7rem;color:var(--bm-ed-muted);margin-left:0.3rem;">(${isStation ? "Station" : escapeHtml(mObj.type || "marker")})</span>
                      ${servingBadges}
                      ${admin && mObj.claim ? `<small>${escapeHtml(mObj.claim.username)}</small>` : ""}
                    </div>
                    <div class="bm-ed-saved-actions">
                      <button type="button" class="bm-popup-mini-btn" data-fly-set="${escapeHtml(sId)}" data-fly-id="${escapeHtml(mId)}" title="Fly to marker">🎯</button>
                      ${!prot && supported ? `<button type="button" class="bm-popup-mini-btn" data-edit-set="${escapeHtml(sId)}" data-edit-id="${escapeHtml(mId)}" title="Load into editor">✎</button>` : ""}
                      ${prot
                        ? `<span title="Protected Marker" style="font-size:0.75rem;padding:0 0.25rem;">🔒</span>`
                        : `<button type="button" class="bm-popup-mini-btn" data-del-set="${escapeHtml(sId)}" data-del-id="${escapeHtml(mId)}" title="Delete marker" ${state.saving ? "disabled" : ""}>🗑</button>`
                      }
                    </div>
                  </div>
                `;
              }).join("");
          return `
            <div class="bm-ed-saved-set">
              <div class="bm-ed-section-title">
                <span>Set "${escapeHtml(sId)}" — ${escapeHtml(sObj?.label || sId)}</span>
                <span>${mEntries.length}</span>
              </div>
              ${mListHtml}
            </div>
          `;
        }).join("");

    panel.innerHTML = `
      <div class="bm-ed-header">
        <div class="bm-ed-title-wrap">
          <span>⬡ Marker Studio</span>
          <span class="bm-ed-map-badge">${escapeHtml(mapId)}</span>
        </div>
        <div class="bm-ed-header-actions">
          <button type="button" id="bm-ed-header-check-btn" class="bm-ed-check-btn"
            ${state.activeTab !== "create" ? "hidden" : ""} ${state.saving ? "disabled" : ""}>
            ✓ Save
          </button>
          <button type="button" id="bm-ed-close-btn" class="bm-ed-icon-btn" title="Close Studio">✕</button>
        </div>
      </div>

      <div class="bm-ed-tabs">
        <button type="button" class="bm-ed-tab ${state.activeTab === "create" ? "active" : ""}" data-tab="create">
          ＋ Create
        </button>
        <button type="button" class="bm-ed-tab ${state.activeTab === "train" ? "active" : ""}" data-tab="train">
          🚇 Lines
        </button>
        <button type="button" class="bm-ed-tab ${state.activeTab === "saved" ? "active" : ""}" data-tab="saved">
          ${admin ? "Saved" : "My claims"}
        </button>
      </div>

      <div class="bm-ed-token-bar bm-ed-token-top">
        <span>${escapeHtml(state.username)}</span>
        <button type="button" id="bm-ed-logout" class="bm-popup-mini-btn" ${state.saving ? "disabled" : ""}>Sign out</button>
      </div>

      <!-- CREATE TAB -->
      <div class="bm-ed-body" ${state.activeTab === "create" ? "" : "hidden"} ${state.saving ? "inert" : ""}>
        <div class="bm-ed-section">
          <div class="bm-ed-section-title"><span>1. Marker Type</span></div>
          <div class="bm-ed-type-bar">
            <button type="button" class="bm-ed-type-pill ${state.type === "shape" ? "active" : ""}" data-set-type="shape">⬡ Shape</button>
            <button type="button" class="bm-ed-type-pill ${state.type === "extrude" ? "active" : ""}" data-set-type="extrude">⬢ Extrude</button>
            <button type="button" class="bm-ed-type-pill ${state.type === "poi" ? "active" : ""}" data-set-type="poi">📍 POI</button>
            <button type="button" class="bm-ed-type-pill ${state.type === "line" ? "active" : ""}" data-set-type="line">╱ Line</button>
            <button type="button" class="bm-ed-type-pill ${state.type === "station" ? "active" : ""}" data-set-type="station">🚇 Station</button>
          </div>
        </div>

        <div class="bm-ed-section">
          <div class="bm-ed-section-title">
            <span>${state.editing ? "Edit marker" : state.type === "station" ? "New station" : "New marker"}</span>
            ${state.editing || (state.draftMapId && state.draftMapId !== mapId)
              ? '<button type="button" id="bm-ed-new-marker" class="bm-popup-mini-btn">New marker</button>' : ""}
          </div>
          <div class="bm-ed-field">
            <label for="bm-ed-set-id">Set ID</label>
            <select id="bm-ed-set-id" ${state.editing && state.editing.revision == null ? "disabled" : ""}>${setOptionsHtml}</select>
          </div>
          ${admin ? `<div class="bm-ed-field">
              <label for="bm-ed-set-label">Set Label</label>
              <input id="bm-ed-set-label" type="text" maxlength="${MAX_TEXT_LENGTH}" value="${escapeHtml(state.setLabel)}">
            </div>` : ""}
            <div class="bm-ed-field">
              <label for="bm-ed-marker-label">${state.type === "station" ? "Station Name" : "Name"}</label>
              <input id="bm-ed-marker-label" type="text" maxlength="${MAX_TEXT_LENGTH}" value="${escapeHtml(state.label)}" placeholder="${state.type === "station" ? "e.g. Hauptbahnhof" : "e.g. SPAWN or Base"}" required>
            </div>
          ${admin && state.editing && state.editing.revision == null ? `<div class="bm-ed-field">
            <label for="bm-ed-marker-detail">Detail / Popup Description (optional)</label>
            <input id="bm-ed-marker-detail" type="text" maxlength="${MAX_TEXT_LENGTH}" value="${escapeHtml(state.detail)}" placeholder="Defaults to Marker Label">
          </div>` : ""}
        </div>

        <div class="bm-ed-section">
          <div class="bm-ed-section-title">
            <span>3. Picked Positions (${state.points.length})</span>
            <span style="color:#4ade80;">${
              (state.type === "poi" || state.type === "station")
                ? (state.points.length >= 1 ? "✓ Ready" : "Need 1 pt")
                : state.type === "line"
                ? (state.points.length >= 2 ? "✓ Line Ready" : `Need ${2 - state.points.length} more`)
                : (state.points.length >= 3 ? "✓ Shape Ready" : state.points.length === 2 ? "Line → click 1 more for Shape" : `Need ${3 - state.points.length} more`)
            }</span>
          </div>
          <div class="bm-ed-pick-banner">
            <label class="bm-ed-checkbox-label">
              <input id="bm-ed-picking-toggle" type="checkbox" ${state.pickingEnabled ? "checked" : ""}>
              <span>Left-click map blocks to add points</span>
            </label>
            <label class="bm-ed-checkbox-label" title="Center coordinates on block (+0.5)">
              <input id="bm-ed-snap-toggle" type="checkbox" ${state.snapCenter ? "checked" : ""}>
              <span>+0.5</span>
            </label>
          </div>
          ${state.points.length ? '<div class="bm-ed-point-hint">Drag the numbered points on the map to move them.</div>' : ""}
          <div class="bm-ed-points-list">${pointsHtml}</div>
          <div class="bm-ed-btn-row">
            <button type="button" id="bm-ed-undo-pt-btn" class="bm-ed-btn-secondary">↩ Undo Last</button>
            <button type="button" id="bm-ed-clear-pts-btn" class="bm-ed-btn-secondary">🗑 Clear All</button>
          </div>
        </div>

        ${typeSpecificHtml}

        ${admin ? `<div class="bm-ed-section">
          <div class="bm-ed-section-title">
            <span>markers.json export</span>
            <select id="bm-ed-json-mode" style="width:auto;padding:0.15rem 0.35rem;font-size:0.72rem;">
              <option value="full" ${state.jsonMode === "full" ? "selected" : ""}>Full markers.json</option>
              <option value="append" ${state.jsonMode === "append" ? "selected" : ""}>Set Entry (${escapeHtml(state.setId)})</option>
              <option value="single" ${state.jsonMode === "single" ? "selected" : ""}>Marker Only</option>
            </select>
          </div>
          <pre id="bm-ed-json-preview" class="bm-ed-json-pre">${escapeHtml(buildJsonExportText())}</pre>
          <div class="bm-ed-btn-row">
            <button type="button" id="bm-ed-copy-json-btn" class="bm-ed-btn-secondary">📋 Copy JSON</button>
            <button type="button" id="bm-ed-download-json-btn" class="bm-ed-btn-secondary">⬇ Download markers.json</button>
          </div>
        </div>` : ""}
      </div>

      <!-- TRAIN LINES TAB -->
      <div class="bm-ed-body" ${state.activeTab === "train" ? "" : "hidden"} ${state.saving ? "inert" : ""}>
        ${renderTrainTabHtml()}
      </div>

      <!-- SAVED MARKERS TAB -->
      <div class="bm-ed-body" ${state.activeTab === "saved" ? "" : "hidden"}>
        <div class="bm-ed-btn-row">
          <button type="button" id="bm-ed-refresh-saved-btn" class="bm-ed-btn-secondary">↻ Refresh Server Markers</button>
        </div>
        ${savedSetsHtml}
      </div>

      <div class="bm-ed-footer" ${state.activeTab !== "create" ? "hidden" : ""}>
        <button type="button" id="bm-editor-submit-btn" class="bm-ed-submit-main" ${state.saving ? "disabled" : ""}>
          <span>✓</span>
          <span>${state.editing ? "Save changes" : state.type === "station" ? "Create station" : "Create claim"}</span>
        </button>
      </div>
    `;

    bindLeftPanelEvents(panel);
  }

  function renderTrainTabHtml() {
    const swatchesHtml = SSB_COLOR_PRESETS.map(c =>
      `<button type="button" class="bm-train-swatch ${state.trainLineColor.toLowerCase() === c ? "active" : ""}" data-line-swatch="${c}" style="background:${c};" title="${c}" aria-label="Color ${c}"></button>`
    ).join("");

    const linesHtml = state.train.lines.length === 0
      ? `<div class="bm-ed-point-hint" style="text-align:center;padding:0.6rem 0;">No train lines created yet. Add one above (e.g. U8), then place Station markers.</div>`
      : state.train.lines.map(line => {
          const stopIds = Array.isArray(line.stations) ? line.stations : [];
          const stopsHtml = stopIds.length === 0
            ? `<div class="bm-ed-point-hint">No stations assigned yet.</div>`
            : `<div class="bm-train-stop-list">${stopIds.map((stId, idx) => {
                const st = state.train.stations.find(s => s.id === stId);
                const stName = st?.name || stId;
                return `<div class="bm-train-stop-row">
                  <span class="bm-train-stop-idx">${idx + 1}</span>
                  <span class="bm-train-stop-name">${escapeHtml(stName)}</span>
                  <div class="bm-ed-saved-actions">
                    <button type="button" class="bm-popup-mini-btn" data-train-fly="${escapeHtml(stId)}" title="Fly to station">🎯</button>
                    <button type="button" class="bm-popup-mini-btn" data-line-move-up="${escapeHtml(line.id)}" data-stop-idx="${idx}" ${idx === 0 ? "disabled" : ""} title="Move up">▲</button>
                    <button type="button" class="bm-popup-mini-btn" data-line-move-dn="${escapeHtml(line.id)}" data-stop-idx="${idx}" ${idx === stopIds.length - 1 ? "disabled" : ""} title="Move down">▼</button>
                  </div>
                </div>`;
              }).join("")}</div>`;
          return `
            <div class="bm-train-line-card">
              <div class="bm-train-line-head">
                <div class="bm-train-line-meta">
                  ${renderTrainBadge(line)}
                  <span>${stopIds.length} stop${stopIds.length === 1 ? "" : "s"}${line.loop ? " · ↺ Loop" : ""}</span>
                </div>
                <div class="bm-ed-saved-actions">
                  ${stopIds.length >= 3 ? `<button type="button" class="bm-popup-mini-btn" data-line-autosort="${escapeHtml(line.id)}" title="Auto-sort stations for shortest path">↻</button>` : ""}
                  <button type="button" class="bm-popup-mini-btn" data-line-edit="${escapeHtml(line.id)}" title="Edit line">✎</button>
                  ${line.canDelete ? `<button type="button" class="bm-popup-mini-btn" data-line-del="${escapeHtml(line.id)}" title="Delete line">🗑</button>` : ""}
                </div>
              </div>
              ${stopsHtml}
            </div>
          `;
        }).join("");

    return `
      <div class="bm-ed-section">
        <div class="bm-ed-section-title">
          <span>${state.editingTrainLineId ? "Edit Train Line" : "Create Train Line"}</span>
          ${state.editingTrainLineId ? `<button type="button" id="bm-train-line-cancel" class="bm-popup-mini-btn">Cancel</button>` : ""}
        </div>
        <div class="bm-ed-field">
          <label for="bm-train-line-name">Line Name</label>
          <div class="bm-ed-btn-row">
            <input id="bm-train-line-name" type="text" maxlength="${MAX_LINE_NAME_LENGTH}" value="${escapeHtml(state.trainLineName)}" placeholder="e.g. U8, S1">
            <input id="bm-train-line-color" type="color" value="${escapeHtml(state.trainLineColor)}" title="Line color">
          </div>
        </div>
        <div class="bm-train-swatches">${swatchesHtml}</div>
        <label class="bm-ed-checkbox-label">
          <input id="bm-train-line-loop" type="checkbox" ${state.trainLineLoop ? "checked" : ""}>
          <span>Loop / Ring line (connect last stop to first)</span>
        </label>
        <div class="bm-ed-btn-row">
          <button type="button" id="bm-train-line-save" class="bm-ed-btn-secondary">
            ${state.editingTrainLineId ? "Save line" : "＋ Create line"}
          </button>
        </div>
      </div>

      <div class="bm-ed-section">
        <div class="bm-ed-section-title">
          <span>All Lines (${state.train.lines.length})</span>
          <button type="button" id="bm-train-refresh" class="bm-popup-mini-btn" title="Refresh">↻</button>
        </div>
        ${linesHtml}
      </div>

      <div class="bm-ed-section">
        <div class="bm-ed-section-title"><span>Network Style</span></div>
        <div class="bm-ed-field">
          <label for="bm-train-route-style">Route Style</label>
          <select id="bm-train-route-style">
            <option value="octilinear" ${state.trainSettingsStyle === "octilinear" ? "selected" : ""}>45° / 90° SSB Grid</option>
            <option value="direct" ${state.trainSettingsStyle === "direct" ? "selected" : ""}>Direct lines</option>
          </select>
        </div>
        <div class="bm-ed-grid-2">
          <div class="bm-ed-field">
            <label for="bm-train-spacing">Parallel Spacing (blocks)</label>
            <input id="bm-train-spacing" type="number" min="1" max="50" step="0.5" value="${state.trainSettingsSpacing}">
          </div>
          <div class="bm-ed-field">
            <label for="bm-train-width">Line Width (px)</label>
            <input id="bm-train-width" type="number" min="1" max="12" step="1" value="${state.trainSettingsWidth}">
          </div>
        </div>
        <button type="button" id="bm-train-settings-save" class="bm-ed-btn-secondary">Apply style</button>
      </div>
    `;
  }

  function updateJsonPreviewBox() {
    const pre = document.getElementById("bm-ed-json-preview");
    if (pre) {
      pre.textContent = buildJsonExportText();
    }
  }

  function bindLeftPanelEvents(panel) {
    panel.querySelector("#bm-ed-close-btn")?.addEventListener("click", closeLeftPanel);
    panel.querySelector("#bm-ed-header-check-btn")?.addEventListener("click", submitMarkerToServer);
    panel.querySelector("#bm-editor-submit-btn")?.addEventListener("click", submitMarkerToServer);
    panel.querySelector("#bm-ed-logout")?.addEventListener("click", signOut);
    panel.querySelector("#bm-ed-new-marker")?.addEventListener("click", () => {
      startNewMarker(state.type);
      update3DPreview();
      renderLeftPanel();
    });

    // Tabs
    panel.querySelectorAll(".bm-ed-tab").forEach(btn => {
      btn.addEventListener("click", () => {
        state.activeTab = btn.dataset.tab;
        update3DPreview();
        renderLeftPanel();
        if (state.activeTab === "saved" || state.activeTab === "train") refreshServerData();
      });
    });

    // Station line toggles & quick-add line
    panel.querySelectorAll("[data-toggle-station-line]").forEach(btn => {
      btn.addEventListener("click", () => {
        const lineId = btn.dataset.toggleStationLine;
        if (state.stationLines.includes(lineId)) {
          state.stationLines = state.stationLines.filter(id => id !== lineId);
        } else {
          state.stationLines = [...state.stationLines, lineId];
        }
        update3DPreview();
        renderLeftPanel();
      });
    });
    panel.querySelector("#bm-train-quick-name")?.addEventListener("input", e => {
      state.quickLineName = e.target.value;
    });
    panel.querySelector("#bm-train-quick-color")?.addEventListener("input", e => {
      state.quickLineColor = e.target.value;
    });
    panel.querySelectorAll("[data-quick-color]").forEach(btn => {
      btn.addEventListener("click", () => {
        state.quickLineColor = btn.dataset.quickColor;
        renderLeftPanel();
      });
    });
    panel.querySelector("#bm-train-quick-add-btn")?.addEventListener("click", async () => {
      const name = state.quickLineName.trim();
      if (!name) {
        showToast("Enter a line name (e.g. U8).", "error");
        return;
      }
      try {
        const data = await saveTrainLineRequest({ name, color: state.quickLineColor, loop: false });
        if (data.lineId && !state.stationLines.includes(data.lineId)) {
          state.stationLines = [...state.stationLines, data.lineId];
        }
        state.quickLineName = "";
        showToast(`Created line ${name}.`);
        update3DPreview();
        renderLeftPanel();
      } catch (error) {
        handleMutationError("Could not create train line", error);
      }
    });

    // Train Lines tab controls
    panel.querySelector("#bm-train-line-name")?.addEventListener("input", e => {
      state.trainLineName = e.target.value;
    });
    panel.querySelector("#bm-train-line-color")?.addEventListener("input", e => {
      state.trainLineColor = e.target.value;
    });
    panel.querySelectorAll("[data-line-swatch]").forEach(btn => {
      btn.addEventListener("click", () => {
        state.trainLineColor = btn.dataset.lineSwatch;
        renderLeftPanel();
      });
    });
    panel.querySelector("#bm-train-line-loop")?.addEventListener("change", e => {
      state.trainLineLoop = e.target.checked;
    });
    panel.querySelector("#bm-train-line-cancel")?.addEventListener("click", () => {
      state.editingTrainLineId = null;
      state.trainLineName = "";
      state.trainLineLoop = false;
      renderLeftPanel();
    });
    panel.querySelector("#bm-train-line-save")?.addEventListener("click", async () => {
      const name = state.trainLineName.trim();
      if (!name) {
        showToast("Enter a train line name.", "error");
        return;
      }
      try {
        await saveTrainLineRequest({
          lineId: state.editingTrainLineId || undefined,
          name,
          color: state.trainLineColor,
          loop: state.trainLineLoop
        });
        showToast(state.editingTrainLineId ? `Updated line ${name}.` : `Created line ${name}.`);
        state.editingTrainLineId = null;
        state.trainLineName = "";
        state.trainLineLoop = false;
        renderLeftPanel();
      } catch (error) {
        handleMutationError("Could not save train line", error);
      }
    });
    panel.querySelector("#bm-train-refresh")?.addEventListener("click", refreshServerData);
    panel.querySelectorAll("[data-line-edit]").forEach(btn => {
      btn.addEventListener("click", () => {
        const line = state.train.lines.find(l => l.id === btn.dataset.lineEdit);
        if (!line) return;
        state.editingTrainLineId = line.id;
        state.trainLineName = line.name;
        state.trainLineColor = line.color;
        state.trainLineLoop = !!line.loop;
        renderLeftPanel();
      });
    });
    panel.querySelectorAll("[data-line-del]").forEach(btn => {
      btn.addEventListener("click", () => {
        deleteTrainLineRequest(btn.dataset.lineDel);
      });
    });
    panel.querySelectorAll("[data-line-autosort]").forEach(btn => {
      btn.addEventListener("click", async () => {
        const line = state.train.lines.find(l => l.id === btn.dataset.lineAutosort);
        if (!line) return;
        try {
          await saveTrainLineRequest({
            lineId: line.id,
            name: line.name,
            color: line.color,
            loop: line.loop,
            stations: line.stations,
            autoOrder: true
          });
          showToast(`Auto-sorted stops for ${line.name}.`);
        } catch (error) {
          handleMutationError("Could not auto-sort line", error);
        }
      });
    });
    const reorderLineStop = async (lineId, idx, dir) => {
      const line = state.train.lines.find(l => l.id === lineId);
      if (!line || !Array.isArray(line.stations)) return;
      const nextIdx = idx + dir;
      if (nextIdx < 0 || nextIdx >= line.stations.length) return;
      const nextStations = [...line.stations];
      const tmp = nextStations[idx];
      nextStations[idx] = nextStations[nextIdx];
      nextStations[nextIdx] = tmp;
      try {
        await saveTrainLineRequest({
          lineId: line.id,
          name: line.name,
          color: line.color,
          loop: line.loop,
          stations: nextStations
        });
      } catch (error) {
        handleMutationError("Could not reorder stop", error);
      }
    };
    panel.querySelectorAll("[data-line-move-up]").forEach(btn => {
      btn.addEventListener("click", () => reorderLineStop(btn.dataset.lineMoveUp, Number(btn.dataset.stopIdx), -1));
    });
    panel.querySelectorAll("[data-line-move-dn]").forEach(btn => {
      btn.addEventListener("click", () => reorderLineStop(btn.dataset.lineMoveDn, Number(btn.dataset.stopIdx), 1));
    });
    panel.querySelectorAll("[data-train-fly]").forEach(btn => {
      btn.addEventListener("click", () => {
        const st = state.train.stations.find(s => s.id === btn.dataset.trainFly);
        if (st && window.bluemap?.mapViewer?.controlsManager) {
          window.bluemap.mapViewer.controlsManager.position.set(st.x || 0, st.y || 67, st.z || 0);
          window.bluemap.mapViewer.redraw();
        }
      });
    });
    panel.querySelector("#bm-train-route-style")?.addEventListener("change", e => {
      state.trainSettingsStyle = e.target.value;
    });
    panel.querySelector("#bm-train-spacing")?.addEventListener("input", e => {
      state.trainSettingsSpacing = e.target.value;
    });
    panel.querySelector("#bm-train-width")?.addEventListener("input", e => {
      state.trainSettingsWidth = e.target.value;
    });
    panel.querySelector("#bm-train-settings-save")?.addEventListener("click", saveTrainSettingsRequest);

    // Type switcher
    panel.querySelectorAll("[data-set-type]").forEach(btn => {
      btn.addEventListener("click", () => {
        applySmartDefaultsForType(btn.dataset.setType, true);
        update3DPreview();
        renderLeftPanel();
      });
    });

    panel.querySelector("#bm-ed-set-id")?.addEventListener("change", e => {
      state.setId = e.target.value;
      state.setCustomEdited = true;
      state.setLabel = getSetLabel(state.setId);
      renderLeftPanel();
    });

    panel.querySelector("#bm-ed-set-label")?.addEventListener("input", e => {
      state.setLabel = e.target.value;
      state.setCustomEdited = true;
      updateJsonPreviewBox();
    });

    panel.querySelector("#bm-ed-marker-label")?.addEventListener("input", e => {
      state.label = e.target.value;
      update3DPreview();
      updateJsonPreviewBox();
    });

    panel.querySelector("#bm-ed-marker-detail")?.addEventListener("input", e => {
      state.detail = e.target.value;
      update3DPreview();
      updateJsonPreviewBox();
    });

    // Picking & Snap toggles
    panel.querySelector("#bm-ed-picking-toggle")?.addEventListener("change", e => {
      state.pickingEnabled = e.target.checked;
    });

    panel.querySelector("#bm-ed-snap-toggle")?.addEventListener("change", e => {
      state.snapCenter = e.target.checked;
    });

    // Point coordinates edit & delete
    panel.querySelectorAll(".bm-ed-pt-x").forEach(inp => {
      inp.addEventListener("input", e => {
        const idx = Number(e.target.dataset.idx);
        if (state.points[idx]) {
          state.points[idx].x = Number(e.target.value) || 0;
          update3DPreview();
          updateJsonPreviewBox();
        }
      });
    });
    panel.querySelectorAll(".bm-ed-pt-y").forEach(inp => {
      inp.addEventListener("input", e => {
        const idx = Number(e.target.dataset.idx);
        if (state.points[idx]) {
          state.points[idx].y = Number(e.target.value) || 0;
          update3DPreview();
          updateJsonPreviewBox();
        }
      });
    });
    panel.querySelectorAll(".bm-ed-pt-z").forEach(inp => {
      inp.addEventListener("input", e => {
        const idx = Number(e.target.dataset.idx);
        if (state.points[idx]) {
          state.points[idx].z = Number(e.target.value) || 0;
          update3DPreview();
          updateJsonPreviewBox();
        }
      });
    });
    panel.querySelectorAll("[data-del-idx]").forEach(btn => {
      btn.addEventListener("click", () => {
        const idx = Number(btn.dataset.delIdx);
        state.points.splice(idx, 1);
        update3DPreview();
        renderLeftPanel();
      });
    });

    panel.querySelector("#bm-ed-undo-pt-btn")?.addEventListener("click", () => {
      state.points.pop();
      update3DPreview();
      renderLeftPanel();
    });

    panel.querySelector("#bm-ed-clear-pts-btn")?.addEventListener("click", () => {
      state.points = [];
      update3DPreview();
      renderLeftPanel();
    });

    // Shape / Extrude / Line / POI specific inputs
    panel.querySelector("#bm-ed-shape-y")?.addEventListener("input", e => {
      state.shapeY = Number(e.target.value) || 64;
      update3DPreview();
      updateJsonPreviewBox();
    });
    panel.querySelector("#bm-ed-min-y")?.addEventListener("input", e => {
      state.shapeMinY = Number(e.target.value) || 60;
      update3DPreview();
      updateJsonPreviewBox();
    });
    panel.querySelector("#bm-ed-max-y")?.addEventListener("input", e => {
      state.shapeMaxY = Number(e.target.value) || 95;
      update3DPreview();
      updateJsonPreviewBox();
    });
    panel.querySelector("#bm-ed-line-width")?.addEventListener("input", e => {
      state.lineWidth = Number(e.target.value) || 2;
      update3DPreview();
      updateJsonPreviewBox();
    });
    const lineColorInput = panel.querySelector("#bm-ed-line-color");
    const autoLineColorInput = panel.querySelector("#bm-ed-auto-line-color");
    lineColorInput?.addEventListener("input", e => {
      state.lineColorHex = e.target.value;
      if (autoLineColorInput) {
        state.autoLineColor = false;
        autoLineColorInput.checked = false;
      }
      update3DPreview();
    });
    autoLineColorInput?.addEventListener("change", e => {
      state.lineColorHex = lineColorInput.value;
      state.autoLineColor = e.target.checked;
      lineColorInput.value = currentLineColor();
      update3DPreview();
    });
    panel.querySelector("#bm-ed-line-opacity")?.addEventListener("input", e => {
      state.lineOpacity = Number(e.target.value);
      update3DPreview();
      renderLeftPanel();
    });
    panel.querySelector("#bm-ed-fill-color")?.addEventListener("input", e => {
      state.fillColorHex = e.target.value;
      if (lineColorInput) lineColorInput.value = currentLineColor();
      update3DPreview();
    });
    panel.querySelector("#bm-ed-fill-opacity")?.addEventListener("input", e => {
      state.fillOpacity = Number(e.target.value);
      update3DPreview();
      renderLeftPanel();
    });
    panel.querySelector("#bm-ed-depth-test")?.addEventListener("change", e => {
      state.depthTest = e.target.checked;
      update3DPreview();
      updateJsonPreviewBox();
    });

    panel.querySelector("#bm-ed-icon-input")?.addEventListener("input", e => {
      state.icon = e.target.value;
      update3DPreview();
      updateJsonPreviewBox();
    });
    panel.querySelector("#bm-ed-poi-color")?.addEventListener("input", e => {
      state.poiColor = e.target.value;
      update3DPreview();
    });
    panel.querySelectorAll("[data-icon-pick]").forEach(btn => {
      btn.addEventListener("click", () => {
        state.icon = btn.dataset.iconPick;
        if (state.icon === "assets/poi.svg") {
          state.anchorX = 25;
          state.anchorY = 45;
        } else if (state.icon === "spawn.png") {
          state.anchorX = 16;
          state.anchorY = 16;
        }
        update3DPreview();
        renderLeftPanel();
      });
    });
    panel.querySelector("#bm-ed-anchor-x")?.addEventListener("input", e => {
      state.anchorX = Number(e.target.value) || 16;
      update3DPreview();
      updateJsonPreviewBox();
    });
    panel.querySelector("#bm-ed-anchor-y")?.addEventListener("input", e => {
      state.anchorY = Number(e.target.value) || 16;
      update3DPreview();
      updateJsonPreviewBox();
    });

    // JSON Export Controls
    panel.querySelector("#bm-ed-json-mode")?.addEventListener("change", e => {
      state.jsonMode = e.target.value;
      updateJsonPreviewBox();
    });
    panel.querySelector("#bm-ed-copy-json-btn")?.addEventListener("click", async () => {
      const text = buildJsonExportText();
      try {
        await navigator.clipboard.writeText(text);
        showToast("📋 Copied JSON to clipboard!");
      } catch (_) {
        window.BlueMap?.PopupMarker?.copyToClipboard?.(text);
        showToast("📋 Copied JSON to clipboard!");
      }
    });
    panel.querySelector("#bm-ed-download-json-btn")?.addEventListener("click", () => {
      const text = buildJsonExportText();
      const blob = new Blob([text], { type: "application/json" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = "markers.json";
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
      showToast("⬇ Downloaded markers.json to your PC!");
    });

    // Saved Markers Tab Actions
    panel.querySelector("#bm-ed-refresh-saved-btn")?.addEventListener("click", refreshServerData);

    panel.querySelectorAll("[data-fly-set]").forEach(btn => {
      btn.addEventListener("click", () => {
        const sId = btn.dataset.flySet;
        const mId = btn.dataset.flyId;
        const mObj = state.existingMarkers?.[sId]?.markers?.[mId];
        if (mObj?.position && window.bluemap?.mapViewer?.controlsManager) {
          const pos = window.bluemap.mapViewer.controlsManager.position;
          pos.set(mObj.position.x || 0, mObj.position.y || 67, mObj.position.z || 0);
          window.bluemap.mapViewer.redraw();
        }
      });
    });

    panel.querySelectorAll("[data-edit-set]").forEach(btn => {
      btn.addEventListener("click", () => {
        if (state.saving || state.markersMapId !== getActiveMapId()) return;
        const sId = btn.dataset.editSet;
        const mId = btn.dataset.editId;
        const sObj = state.existingMarkers?.[sId];
        const mObj = sObj?.markers?.[mId];
        if (!mObj) return;

        state.setId = sId;
        state.setLabel = sObj?.label || sId;
        state.setCustomEdited = true;
        state.editing = { id: mId, setId: sId, revision: mObj.claim?.revision, playerOwned: mObj.claim?.playerOwned };
        state.draftMapId = state.markersMapId;
        state.pendingCreate = null;
        state.type = mObj.claim?.kind === "station" ? "station" : (mObj.type || "shape");
        state.stationLines = mObj.claim?.kind === "station" && Array.isArray(mObj.claim.trainLines)
          ? [...mObj.claim.trainLines] : [];
        state.label = mObj.label || mId;
        state.detail = mObj.claim ? "" : mObj.detail || "";
        state.poiColor = mObj.claim?.color || state.defaultColor;
        state.depthTest = !!mObj.depthTest;
        state.lineWidth = mObj.lineWidth ?? 2;
        state.lineColorHex = state.defaultColor;
        state.fillColorHex = state.defaultColor;
        state.lineOpacity = 1;
        state.fillOpacity = 0.35;
        state.minDistance = mObj.minDistance ?? 0;
        state.maxDistance = mObj.maxDistance ?? 10000000;
        state.listed = mObj.listed ?? true;
        if (mObj.lineColor) {
          state.lineColorHex = rgbaObjToHex(mObj.lineColor);
          state.lineOpacity = mObj.lineColor.a ?? 1.0;
        }
        if (mObj.fillColor) {
          state.fillColorHex = rgbaObjToHex(mObj.fillColor);
          state.fillOpacity = mObj.fillColor.a ?? 0.35;
        }
        state.autoLineColor = !mObj.lineColor || state.lineColorHex === borderColorFromFill(state.fillColorHex);
        state.holes = Array.isArray(mObj.holes) ? mObj.holes : [];

        if (mObj.type === "poi") {
          state.icon = mObj.icon || "spawn.png";
          state.anchorX = mObj.anchor?.x ?? 16;
          state.anchorY = mObj.anchor?.y ?? 16;
          state.points = mObj.position ? [{ x: mObj.position.x, y: mObj.position.y, z: mObj.position.z }] : [];
        } else if (mObj.type === "line") {
          state.points = Array.isArray(mObj.line) ? mObj.line.map(p => ({ x: p.x, y: p.y, z: p.z })) : [];
        } else {
          state.shapeY = mObj.shapeY ?? (mObj.position?.y || 67);
          state.shapeMinY = mObj.shapeMinY ?? 60;
          state.shapeMaxY = mObj.shapeMaxY ?? 95;
          const yVal = mObj.type === "extrude" ? state.shapeMinY : state.shapeY;
          state.points = Array.isArray(mObj.shape) ? mObj.shape.map(p => ({ x: p.x, y: yVal, z: p.z })) : [];
        }

        state.activeTab = "create";
        update3DPreview();
        renderLeftPanel();
      });
    });

    panel.querySelectorAll("[data-del-set]").forEach(btn => {
      btn.addEventListener("click", () => {
        deleteSavedMarker(getActiveMapId(), btn.dataset.delSet, btn.dataset.delId);
      });
    });
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function polygonArea(points) {
    if (!Array.isArray(points) || points.length < 3) return 0;
    const origin = points[0];
    let previous = points[1];
    let twiceArea = 0;
    // Measure relative to the first point to keep far-away coordinates precise.
    for (let i = 2; i < points.length; i++) {
      const current = points[i];
      twiceArea += (previous.x - origin.x) * (current.z - origin.z)
        - (current.x - origin.x) * (previous.z - origin.z);
      previous = current;
    }
    return Math.abs(twiceArea) / 2;
  }

  function appendPopupRow(popup, label, value) {
    const row = document.createElement("div");
    row.className = "bm-editor-popup-row";
    const title = document.createElement("strong");
    title.textContent = label;
    row.append(title, ` ${value}`);
    popup.appendChild(row);
    return row;
  }

  function hookMarkerPopups() {
    const BM = window.BlueMap;
    if (!BM) {
      setTimeout(hookMarkerPopups, 250);
      return;
    }

    const areaFormat = new Intl.NumberFormat(undefined, { maximumFractionDigits: 0 });
    if (BM.ObjectMarker) {
      const onClick = BM.ObjectMarker.prototype.onClick;
      BM.ObjectMarker.prototype.onClick = function (event) {
        const childCount = this.children.length;
        const handled = onClick.call(this, event);
        if (handled && (this.data.type === "shape" || this.data.type === "extrude")) {
          const data = this._markerData;
          if (!Array.isArray(data?.shape)) return handled;
          let area = polygonArea(data.shape);
          if (Array.isArray(data.holes)) {
            for (const hole of data.holes) area -= polygonArea(hole);
          }

          let popup = this.children[childCount];
          if (!popup && BM.LabelPopup) {
            // BlueMap only creates a popup for markers that have a label or description.
            popup = new BM.LabelPopup("");
            const hit = event.intersection;
            if (hit) popup.position.copy(hit.pointOnLine || hit.point).sub(this.position);
            this.add(popup);
            popup.open();
          }
          const content = popup?.element?.querySelector(".bm-marker-labelpopup");
          if (content) appendPopupRow(content, "Area:", `≈ ${areaFormat.format(Math.max(0, area))} blocks²`);
        }
        return handled;
      };
    }

    if (BM.PoiMarker) {
      const onClick = BM.PoiMarker.prototype.onClick;
      BM.PoiMarker.prototype.onClick = function (event) {
        const handled = onClick.call(this, event);
        if (handled && this.highlight && this.labelElement) {
          this.labelElement.querySelector(".bm-editor-poi-coordinates")?.remove();
          const { x, y, z } = this.position;
          appendPopupRow(this.labelElement, "Coordinates:", `X ${Math.floor(x)} · Y ${Math.floor(y)} · Z ${Math.floor(z)}`)
            .classList.add("bm-editor-poi-coordinates");
        }
        return handled;
      };
    }
  }

  /**
   * Global keyboard shield: prevents BlueMap's window keydown/keyup listeners (WASD/Space/Shift/etc.)
   * from calling e.preventDefault() or moving the camera whenever an input/textarea/select is focused.
   */
  for (const keyEvt of ["keydown", "keyup", "keypress"]) {
    document.addEventListener(keyEvt, e => {
      const t = e.target;
      if (!t) return;
      const tag = t.tagName ? t.tagName.toUpperCase() : "";
      if (
        tag === "INPUT" ||
        tag === "TEXTAREA" ||
        tag === "SELECT" ||
        t.isContentEditable ||
        t.closest?.("#bm-editor-left-panel") ||
        t.closest?.(".bm-popup-editor-box")
      ) {
        e.stopPropagation();
      }
    }, false);
  }

  /**
   * Hooks into BlueMap once window.bluemap and window.BlueMap are ready.
   */
  function hookBlueMap() {
    const bm = window.bluemap;
    const BM = window.BlueMap;
    if (!bm || !bm.mapViewer || !bm.popupMarker || !BM) {
      setTimeout(hookBlueMap, 250);
      return;
    }

    hookMarkerPopups();

    // 1. Preserve our preview MarkerSet during NormalMarkerManager auto-updates
    if (BM.NormalMarkerManager && !BM.NormalMarkerManager.__bmEditorPatched) {
      BM.NormalMarkerManager.__bmEditorPatched = true;
      BM.NormalMarkerManager.prototype.updateFromData = function (data) {
        this.root.updateMarkerSetsFromData(data, ["bm-players", "bm-popup-set", PREVIEW_SET_ID]);
        syncSavedMarkerVisibility(this.root);
        return true;
      };
      BM.NormalMarkerManager.prototype.clear = function () {
        this.updateFromData({});
      };
    }

    // 2. While picking points in the editor, let clicks pass through existing ObjectMarkers & popup cube
    if (BM.ObjectMarker && !BM.ObjectMarker.__bmEditorPatched) {
      BM.ObjectMarker.__bmEditorPatched = true;
      const origObjectClick = BM.ObjectMarker.prototype.onClick;
      BM.ObjectMarker.prototype.onClick = function (e) {
        if (state.role && !state.saving && state.panelOpen && state.activeTab === "create" && state.pickingEnabled) {
          return false;
        }
        return origObjectClick.call(this, e);
      };
    }
    if (bm.popupMarker.cube) {
      bm.popupMarker.cube.onClick = () => {
        if (state.role && !state.saving && state.panelOpen && state.activeTab === "create" && state.pickingEnabled) {
          return false;
        }
        return true;
      };
    }

    // 3. Keep popup open when clicking inside the persistent left panel
    const origRemoveHandler = bm.popupMarker.removeHandler;
    bm.popupMarker.removeHandler = evt => {
      const path = evt.composedPath ? evt.composedPath() : [];
      const leftPanel = document.getElementById("bm-editor-left-panel");
      if (leftPanel && path.includes(leftPanel)) {
        return;
      }
      origRemoveHandler(evt);
    };

    // 4. Wrap popupMarker.onMapInteraction to capture block clicks & inject "+ Add Marker"
    const origOnMapInteraction = bm.popupMarker.onMapInteraction.bind(bm.popupMarker);
    bm.popupMarker.onMapInteraction = evt => {
      origOnMapInteraction(evt);

      const hasHit = !!(evt?.detail?.hiresHit || (evt?.detail?.lowresHits && evt.detail.lowresHits.length > 0));
      if (!hasHit) return;

      const hasY = !!evt.detail.hiresHit;
      const clickedBlock = {
        x: bm.popupMarker.position.x,
        y: hasY ? bm.popupMarker.position.y : Math.round(state.shapeY || 67),
        z: bm.popupMarker.position.z,
        hasY
      };

      if (state.role && state.panelOpen && state.activeTab === "create" && state.pickingEnabled) {
        addBlockPoint(clickedBlock);
      }

      decorateBlockPopup(clickedBlock);
    };

    bm.mapViewer.events?.addEventListener("bluemapMapChanged", () => {
      refreshServerData();
      update3DPreview();
      renderLeftPanel();
    });
    openLeftPanel();
    loadEditorSettings().then(() => {
      if (state.editToken) return signIn("admin", true);
      if (usersPage && state.session) return signIn("guest", true);
    });
  }

  hookBlueMap();
})();
