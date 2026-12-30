// Editor Layout - Backend API client for graph layout
// Depends on: editor-state.js (GRID_GAP_X, GRID_GAP_Y, DRAG_HANDLE_HEIGHT, selectedFnId, expansionState, previewState)
//
// Layout is computed on the backend via POST /api/graph/layout
// Backend handles:
// 1. Fetching data from DB
// 2. Building graph elements with expansions
// 3. Computing grid layout
//
// This file handles:
// 1. Sending root-id + expansions to backend
// 2. Converting grid positions to pixel coordinates
// 3. Calculating node sizes for rendering

// The grid cell of every node in the last layout, keyed by node id. Kept so the
// row geometry can be recomputed from MEASURED card heights once the overlays
// exist — see `reflowFromMeasuredHeights` in editor-overlay-manager.js.
let _lastGridPos = null;

function lastGridPos() {
  return _lastGridPos;
}

/**
 * Stack the rows: each row is as tall as its tallest node, separated by
 * `GRID_GAP_Y`. Returns row → centre-Y. `heightOf(nodeId)` supplies the height,
 * so the same function serves the estimated pass and the measured one.
 */
function computeRowCenters(gridPos, heightOf) {
  const rowHeights = new Map();
  for (const [nodeId, pos] of Object.entries(gridPos)) {
    const h = heightOf(nodeId);
    if (h === undefined) continue;
    rowHeights.set(pos.row, Math.max(rowHeights.get(pos.row) || 0, h));
  }
  // Skip empty rows — the matrix solver leaves gaps between subtrees, and
  // rendering them at a default height wastes vertical space.
  const rowCenterY = new Map();
  let y = 0;
  for (const r of Array.from(rowHeights.keys()).sort((a, b) => a - b)) {
    const h = rowHeights.get(r);
    rowCenterY.set(r, y + h / 2);
    y += h + GRID_GAP_Y;
  }
  return rowCenterY;
}

/** The same column placement for estimated and measured content widths. */
function computeColumnGeometry(gridPos, widthOf, gaps) {
  const widths = new Map();
  const minimums = new Map();
  for (const [id, pos] of Object.entries(gridPos)) {
    const width = widthOf(id);
    if (!Number.isFinite(width)) continue;
    widths.set(pos.col, Math.max(widths.get(pos.col) || 0, width));
    minimums.set(pos.col, Math.min(minimums.get(pos.col) ?? width, width));
  }
  const lefts = new Map();
  const rights = new Map();
  let x = 0;
  for (const col of [...widths.keys()].sort((a, b) => a - b)) {
    const width = widths.get(col);
    lefts.set(col, x);
    rights.set(col, x + width);
    const spread = Math.max(0, (width - minimums.get(col)) / 2);
    x += width + (gaps.get(col) || GRID_GAP_X) + spread;
  }
  return {lefts, rights};
}

// ============================================================================
// TAXI EDGE GEOMETRY
// ============================================================================

// A taxi edge leaves its source horizontally, turns once, descends, and runs
// horizontally into its target. `taxiBendX` is the single source of truth for
// where that turn happens, in GRAPH coordinates.
//
// Two callers depend on it and MUST agree, or the edge and its label drift
// apart: the SVG edge path (editor-edges-svg.js), which draws the bend and is
// its own hit-zone, and the edge-label anchor (editor-overlay-manager.js).
//
// The bend clears the source's whole column, so it never lands inside a wider
// sibling sharing that column. `colRightX` is stamped once per layout
// (see below) and does NOT follow a user-dragged node — hence the
// `srcRight + TAXI_MIN_TURN` floor, which keeps the bend ahead of the source
// even after the user drags it past its column's right edge.
const TAXI_MIN_TURN = 20;       // bend never closer than this to source's right
const TAXI_COL_CLEARANCE = 20;  // ...nor closer than this to the column's right
const TAXI_FALLBACK_TURN = 40;  // pre-layout nodes carry no colRightX

function taxiBendX(sourceNode) {
  const srcRight = sourceNode.position().x + sourceNode.width() / 2;
  const colRight = sourceNode.data('colRightX');
  if (colRight === undefined) return srcRight + TAXI_FALLBACK_TURN;
  return Math.max(srcRight + TAXI_MIN_TURN, colRight + TAXI_COL_CLEARANCE);
}

// ============================================================================
// NODE SIZE CALCULATION
// ============================================================================

// Compute the height of a fn-overlay row given its width and content. MI rows
// (comma-separated names) split into N flex cells of width/N each; each cell
// wraps its name to multiple lines if the name is wider than the cell content
// area. The overlay height = sum of row heights + drag handle.
function computeFnOverlayHeight(label, _width) {
  // All ancestor rows render single-line (white-space:nowrap +
  // text-overflow:ellipsis); the full name is revealed on hover via
  // the floating full-name popover. Height is therefore
  // line-count × per-line-height, no per-cell wrap math.
  const LINE_H = 13;     // 11px font @ ~1.2 line-height
  const ROW_PAD = 8;     // 4px top + 4px bottom inside each ancestor-line
  const lines = label.split('\n');
  return lines.length * (LINE_H + ROW_PAD) + DRAG_HANDLE_HEIGHT;
}

// Optional-args strip rendered by editor-overlays.js right above the drag
// handle: 1px top border + italic text at 10px with 2px vertical padding.

// Metadata strips appended below ancestor rows by
// `appendFnMetadataStrips` (editor-overlays.js):
//   - return-type   ("→ <type>")     — render condition mirrored below
//   - effects       chips of categories
//   - "set parent…" (rtEditable AND fn has no parents)
// Each strip is ~17px tall. The use-site header for non-root non-local
// cards is one full ancestor-line worth (~21px). Without these
// additions row-height computation underestimates fn-card height and
// taller cards bleed into the row below.
//
// The namespace surface is a left-pinned `ns` badge on every
// fn-name row — it occupies no dedicated strip.
const METADATA_STRIP_HEIGHT = 17;
const USE_SITE_HEADER_HEIGHT = 21;
// Collapsed marker stripe when the node has NO expansion of its own —
// mirrors appendUseSiteHeader's slim branch (editor-overlay-fn-rows.js).
const USE_SITE_HEADER_SLIM_HEIGHT = 6;

// Mirror appendFnMetadataStrips' decisions for the height-only side:
// return whether each strip will render. Conservative — when a check
// would need data not on `nodeData`, we assume the strip CAN render
// (over-reserves a few px rather than under-reserving and overlapping).
function metadataStripsHeight(nodeData) {
  const fnId = nodeData.originalFnId;
  if (!fnId) return 0;
  const fn = (typeof lookups !== 'undefined' && lookups && lookups.fnMap)
    ? lookups.fnMap.get(fnId) : null;
  if (!fn) return 0;
  let total = 0;
  // Redesign 2026-08 progressive disclosure: in compact mode the return-type
  // and effects strips are CSS-hidden (body.gd-cards-compact), so they reserve
  // no height. renderGraph re-runs this when the "Details" toggle flips.
  const compact = typeof document !== 'undefined'
    && document.body.classList.contains('gd-cards-compact');
  // The return-type strip renders when EITHER the row is editable
  // (always shown to expose an "add return-type" affordance), OR when
  // there's an explicit `:return-type` on the entity, OR when
  // `richTypes` carries a computed entry for this name.
  const hasRtEntry = typeof richTypeEntryOf === 'function'
    && richTypeEntryOf(fn)?.return != null;
  const isNavRoot = !nodeData.isPlaceholder && nodeData.isRoot;
  // Mirror of appendFnMetadataStrips' isTypeRow gate — type-rows render
  // neither the return strip nor "set parent…".
  const isTypeRow = !(Array.isArray(fn['parent-ids']) && fn['parent-ids'].length)
                 && !fn['return-type-fn-id']
                 && !fn['return-type'];
  const rtEditable = isNavRoot && !isTypeRow
    && typeof gdOwnEditable === 'function' && gdOwnEditable(fn);
  if (!compact && (fn['return-type'] || rtEditable || hasRtEntry)) {
    total += METADATA_STRIP_HEIGHT;
  }
  // Effects strip — present iff the rich-type registry knows of either
  // computed or declared effects for this fn.
  if (!compact && fn.name && typeof richTypeEntryOf === 'function') {
    const re = richTypeEntryOf(fn);
    const eff = (re && Array.isArray(re.effects)) ? re.effects : [];
    const decl = (re && Array.isArray(re['expects-effects'])) ? re['expects-effects'] : [];
    if (eff.length || decl.length) total += METADATA_STRIP_HEIGHT;
  }
  // "set parent…" strip — only when the editable nav root has zero
  // parents (otherwise the depth-1 ancestor row already exposes a ✎).
  if (rtEditable) {
    const pids = fn['parent-ids'] || [];
    if (pids.length === 0) total += METADATA_STRIP_HEIGHT;
  }
  // Branch-local strip — the layout response says exactly whether it
  // renders (server-computed strip fact), so this one isn't a guess.
  if (nodeData.branchLocal) total += METADATA_STRIP_HEIGHT;
  return total;
}

/**
 * How far the user's text has been scaled away from the base the numbers
 * in this file were calibrated against.
 *
 * Every estimate here is in px measured against the editor's base
 * typography ("11px font", "SF Mono 9px ≈ 6px per char", …) at a 16px
 * root. Those sizes are rem now, so raising the browser's font-size
 * grows the rendered text while a raw px estimate stays put — names and
 * type-chips then truncate far earlier than intended, which defeats the
 * point of scaling the text up in the first place.
 *
 * Returns exactly 1 at the default root size, so the geometry is
 * unchanged for everyone who has not touched the setting.
 */
// Text width in CSS pixels for `font` (a CSS font shorthand), through an
// offscreen canvas — the only way to size a node for the exact string
// its overlay will print. Falls back to 6px per character without a
// canvas (a headless test vm).
let _measureCtx = null;
function measureCanvasText(text, font) {
  try {
    if (!_measureCtx) _measureCtx = document.createElement('canvas').getContext('2d');
    _measureCtx.font = font;
    return _measureCtx.measureText(text).width;
  } catch (_) {
    return String(text).length * 6;
  }
}

function typographyScale() {
  try {
    const px = Number.parseFloat(getComputedStyle(document.documentElement).fontSize);
    return Number.isFinite(px) && px > 0 ? px / 16 : 1;
  } catch (_) {
    return 1;
  }
}

// Resolve the same CSS length tokens the overlay uses, including coarse-pointer
// max() rules. Cache by token value and root typography, not viewport pixels.
const _overlayCssWidths = new Map();
function overlayCssWidth(token, fallback) {
  if (typeof getComputedStyle !== 'function' || !document?.body) return fallback;
  const root = getComputedStyle(document.documentElement);
  const raw = root.getPropertyValue(token);
  const key = [token, raw, root.fontSize].join('|');
  if (_overlayCssWidths.has(key)) return _overlayCssWidths.get(key);
  const probe = document.createElement('span');
  probe.style.cssText = 'position:absolute;visibility:hidden;pointer-events:none';
  probe.style.width = 'var(' + token + ')';
  document.body.appendChild(probe);
  const width = Number.parseFloat(getComputedStyle(probe).width);
  probe.remove();
  const measured = Number.isFinite(width) ? width : fallback;
  _overlayCssWidths.set(key, measured);
  return measured;
}

function calculateNodeSize(nodeData) {
  const label = nodeData.label || '';
  const type = nodeData.type;
  const isPlaceholder = nodeData.isPlaceholder;

  if (isPlaceholder) {
    // The type-chip on the inbound edge already shows what the slot
    // expects, so the placeholder itself collapses to a small click
    // target (binder for free args, `+` for empty sequence anchors).
    return { width: PLACEHOLDER_SIZE, height: PLACEHOLDER_SIZE };
  }

  if (type === 'arg') {
    // arg-overlay is column-flex: a row of (value text + type-chip +
    // provenance ↖), then the drag handle below. Size the row from what
    // it will actually render, MEASURED in the overlay's own font — the
    // old 6px-per-character guess under-budgeted the chip's margins and
    // the ↖, and the text then wrapped onto a second line (`"big` /
    // `world"`; a lone space as two bare quotes). The
    // first paint uses this estimate. The shared measured pass then reads
    // actual intrinsic width, including a selected passive type presentation.
    const argScale = typographyScale();
    const shown = (typeof displayLiteralLabel === 'function')
      ? displayLiteralLabel(truncateLabel(label, 30)).text
      : truncateLabel(label, 30);
    const textW = measureCanvasText(shown, (10 * argScale) + 'px "SF Mono", Monaco, monospace');
    // The chip shows the slot's short type label; a hidden chip still
    // takes its width (it fades in on hover). Its font is 0.5625rem.
    const arg = typeof argRowFromNode === 'function' ? argRowFromNode(nodeData) : null;
    const chipLines = arg && typeof typeChipPresentation === 'function'
      ? typeChipPresentation(arg).lines
      : nodeData.argType ? [{text: String(nodeData.argType).replace(/^:/, ''), fontSize: 9}] : [];
    const chipW = chipLines.length
      ? Math.max(...chipLines.map(line => measureCanvasText(line.text,
        (line.fontSize * argScale) + 'px "SF Mono", Monaco, monospace'))) + 8 + 2 + 4
      : 0;
    const linkW = Array.isArray(nodeData.sourceChain) && nodeData.sourceChain.length ? overlayCssWidth('--icon-size', 15 * argScale) + 4 : 0;
    // The ✎ hover glyph is a `::after` that always takes its width (only
    // its opacity changes) — measure it too, or the closing quote is what
    // the ellipsis eats. 16 = the text's own 8px side padding.
    const pencilW = measureCanvasText(' \u270e', (10 * argScale) + 'px "SF Mono", Monaco, monospace');
    const width = Math.ceil(Math.max(40 * argScale, textW + pencilW + 16 + chipW + linkW + 6 + (nodeData.literalRepr ? 16 : 0)));
    return {
      width,
      height: Math.round((22 + DRAG_HANDLE_HEIGHT) * argScale)  // content (padding 4+4 + line 14) + drag handle
    };
  }
    // Both fn and placeholder use fn-overlay rendering with potential MI rows.
    // Cap visible row width — names beyond this are truncated with an
    // ellipsis at render time and revealed in full via the hover popover.
    const lines = label.split('\n');
    const maxLineLen = 36;
    const maxLen = Math.max(...lines.map(l => {
      const cleanLen = l.replace(/[^\x20-\x7E]/g, '').length;
      return Math.min(cleanLen, maxLineLen);
    }));
    // Per-MI-cell floor so each cell still fits at least one icon-pair
    // worth of slack even when the names are very short. Without this,
    // a 3-cell MI row of `r404, r405, r500` collapses each cell to ~50px
    // and even the 4-character name truncates to "r…".
    const MIN_MI_CELL = 90;
    const widthFromMI = Math.max(...lines.map(l => {
      if (!l.includes(', ')) return 0;
      return l.split(', ').length * MIN_MI_CELL;
    }));
    // Share the single-row renderer's chrome budget: selected roots also
    // carry Run; MI cells retain their own actions without that button.
    const rootEntity = typeof lookups !== 'undefined' ? lookups?.fnMap?.get(nodeData.originalFnId) : null;
    const chrome = typeof fnRowChrome === 'function' ? fnRowChrome(nodeData.isRoot && !lines[0].includes(', '), rootEntity) : {rightPadding: 24};
    const iconBudget = chrome.rightPadding + 12;
    const width = Math.max(80, maxLen * 7 + iconBudget, widthFromMI);
    // `appendUseSiteHeader` prepends one extra row to non-nav-root
    // overlays whose fn has a global name (it skips local / anonymous
    // fns). Mirror the condition so row-height accounts for it.
    const ownFn = (typeof lookups !== 'undefined' && lookups
                   && lookups.fnMap && nodeData.originalFnId)
                  ? lookups.fnMap.get(nodeData.originalFnId) : null;
    const isLocalFn = !(ownFn?.name);
    const useSiteRow = (!nodeData.isRoot && !isLocalFn)
      ? (expansionState.has(nodeData.id)
          ? USE_SITE_HEADER_HEIGHT
          : USE_SITE_HEADER_SLIM_HEIGHT)
      : 0;
    const stripsExtra = isPlaceholder ? 0 : metadataStripsHeight(nodeData);
    const height = Math.max(30 + DRAG_HANDLE_HEIGHT,
                            computeFnOverlayHeight(label, width)
                            + useSiteRow
                            + stripsExtra);
    const fnScale = typographyScale();
    return { width: Math.round(width * fnScale), height: Math.round(height * fnScale) };
}

// ============================================================================
// BACKEND LAYOUT API
// ============================================================================

// A reload and a manual selection can request the same layout concurrently.
// Reloads (including auth changes) advance the graph generation. Keep only
// outstanding reads and give each renderer its own mutable node data.
const pendingLayouts = new Map();

async function readLayoutOnce(body, branch, generation, current) {
  const key = JSON.stringify([branch, generation, body]);
  const pending = pendingLayouts.get(key);
  if (pending) return structuredClone(await pending);
  const request = requestLayout(body, current);
  pendingLayouts.set(key, request);
  try {
    return await request;
  } finally {
    pendingLayouts.delete(key);
  }
}

async function requestLayout(body, current) {
  const readLayout = () => fetch(API.api_graph_layout, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body
  });
  let response;
  try {
    response = await readLayout();
  } catch (error) {
    // A network change can interrupt the read after a binding was saved.
    // Retry the read once, keeping the write and HTTP errors out of this path.
    if (error?.name !== 'TypeError' || !current()) throw error;
    response = await readLayout();
  }

  if (!response.ok) {
    console.error('Backend layout API failed:', response.status);
    return null;
  }

  return response.json();
}

/**
 * Fetch layout from backend API
 * @returns {Promise<{nodes: Array, edges: Array, layout: Map}>}
 *   - nodes: Array of {data: {id, label, type, ...}}
 *   - edges: Array of {data: {id, source, target, argName, ...}}
 *   - layout: Map nodeId -> {x, y, width, height, row, col}
 */
async function fetchBackendLayout() {
  const rootId = selectedFnId;
  const generation = typeof graphTypeGeneration === 'function' ? graphTypeGeneration() : null;
  if (!selectedFnId) {
    return { nodes: [], edges: [], layout: new Map() };
  }

  try {
    // Build expansions map: merge expansionState and previewState
    // previewState takes priority
    // Each entry is a spec: {full-depth: number, partial-fns: [fnId, ...]}
    const expansions = {};
    const specToWire = (spec) => ({
      'full-depth': spec.fullDepth,
      'partial-fns': Array.from(spec.partialFns || [])
    });
    expansionState.forEach((spec, nodeId) => {
      expansions[nodeId] = specToWire(spec);
    });
    previewState.forEach((spec, nodeId) => {
      expansions[nodeId] = specToWire(spec);
    });

    const requestBody = {
      'root-id': selectedFnId,
      expansions: expansions
    };

    const branch = () => typeof getCurrentBranchName === 'function' ? getCurrentBranchName() : null;
    const requestedBranch = branch();
    const current = () => rootId === selectedFnId && branch() === requestedBranch
      && (generation == null || generation === graphTypeGeneration());
    const body = JSON.stringify(requestBody);
    const data = await readLayoutOnce(body, requestedBranch, generation, current);
    if (!data) return null;
    // Dispatch layout immediately, but size cards only against this boot's
    // fresh types. This avoids a second layout request when metadata arrives.
    if (typeof gdWaitForGraphMetadata === 'function' && !await gdWaitForGraphMetadata()) return null;
    if (!current()) return null;

    // Handle different naming conventions: 'grid-pos' (Clojure kebab-case)
    const gridPos = data['grid-pos'] || data.gridPos || {};
    const nodes = data.nodes || [];
    const edges = data.edges || [];

    if (nodes.length === 0) {
      return { nodes: [], edges: [], layout: new Map() };
    }

    // Calculate sizes for all nodes
    const sizes = new Map();
    nodes.forEach(n => {
      sizes.set(n.data.id, calculateNodeSize(n.data));
    });

    // Calculate per-column gap based on:
    // 1. Longest edge label crossing each column boundary, INCLUDING the
    //    type-chip / sequence buttons / description badge that the
    //    overlays render alongside the label text. Without this the
    //    column gap is sized for the bare argName and the chips spill
    //    into the next column.
    // 2. Width spread in the column (max - min): wide nodes extend past
    //    narrow ones, so edges from narrow nodes start further left,
    //    needing more gap for labels.
    const colGaps = new Map();
    const CHAR_WIDTH = 9;
    const LABEL_PADDING = 30;
    // Chip widths stay in lock-step with editor-styles.css. The chip
    // itself is always rendered (read-only or editable); its visible
    // text depends on the resolved type — short for primitives
    // (`int`, `text`), long for fn-types (`(request)→ring-res…`).
    // We compute the actual chip text via `compactTypeChipText` per
    // edge so columns hosting fn-typed args reserve enough room for
    // the chip to fit between source-card and target-card without
    // crossing either.
    const CHIP_CHAR_PX     = 6;   // SF Mono 9px ≈ 5.5–6 px per char
    const CHIP_CHROME_PX   = 25;  // padding 8 + border 2 + margin 4 + slack
    const TRIGGER_WIDTH    = 16;  // `▸ / ▾` inline-expand trigger
    const DESC_BADGE_WIDTH = 19;  // 15 + 4 margin
    // A sequence group fans out AFTER its label: the branches' bend
    // (SEQ_FAN_GAP in editor-edges-svg.js), the per-item `×` and its
    // gap to the item all sit between the label and the column.
    const SEQ_FAN_EXTRA    = 14 + 18 + 12;
    edges.forEach(e => {
      const srcPos = gridPos[e.data.source];
      const tgtPos = gridPos[e.data.target];
      if (srcPos && tgtPos && e.data.argName) {
        const labelCol = Math.min(srcPos.col, tgtPos.col);
        const labelText = e.data.seqGroup ? (e.data.seqLabel || e.data.argName) : e.data.argName;
        const widestLine = labelText.split('\n').reduce(
          (max, line) => Math.max(max, line.length), 0);
        const editArg = (typeof argRowFromNode === 'function')
                        ? argRowFromNode(e.data) : null;
        const editable = editArg
                      && typeof implementationFnIds !== 'undefined'
                      && implementationFnIds.has(editArg['fn-id'])
                      && (typeof isAuthenticated === 'function'
                          ? isAuthenticated() : true);
        // First-paint builtin estimate only. The shared measured pass reserves
        // the actual selected edge-label width before settling the grid. Fall back to a short default when the
        // helpers aren't loaded yet (e.g. first paint before
        // editor-overlay-arg.js is fully wired).
        const rich = (editArg && typeof expectedSlotType === 'function')
                     ? expectedSlotType(editArg) : null;
        const flat = editArg?.type
                     ? String(editArg.type).replace(/^:/, '')
                     : 'any';
        const chipText = (typeof compactTypeChipText === 'function')
                         ? compactTypeChipText(rich, flat)
                         : flat;
        const chipChars = (chipText || '').length;
        let chipOverhead = DESC_BADGE_WIDTH
                         + (chipChars * CHIP_CHAR_PX + CHIP_CHROME_PX);
        if (editable) chipOverhead += TRIGGER_WIDTH;
        if (e.data.seqGroup) chipOverhead += SEQ_FAN_EXTRA;
        const labelWidth = (widestLine * CHAR_WIDTH + LABEL_PADDING + chipOverhead)
                         * typographyScale();
        const currentGap = colGaps.get(labelCol) || GRID_GAP_X;
        colGaps.set(labelCol, Math.max(currentGap, labelWidth));
      }
    });

    const {lefts: colLeftX, rights: colRightX} = computeColumnGeometry(
      gridPos, id => sizes.get(id)?.width, colGaps);

    // Calculate Y positions from the ESTIMATED card heights. The estimate is
    // only good enough to avoid a flash: a card's real height is content-driven
    // (the effects strip wraps to as many chip rows as it needs), so the layout
    // is corrected against measured heights as soon as the overlays exist —
    // `reflowFromMeasuredHeights`, which reuses `computeRowCenters`.
    _lastGridPos = gridPos;
    const rowCenterY = computeRowCenters(gridPos, (id) => sizes.get(id)?.height);

    // Build final layout
    // Left-align all nodes: x = leftX + nodeWidth/2
    // Overlay positions as: left = x*zoom + pan.x - nodeWidth/2*zoom = leftX*zoom + pan.x
    // This gives same left edge for all nodes in column regardless of width
    const layout = new Map();
    Object.entries(gridPos).forEach(([nodeId, pos]) => {
      const size = sizes.get(nodeId);
      if (size) {
        const leftX = colLeftX.get(pos.col);
        layout.set(nodeId, {
          x: leftX + size.width / 2,
          y: rowCenterY.get(pos.row),
          width: size.width,
          height: size.height,
          row: pos.row,
          col: pos.col
        });
      }
    });

    // Augment node data with colRightX (right edge of node's column).
    // Used by edge taxi-turn so the bend lands in the inter-column gap,
    // never inside a wider sibling node sharing the same column.
    // Also store computed layoutWidth/layoutHeight so graph node sizing matches
    // the actual overlay rendering (avoids overlay overflow into next row).
    nodes.forEach(n => {
      const pos = gridPos[n.data.id];
      if (pos) {
        n.data.colRightX = colRightX.get(pos.col);
      }
      const size = sizes.get(n.data.id);
      if (size) {
        n.data.layoutWidth = size.width;
        n.data.layoutHeight = size.height;
      }
    });

    return { nodes, edges, layout };
  } catch (error) {
    console.error('Backend layout fetch error:', error);
    return null;
  }
}

// ============================================================================
// EXPORTS (for Node.js testing)
// ============================================================================

if (typeof module !== 'undefined' && module.exports) {
  module.exports = {
    calculateNodeSize,
    fetchBackendLayout,
    taxiBendX
  };
}
