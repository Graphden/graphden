// Editor UI - selection + navigation controls + the shared
// previewDebounceTimer used by the expansion machinery.
//
// Sidebar rendering and the spec→state→preview machine for ancestor
// row click/hover live in editor-sidebar.js and editor-expansion.js
// respectively.

// ============================================================================
// DEBOUNCE
// ============================================================================

// `let` because editor-expansion.js rebinds the timer; biome.json's
// override turns off `useConst` for this file so the rule doesn't
// fight the cross-file-mutated convention.
// biome-ignore lint/style/useConst: reassigned in editor-expansion.js (one shared script scope)
let previewDebounceTimer = null;
const PREVIEW_DEBOUNCE_MS = 100;

// ============================================================================
// SELECTION
// ============================================================================

/**
 * Select a function by ID
 */
// Navigate to a fn wherever it lives: by id when the client has it
// loaded, else by qualified name through the server resolver (a fn
// deep in a collapsed namespace isn't in lookups yet). Shared by the
// Used-by rows, the peek panel's Open and the Recent list.
function gdNavigateToFn(fnId, qname) {
  if (fnId && typeof lookups !== 'undefined' && lookups?.fnMap?.has(fnId)) {
    selectFn(fnId);
    return;
  }
  if (qname && typeof selectFnByName === 'function') selectFnByName(qname);
}

let _navigationEpoch = 0;
let _navigationWork = Promise.resolve();
let _navigationChanged = Promise.resolve();
let _wakeNavigation = () => {};
function beginNavigation() {
  _wakeNavigation();
  _navigationChanged = new Promise(resolve => { _wakeNavigation = resolve; });
  return ++_navigationEpoch;
}
function gdInvalidateNavigation() {
  beginNavigation();
  _navigationWork = Promise.resolve();
}
async function gdWaitForSelectionRender() {
  let current;
  do {
    current = _navigationWork;
    await Promise.race([current, _navigationChanged]);
  } while (current !== _navigationWork);
}
window.gdInvalidateNavigation = gdInvalidateNavigation;
window.gdWaitForSelectionRender = gdWaitForSelectionRender;

function selectFn(fnId, updateHistory = true) {
  beginNavigation();
  // Re-selecting the SAME root — what every write's `loadGraphData` does —
  // keeps the canvas as the reader left it: unfolded cards stay unfolded,
  // dragged cards stay put. Only a change of root folds everything
  // (binding a ref on a child card unfolds it so the ref is
  // drawn; the refresh right after used to fold it straight back).
  const sameRoot = selectedFnId === fnId;
  selectedFnId = fnId;
  if (typeof gdPushRecentFn === 'function') gdPushRecentFn(fnId);
  if (!sameRoot) {
    expansionState.clear();
    previewState.clear();
    userMovedNodes.clear();
  }
  // Recompute the editable scope so arg-overlays + edge-labels gate
  // on the new root's transitive ref closure.
  if (typeof rebuildImplementationFnIds === 'function') rebuildImplementationFnIds();

  // Ensure the fn's namespace is expanded in the sidebar tree
  const fn = lookups.fnMap.get(fnId);
  if (fn) {
    const qname = getQualifiedFnName(fn);
    const parts = qname.split('.');
    parts.pop(); // remove fn name
    let nsPath = '';
    for (const part of parts) {
      nsPath = nsPath ? nsPath + '.' + part : part;
      expandedNamespaces.add(nsPath);
    }
  }

  updateEntityList(graphData);

  // Redesign 2026-08: reflect the selection in the right inspector.
  if (typeof gdInspectorRender === 'function') gdInspectorRender(fnId);

  // Scroll selected item into view
  const item = document.querySelector('[data-fn-id="' + fnId + '"]');
  if (item) item.scrollIntoView({ block: 'nearest' });

  if (fn && updateHistory) {
    const name = getQualifiedFnName(fn);
    window.history.pushState({graphdenFn: {id: fnId, name}}, '', '#' + name);
  }

  // Selecting a fn rebuilds the canvas AND the inspector without moving
  // focus, so a screen reader gets no signal that the entire working context
  // just changed. Polite: it follows a deliberate user action, it is not an
  // interruption.
  if (fn && typeof window.gdAnnounce === 'function') {
    window.gdAnnounce(getQualifiedFnName(fn) + ' selected');
  }

  _navigationWork = Promise.resolve(renderGraph(true));
  return _navigationWork;
}

// No selection at all — the state a fresh load without a hash shows: an
// empty canvas, the inspector's placeholder, no `.selected` row. This is
// where the editor goes after the SELECTED fn is deleted (⋯ → Delete, an
// undone create with no parent to return to); before it, the dead fn's
// card stayed on the canvas over a selection that no longer existed, and
// an empty hash could not clear it (a hash that is already empty fires no
// hashchange). `fetchBackendLayout` answers an empty layout for a null
// selection, so the plain render removes every node.
function gdClearSelection() {
  gdInvalidateNavigation();
  selectedFnId = null;
  expansionState.clear();
  previewState.clear();
  userMovedNodes.clear();
  if (graphData && typeof updateEntityList === 'function') updateEntityList(graphData);
  if (typeof gdInspectorRender === 'function') gdInspectorRender(null);
  try { window.history.pushState(null, '', '#'); } catch (_) { /* file:// */ }
  _navigationWork = Promise.resolve(renderGraph(false));
}
window.gdClearSelection = gdClearSelection;

/**
 * Select a function by name (simple `add` or qualified `core.arithmetic.add`).
 * Resolves against the loaded fn cache first, then — for a deep-link /
 * bookmark to a fn outside the loaded set — via the server (names are
 * globally unique). Async because that resolution may hit the network.
 */
// Select a fn the user JUST created. The create answered 2xx, so a resolve
// miss here is a stale read — not a wrong name: the org-scoped read path can
// trail its own write by a few hundred milliseconds, and a single attempt
// turned "created" into the toast “Function not found: <the name you just
// typed>”. Reproduced on a tenancy stack while walking tutorial lesson 30,
// where it also stalled the lesson: the tour was waiting for the fn to be
// selected. Retry briefly, then fall through to the normal select so a
// genuine miss still reports itself.
async function selectJustCreatedFn(name, tries = 12, gapMs = 250) {
  if (!name) return;
  const epoch = beginNavigation();
  for (let i = 0; i < tries; i++) {
    if (epoch !== _navigationEpoch) return;
    if (typeof resolveFnByName !== 'function') break;
    try {
      if (await resolveFnByName(name)) break;
    } catch (_) { /* keep trying — the write already succeeded */ }
    await new Promise((r) => setTimeout(r, gapMs));
  }
  if (epoch === _navigationEpoch && typeof selectFnByName === 'function') await selectFnByName(name);
}
window.selectJustCreatedFn = selectJustCreatedFn;


function selectFnByName(name, updateHistory = true) {
  _navigationWork = resolveFnSelection(name, updateHistory, beginNavigation());
  return _navigationWork;
}

async function resolveFnSelection(name, updateHistory, epoch) {
  const current = () => epoch === _navigationEpoch;
  if (!graphData) return;
  // Identity bookmarks and a tab's own selection can reopen the exact subtree.
  // For a name, confirm it still belongs to that row in the current branch.
  const identityBookmark = /^fn:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(name);
  const previous = window.history.state?.graphdenFn;
  const previousId = previous?.name === name ? previous?.id : null;
  const id = identityBookmark ? name.slice(3).toLowerCase() : previousId;
  if (id) {
    const loaded = await ensureSubtreeFor(id).catch(error => {
      if (identityBookmark) throw error;
      return false;
    });
    if (!current()) return;
    const row = loaded ? graphData?.fns.find(fn => fn.id === id) : null;
    if (row && (identityBookmark || getQualifiedFnName(row) === name)) {
      if (typeof gdShellSurface === 'function') gdShellSurface('build', null, {pushHash: false});
      await selectFn(id, updateHistory);
      return;
    }
    if (identityBookmark) return;
  }
  // Fast path: already-loaded fn (simple or qualified name).
  let fn = (graphData.fns || []).find(f => f.name === name);
  if (!fn && lookups) {
    fn = (graphData.fns || []).find(f => getQualifiedFnName(f) === name);
  }
  // Slow path: resolve by name via the server. The resolver itself
  // understands slash-qualified (ns.path/name, incl. the root "/foo"
  // spelling), legacy dotted, and bare forms — stripping to the last
  // segment here used to defeat disambiguation for duplicated names.
  if (!fn && typeof resolveFnByName === 'function') {
    try {
      const resolved = await resolveFnByName(name);
      if (!current()) return;
      if (resolved) fn = resolved;
    } catch (err) {
      console.error('selectFnByName resolution failed', err);
    }
  }
  if (!current()) return;
  // Display-name fallback: the tree shows private names WITHOUT their
  // `_` prefix (displayLabel), so a name a user copied from the UI may
  // be the stripped form. Retry with `_` on the last segment before
  // declaring not-found — the canonical name stays authoritative.
  if (!fn && typeof name === 'string' && name
      && !name.split(/[./]/).pop().startsWith('_')) {
    const privatized = name.replace(/([^./]+)$/, '_$1');
    fn = (graphData.fns || []).find(f => f.name === privatized)
      || (lookups
          ? (graphData.fns || []).find(f => getQualifiedFnName(f) === privatized)
          : null);
    if (!fn && typeof resolveFnByName === 'function') {
      try { fn = await resolveFnByName(privatized); } catch (_) { /* below */ }
      if (!current()) return;
    }
  }
  if (!fn) {
    if (typeof gdToast === 'function') {
      // Silent-failure was worse than any message: the URL updated but
      // the canvas kept the previous fn, with no hint why.
      gdToast('Function not found: ' + name);
    }
    // A dead hash (fn lived only on a deleted branch, was renamed, …)
    // must not survive in the URL — a reload or share would repeat the
    // silent-empty canvas.
    try {
      const cur = decodeURIComponent((location.hash || '').replace(/^#/, ''));
      if (cur && cur === name) {
        history.replaceState(null, '', location.pathname + location.search);
      }
    } catch (_) { /* URL untouched */ }
  }
  if (fn) {
    // A caller that awaits navigation now waits for the selected graph's
    // subtree, layout and overlays, which renderGraph owns. The mutation
    // refresh fence must not open while a stale canvas is still displayed.
    await selectFn(fn.id, updateHistory);
  }
}


// ============================================================================
// TOAST — minimal transient notice (bottom-center, auto-fades).
// ============================================================================

let _gdToastEl = null;
let _gdToastTimer = null;
// `kind` is 'error' for a notice the reader must not miss: it is styled as a
// failure and stays twice as long, because such a message names something
// that did NOT happen and usually what to do about it.
function gdToast(message, kind) {
  if (!_gdToastEl) {
    _gdToastEl = document.createElement('div');
    _gdToastEl.setAttribute('aria-live', 'polite');
    document.body.appendChild(_gdToastEl);
  }
  const failure = kind === 'error';
  _gdToastEl.className = 'gd-toast' + (failure ? ' gd-toast-error' : '');
  _gdToastEl.setAttribute('role', failure ? 'alert' : 'status');
  _gdToastEl.textContent = message;
  _gdToastEl.classList.add('gd-toast-visible');
  if (_gdToastTimer) clearTimeout(_gdToastTimer);
  _gdToastTimer = setTimeout(() => {
    _gdToastEl.classList.remove('gd-toast-visible');
  }, failure ? 8000 : 3500);
}
window.gdToast = gdToast;

// ============================================================================
// NAVIGATION CONTROLS
// ============================================================================

const ZOOM_STEP = 0.15;

/** Zoom in (dir=1) or out (dir=-1) relative to viewport center. */
function navZoom(dir) {
  if (!gv.ready()) return;
  const newZoom = Math.max(0.1, Math.min(3, gv.zoom() + dir * ZOOM_STEP));
  gv.setZoom(newZoom, viewportCentre());
  applyViewportTransform();
  updateZoomSlider();
}

/** Zoom to an absolute level (from the slider). */
function navZoomTo(level) {
  if (!gv.ready()) return;
  const clamped = Math.max(0.1, Math.min(3, level));
  gv.setZoom(clamped, viewportCentre());
  // Slider `oninput` fires per pixel of thumb travel — the overlays' graph
  // coordinates haven't changed, only the viewport, so this stays O(1).
  applyViewportTransform();
}

/** The point the zoom controls hold fixed: the middle of the drawing surface. */
function viewportCentre() {
  return { x: gv.width() / 2, y: gv.height() / 2 };
}

/** Sync the slider thumb with the current zoom level. */
function updateZoomSlider() {
  const slider = document.getElementById('zoom-slider');
  if (slider && gv.ready()) slider.value = Math.round(gv.zoom() * 100);
}

/** Fit all nodes in the viewport (the ⊙ nav button). */
function navResetZoom() {
  if (!gv.ready() || gv.nodes().length === 0) return;
  fitInVisibleArea(50);
  applyViewportTransform();
  updateZoomSlider();
}

/**
 * Refit ONLY when part of the graph lies outside the visible viewport —
 * called after an expansion reveals new nodes, so they never land
 * off-screen, while a graph that already fits keeps the user's pan/zoom.
 */
function fitGraphIfOverflowing() {
  if (typeof gv === 'undefined' || !gv.ready() || gv.nodes().length === 0) return;
  const bb = (typeof graphBoundingBox === 'function') ? graphBoundingBox() : null;
  const surface = (typeof viewportContainer === 'function') ? viewportContainer() : null;
  if (!bb || !surface || bb.w <= 0) return;
  const z = viewport.zoom;
  const x1 = bb.x1 * z + viewport.pan.x;
  const y1 = bb.y1 * z + viewport.pan.y;
  const x2 = bb.x2 * z + viewport.pan.x;
  const y2 = bb.y2 * z + viewport.pan.y;
  const visible = visibleGraphRect();
  if (!visible) return;
  const m = 8; // px tolerance — don't refit over a sliver
  const fits = x1 >= visible.left - m && y1 >= visible.top - m
            && x2 <= visible.right + m
            && y2 <= visible.bottom + m;
  if (!fits) navResetZoom();
}

/** Pan to center the root node in the viewport. */
function navGoToRoot() {
  if (!gv.ready()) return;
  const nodes = gv.nodes();
  if (nodes.length === 0) return;
  // Root = node with selectedFnId as originalFnId
  const rootNode = nodes.find(n => n.data('isRoot')) || nodes[0];
  gv.centerOn(rootNode, 200);
  setTimeout(() => { applyViewportTransform(); updateZoomSlider(); }, 250);
}

/** Reset all user-moved nodes to their layout positions. */
function navResetPositions() {
  if (!gv.ready()) return;
  userMovedNodes.clear();
  savedUserPositions.clear();
  renderGraph(false);
}
