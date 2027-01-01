// Editor Main - Entry point and initialization
// Depends on: editor-state.js, editor-data.js, editor-ui.js, editor-render.js

// ============================================================================
// LAZY, SUBTREE-AWARE GRAPH LOADER
// ============================================================================
//
// The editor no longer pulls every fn on load. The client holds only what
// it is showing, and asks the server scoped questions:
//
//   initGraph()     -> GET ?scope=tree   — namespaces + per-namespace
//                      named-fn counts. O(namespaces). The sidebar paints a
//                      collapsed tree from this; NO fn leaves are loaded yet.
//   expand a ns     -> loadNamespaceFns(nsId) -> ?scope=namespace — that
//                      namespace's light fn rows (the sidebar drives this).
//   filter box      -> searchFns(q) -> ?scope=search — capped name matches.
//   select a fn     -> ensureSubtreeFor(fnId) -> ?scope=subtree — the fn's
//                      slots/bindings/items + its transitive fn closure.
//   resolve a name  -> resolveFnByName(name) -> cache, namespace or name search.
//
// `graphData.fns` is an ACCUMULATING cache (`_knownFns`), seeded lazily by
// all of the above — never the whole graph at once. BY-ID lookups
// (`lookups.fnMap`) stay correct for anything the user has actually loaded;
// a selected fn's subtree always includes every fn it references, so its
// view renders completely.
let _knownFns = new Map();            // fn-id -> fn row (light or full), merged
let _loadedNamespaceIds = new Set();  // namespaces whose fn leaves are loaded
let _subtreeRootId = null;
// In-flight subtree fetches, keyed by fn-id. Keyed (not a single shared
// promise) because two quick selectFn calls for DIFFERENT fns must not share
// one promise: the old single-slot guard returned fn A's in-flight promise to
// fn B's call, so B awaited A's subtree and rendered A's bindings for B. Mirror
// of `_nsFetchInFlight` below.
const _subtreeFetchInFlight = new Map();
// Subtree epochs. `_subtreeEpoch` is bumped by every fetch that starts and by
// the reload phase: a fetch installs its RELATIONAL rows (slots / bindings /
// items + `_subtreeRootId`) only while it is still the latest — a late
// subtree requested BEFORE a mutation's reload used to land after it,
// reinstall the old bindings into the fresh shell and pin them there.
// `_subtreeResetEpoch` moves only with the reload phase: a fetch overtaken
// by another ROOT still contributes its fn rows to the accumulating cache
// (they are as current as any), one from before a reload contributes nothing.
let _subtreeEpoch = 0;
let _subtreeResetEpoch = 0;
let _typesReadyEpoch = -1;
// Authentication changes invalidate every server-fed graph reply, including
// requests already in flight under the previous account.
let _graphAuthEpoch = 0;

// Merge freshly-fetched fn rows into the accumulating cache. Full (subtree)
// rows and light (tree/namespace/search) rows coexist: a later light row
// spreads over an earlier full row, keeping the full row's extra columns and
// refreshing the shared ones (role, ref-counts, name, namespace-id).
function mergeKnownFns(rows) {
  for (const f of (rows || [])) {
    if (!f?.id) continue;
    const prev = _knownFns.get(f.id);
    _knownFns.set(f.id, prev ? { ...prev, ...f } : f);
  }
}

// Point graphData.fns at the current cache snapshot + rebuild lookups.
function syncKnownFnsIntoGraph() {
  if (!graphData) return;
  graphData.fns = Array.from(_knownFns.values());
  lookups = buildLookups(graphData);
}
window.syncKnownFnsIntoGraph = syncKnownFnsIntoGraph;

// True once a namespace's fn leaves have been fetched. The sidebar uses
// this to decide whether an expanded node can render leaves or must load.
function isNamespaceLoaded(nsId) {
  return _loadedNamespaceIds.has(nsId || '');
}
window.isNamespaceLoaded = isNamespaceLoaded;

// True while a namespace's fetch is in flight. The sidebar checks this so it
// triggers loadNamespaceFns (with its re-render `.then`) exactly ONCE per
// load — re-rendering while a fetch is pending (e.g. many namespaces
// expanded at once) must not keep attaching fresh `.then` callbacks, which
// would fan out into a re-render storm when the promise finally resolves.
function isNamespaceLoading(nsId) {
  return _nsFetchInFlight.has(nsId || '');
}
window.isNamespaceLoading = isNamespaceLoading;

// Fetch one namespace's fn leaves (light rows) and merge them. `nsId` may be
// null for the "(root)" bucket (namespace-less fns). Caches per-ns so a
// re-expand doesn't refetch; loadGraphData() clears the set on mutation. An
// in-flight map dedupes concurrent calls for the same namespace — the sidebar
// re-renders (and re-invokes this) many times while a fetch is pending, e.g.
// when several namespaces are expanded at once.
const _nsFetchInFlight = new Map();
// Every namespace projection scans the authorized graph. A reset invalidates
// its result but cannot stop work already running on the server. Keep the
// concurrency bound across resets and skip stale requests still in the queue.
const _namespaceQueue = [];
let _activeNamespaceLoads = 0;
async function withNamespaceCapacity(load) {
  if (_activeNamespaceLoads < 2) _activeNamespaceLoads++;
  else await new Promise(resolve => _namespaceQueue.push(resolve));
  try {
    await load();
  } finally {
    if (_namespaceQueue.length) _namespaceQueue.shift()();
    else _activeNamespaceLoads--;
  }
}

async function loadNamespaceFns(nsId) {
  const key = nsId || '';
  const authEpoch = _graphAuthEpoch;
  const graphEpoch = _subtreeResetEpoch;
  if (_loadedNamespaceIds.has(key)) return;
  if (_nsFetchInFlight.has(key)) return _nsFetchInFlight.get(key);
  const p = withNamespaceCapacity(async () => {
    if (authEpoch !== _graphAuthEpoch || graphEpoch !== _subtreeResetEpoch) return;
    const url = API.api_graph_entities + '?scope=namespace'
      + (nsId ? '&namespace-id=' + encodeURIComponent(nsId) : '');
    const r = await fetch(url);
    if (authEpoch !== _graphAuthEpoch || graphEpoch !== _subtreeResetEpoch) return;
    if (!r.ok) throw new Error('loadNamespaceFns HTTP ' + r.status);
    const payload = await r.json();
    if (authEpoch !== _graphAuthEpoch || graphEpoch !== _subtreeResetEpoch) return;
    mergeKnownFns(payload.fns);
    _loadedNamespaceIds.add(key);
    syncKnownFnsIntoGraph();
  });
  _nsFetchInFlight.set(key, p);
  try { await p; } finally {
    if (_nsFetchInFlight.get(key) === p) _nsFetchInFlight.delete(key);
  }
}
window.loadNamespaceFns = loadNamespaceFns;

const _searchInFlight = new Map();

// Server-side name search (filter box + pickers). Returns the matching light
// fn rows (also merged into the cache so BY-ID reads see them).
async function searchFns(q) {
  const needle = (q || '').trim();
  if (!needle) return { fns: [], truncated: false };
  if (_searchInFlight.has(needle)) return _searchInFlight.get(needle);
  const pending = fetchSearchRows(needle, _graphAuthEpoch, _subtreeResetEpoch);
  _searchInFlight.set(needle, pending);
  try { return await pending; } finally {
    if (_searchInFlight.get(needle) === pending) _searchInFlight.delete(needle);
  }
}

async function fetchSearchRows(needle, authEpoch, graphEpoch) {
  const r = await fetch(API.api_graph_entities + '?scope=search&q=' + encodeURIComponent(needle));
  if (authEpoch !== _graphAuthEpoch || graphEpoch !== _subtreeResetEpoch) return {fns: [], truncated: false};
  if (!r.ok) throw new Error('searchFns HTTP ' + r.status);
  const payload = await r.json();
  if (authEpoch !== _graphAuthEpoch || graphEpoch !== _subtreeResetEpoch) return {fns: [], truncated: false};
  mergeKnownFns(payload.fns);
  syncKnownFnsIntoGraph();
  return { fns: payload.fns || [], truncated: !!payload['truncated?'] };
}
window.searchFns = searchFns;

// Resolve a fn by name to its row. Names are unique PER NAMESPACE
// (ADR-identity-model stage 5), so the input may be qualified —
// `ns.path/name` pins the namespace; a bare name resolves when it is
// unique. Check the accumulating cache, then the named namespace
// or a server search for an unqualified name. A bare name matching fns in SEVERAL
// namespaces warns with the qualified candidates and returns the
// first match (deep-links predating duplication keep working; new
// links should qualify). Used by deep-link nav, type-override
// resolution, base-fn links, secret-leaf, etc.
async function resolveFnByName(name) {
  if (!name) return null;
  // slash >= 0: the backend's ROOT-namespace spelling is "/foo"
  // (empty ns before the slash) — `> 0` used to misread it as a
  // bare name "/foo" that matches nothing. wantNs === '' now
  // legitimately means "the root namespace".
  const slash = name.indexOf('/');
  const wantNs = slash >= 0 ? name.slice(0, slash) : null;
  const bare = slash >= 0 ? name.slice(slash + 1) : name;
  const nsPathOf = (f) => {
    // '' (not null) for a root-ns fn, so wantNs === '' can match it.
    if (f['namespace-id'] == null) return '';
    const p = lookups?.nsPathMap?.get(f['namespace-id']);
    return p || null;
  };
  const matches = (pool) => {
    const hits = [];
    for (const f of pool) {
      if (f.name !== bare) continue;
      if (wantNs !== null && nsPathOf(f) !== wantNs) continue;
      hits.push(f);
    }
    return hits;
  };
  const pick = (hits) => {
    if (hits.length === 0) return null;
    if (hits.length > 1) {
      const qual = hits.map(f => (nsPathOf(f) || '?') + '/' + f.name);
      const msg = '"' + bare + '" exists in several namespaces — picked '
                  + qual[0] + '. Qualify as ns.path/name to pin. '
                  + 'Candidates: ' + qual.join(', ');
      console.warn('resolveFnByName: ' + msg);
      if (typeof window.showTransientWarning === 'function') {
        window.showTransientWarning('Ambiguous name: ' + msg, 8000);
      }
    }
    return hits[0];
  };
  const cached = pick(matches(_knownFns.values()));
  if (cached) return cached;
  // A qualified lookup (including the secret-leaf badge at boot) can
  // share the sidebar's namespace request. A global search scans every
  // visible name and can truncate before reaching this namespace.
  if (wantNs !== null && lookups?.nsPathMap) {
    const ids = wantNs === '' ? [null] : Array.from(lookups.nsPathMap)
      .filter(([, path]) => path === wantNs).map(([id]) => id);
    if (ids.length === 1) {
      const authEpoch = _graphAuthEpoch;
      const graphEpoch = _subtreeResetEpoch;
      await loadNamespaceFns(ids[0]);
      if (authEpoch !== _graphAuthEpoch || graphEpoch !== _subtreeResetEpoch) return null;
      return pick(matches(_knownFns.values()));
    }
  }
  const { fns } = await searchFns(bare);
  const found = pick(matches(fns));
  if (found) return found;
  // Legacy dotted-qualified input ("a.b.foo" — the old hash form, or
  // a dotted candidate label): retry as qualified "a.b/foo", then as
  // the bare last segment.
  if (slash < 0 && name.includes('.')) {
    const cut = name.lastIndexOf('.');
    const q = await resolveFnByName(name.slice(0, cut) + '/' + name.slice(cut + 1));
    if (q) return q;
    return resolveFnByName(name.slice(cut + 1));
  }
  return null;
}
window.resolveFnByName = resolveFnByName;

// Resolves true once `fnId`'s subtree is the installed one, false when this
// fetch was superseded before it landed (its rows are then dropped).
async function ensureSubtreeFor(fnId) {
  if (!fnId) return false;
  // The root is published only after its input view is installed. Replacing
  // that view on Run would invalidate the open card's editing controls.
  if (_subtreeRootId === fnId) return true;
  if (_subtreeFetchInFlight.has(fnId)) return _subtreeFetchInFlight.get(fnId);
  const epoch = ++_subtreeEpoch;
  const resetEpoch = _subtreeResetEpoch;
  const p = (async () => {
    const r = await fetch(
      API.api_graph_entities + '?scope=subtree&root-id=' + encodeURIComponent(fnId));
    if (!r.ok) throw new Error('ensureSubtreeFor HTTP ' + r.status);
    const sub = await r.json();
    if (resetEpoch !== _subtreeResetEpoch) return false;
    // Keep the authorized input view scoped to the installed subtree, away
    // from known function rows which outlive selection changes.
    const root = sub.fns?.find(row => row.id === fnId);
    const input = root?.['structured-input'] ?? null;
    if (root) delete root['structured-input'];
    if (epoch !== _subtreeEpoch) {
      mergeKnownFns(sub.fns);
      syncKnownFnsIntoGraph();
      return false;
    }
    // Merge the subtree's fns (the selected fn + its full transitive
    // closure) into the cache, and overlay its heavy relational rows.
    // Namespaces / counts stay from the :tree load.
    mergeKnownFns(sub.fns);
    graphData.slots = sub.slots;
    graphData['fn-slots'] = sub['fn-slots'];
    graphData.bindings = sub.bindings;
    graphData['list-items'] = sub['list-items'];
    graphData['structured-input'] = input;
    _subtreeRootId = fnId;
    syncKnownFnsIntoGraph();
    window.gdInspectorSubtreeReady?.(fnId);
    return true;
  })();
  _subtreeFetchInFlight.set(fnId, p);
  try { return await p; } finally {
    // Only our own entry: a reload may have cleared the map and a fresh
    // fetch for the same fn taken the slot meanwhile.
    if (_subtreeFetchInFlight.get(fnId) === p) _subtreeFetchInFlight.delete(fnId);
  }
}
window.ensureSubtreeFor = ensureSubtreeFor;

window.gdStructuredInputFor = function structuredInputFor(fnId) {
  return _subtreeRootId === fnId ? graphData?.['structured-input'] : null;
};

// Fresh empty graph shell seeded from a `:tree` payload. Slots/bindings are
// filled per-fn by ensureSubtreeFor; fns accumulate via the cache.
function graphShellFromTree(tree) {
  return {
    fns: [],
    namespaces: tree.namespaces || [],
    counts: tree.counts || [],
    slots: [], 'fn-slots': [], bindings: [], 'list-items': [],
  };
}

// ============================================================================
// INITIALIZATION
// ============================================================================

// ----------------------------------------------------------------------------
// The shared RELOAD PHASE of `initGraph` (boot + structural refresh) and
// `loadGraphData` (post-mutation refresh). Both replace the whole client
// graph from a fresh `?scope=tree` payload; the two halves below are the
// part they share, written once so the race fixes live in one place.
// ----------------------------------------------------------------------------

// Before the fetches: forget every per-fn cache so stale / renamed /
// deleted rows don't linger. The sidebar re-fetches leaves for
// still-expanded namespaces on its next render, and ensureSubtreeFor
// re-primes the selected fn.
function graphTypeGeneration() { return _subtreeResetEpoch; }
function graphTypesReady() {
  return _typesReadyEpoch === _subtreeResetEpoch && _subtreeRootId != null
    && (typeof selectedFnId === 'undefined' || selectedFnId == null || _subtreeRootId === selectedFnId);
}

// Only boot/auth loads opt into progressive navigation. Mutation refreshes
// retain the complete interaction fence. Metadata readiness is separate from
// a painted tree, and failed metadata never certifies editing.
let _progressiveGraph = null;
function gdGraphEditsReady() { return _graphRefreshDepth === 0 && (!_progressiveGraph || _progressiveGraph.ready); }
function gdWaitForGraphMetadata() { return _progressiveGraph?.metadata || Promise.resolve(true); }
window.gdGraphEditsReady = gdGraphEditsReady;
window.gdWaitForGraphMetadata = gdWaitForGraphMetadata;

function syncProgressiveGraphFence() {
  const pending = _progressiveGraph && !gdGraphEditsReady();
  for (const el of document.querySelectorAll?.('#entity-list .ns-row-actions') || []) el.inert = !!pending;
  if (pending && _progressiveGraph.treeReady) {
    const prior = _graphRefreshLocked.find(({el}) => el.id === 'entity-list'
      || el === document.getElementById('entity-list'));
    if (prior) {
      prior.el.inert = prior.inert;
      prior.el.setAttribute('aria-busy', 'false');
    }
  }
}
window.gdSyncProgressiveGraphFence = syncProgressiveGraphFence;


// A mutation refresh temporarily has no usable lookups: resetGraphCaches()
// invalidates them before the replacement tree/subtree arrive. Keep the old
// controls visible for continuity, but make their whole interaction surface
// inert until the new graph has rendered. This one fence covers Inspector,
// canvas and Explorer callers, including refreshes started by legacy
// fire-and-forget onSaved callbacks. Auth/navigation remain outside it.
let _graphRefreshDepth = 0;
let _graphRefreshLocked = [];
function beginGraphRefresh() {
  if (++_graphRefreshDepth === 1 && typeof gdUndoGraphRefresh === 'function') gdUndoGraphRefresh(true);
  if (_graphRefreshDepth === 1 && _graphRefreshLocked.length === 0) {
    _graphRefreshLocked = ['graph-container', 'gd-inspector', 'entity-list']
      .map((id) => document.getElementById(id))
      .filter(Boolean)
      .map((el) => {
        const prior = {el, inert: el.inert, busy: el.getAttribute('aria-busy')};
        el.inert = true;
        el.setAttribute('aria-busy', 'true');
        return prior;
      });
  }
  for (const {el} of _graphRefreshLocked) {
    el.inert = true;
    el.setAttribute('aria-busy', 'true');
  }
  let ended = false;
  return () => {
    if (ended) return;
    ended = true;
    if (--_graphRefreshDepth !== 0) return;
    if (typeof gdUndoGraphRefresh === 'function') gdUndoGraphRefresh(false);
    if (!gdGraphEditsReady()) { syncProgressiveGraphFence(); return; }
    for (const {el, inert, busy} of _graphRefreshLocked) {
      el.inert = inert;
      if (busy === null) el.removeAttribute('aria-busy');
      else el.setAttribute('aria-busy', busy);
    }
    _graphRefreshLocked = [];
    syncProgressiveGraphFence();
    window.dispatchEvent(new Event('gd-graph-ready'));
  };
}

// Undo can be offered as soon as a write succeeds, while the write's
// follow-up refresh is still replacing the graph shell. Keep its inverse
// behind that refresh so the two reloads cannot install out of order.
function gdWaitForGraphReady() {
  if (_graphRefreshDepth === 0 && gdGraphEditsReady()) return Promise.resolve();
  return new Promise((resolve) => window.addEventListener('gd-graph-ready', resolve, {once: true}));
}
window.gdWaitForGraphReady = gdWaitForGraphReady;

function resetGraphCaches() {
  if (_progressiveGraph) _progressiveGraph.finish(false);
  _progressiveGraph = null;
  if (typeof gdInvalidateNavigation === 'function') gdInvalidateNavigation();
  if (typeof invalidateGraphRender === 'function') invalidateGraphRender();
  if (typeof hideAllInlineHosts === 'function') hideAllInlineHosts();
  if (typeof hideRowActionsPopover === 'function') hideRowActionsPopover();
  if (typeof hideDescriptionTooltip === 'function') hideDescriptionTooltip(true);
  if (typeof closeChildCreateMenu === 'function') closeChildCreateMenu();
  for (const chip of document.querySelectorAll?.('.arg-type-chip[role="button"]') || []) {
    chip.setAttribute('aria-disabled', 'true');
    chip.setAttribute('tabindex', '-1');
    chip.title = 'Updating type contract…';
  }
  _subtreeRootId = null;
  _subtreeEpoch += 1;
  _subtreeResetEpoch += 1;
  _subtreeFetchInFlight.clear();
  _searchInFlight.clear();
  _nsFetchInFlight.clear();
  _knownFns = new Map();
  _loadedNamespaceIds = new Set();
}

window.addEventListener('gd-auth-changed', () => {
  _graphAuthEpoch++;
  resetGraphCaches();
  _nsFetchInFlight.clear();
  graphData = null;
  lookups = null;
  richTypes = {};
  VALUE_KINDS = [];
  if (typeof gdInvalidateSecretsAuth === 'function') gdInvalidateSecretsAuth();
  if (typeof gdInvalidateExplorerAuth === 'function') gdInvalidateExplorerAuth();
  if (typeof gdInvalidateViewAuth === 'function') gdInvalidateViewAuth();
  if (typeof renderEntityList === 'function') renderEntityList(null);
});

// After the fetches: install the fresh shell and what rides with it.
// `typeResp` is the GET /api/types response (null / not-ok → the registry
// is left as it was); `onTypesUnparseable(err)` decides what a broken body
// means for the caller.
async function installGraphShell(tree, typeResp, onTypesUnparseable, authEpoch, typesEpoch) {
  if (authEpoch !== _graphAuthEpoch || typesEpoch !== _subtreeResetEpoch) return false;
  graphData = graphShellFromTree(tree);
  // The shell has NO subtree — say so again. A selection's `ensureSubtreeFor`
  // that landed during the caller's awaits set `_subtreeRootId` to its fn and
  // put the rows into the OLD graphData; left standing, its guard
  // (`root === fn && bindings is an array`) would take the shell's empty
  // `[]` for that fn's rows and skip the refetch — a card whose list the
  // layout draws while the client's lookups hold no binding for it
  // (edit-seals e2e, 2026-09-20).
  _subtreeRootId = null;
  // Hydrate the fresh shell from the fn cache, not `buildLookups` alone:
  // the cache was reset before the fetches, so whatever it holds now
  // arrived DURING them — a lazy `loadNamespaceFns` the previous render
  // started, whose fetch landed while the tree was in flight. It marked its
  // namespace loaded and synced its rows into the OLD graphData; a shell
  // built without them rendered that namespace as "loaded, no leaves" and
  // never refetched (the edit-sidebar-filter flake: `initGraph` on top of a
  // still-settling boot, 2026-09-19).
  syncKnownFnsIntoGraph();
  // The row-actions popover HTML bakes the fn's name, description and the
  // ⚙ Service blocked reason — all of which a reload can have changed.
  if (typeof _rowActionsHtmlCache !== 'undefined') _rowActionsHtmlCache.clear();
  // The type panels' "Used by N" counts change with the same writes.
  if (typeof typeUsagesCache !== 'undefined') typeUsagesCache.clear();
  if (typeResp) await installGraphTypes(typeResp, onTypesUnparseable, authEpoch, typesEpoch);
  return authEpoch === _graphAuthEpoch && typesEpoch === _subtreeResetEpoch;
}

async function installGraphTypes(typeResp, onTypesUnparseable, authEpoch, typesEpoch) {
  if (typeResp?.ok) {
    try {
      const parsed = await typeResp.json();
      if (authEpoch !== _graphAuthEpoch || typesEpoch !== _subtreeResetEpoch) return false;
      richTypes = parsed;
      _typesReadyEpoch = typesEpoch;
    } catch (err) {
      if (authEpoch !== _graphAuthEpoch || typesEpoch !== _subtreeResetEpoch) return false;
      onTypesUnparseable(err);
    }
    // Server-partial popovers key rich args by binding-id in
    // `_rowActionsUseSiteArgs`; entries staled by this refresh would
    // otherwise accumulate for the whole session.
    if (typeof _rowActionsUseSiteArgs !== 'undefined') _rowActionsUseSiteArgs.clear();
  }
  return authEpoch === _graphAuthEpoch && typesEpoch === _subtreeResetEpoch
    && _typesReadyEpoch === typesEpoch;
}


// Repaint the Explorer from the installed shell. A graph write can change
// who uses what / the views saved in the graph — drop the graph-views cache
// and re-evaluate an active server-side filter set
// (editor-explorer-filters.js).
function repaintExplorer() {
  if (typeof gdInvalidateSharedViews === 'function') gdInvalidateSharedViews();
  if (typeof gdRenderFilterChips === 'function') gdRenderFilterChips();
  if (typeof gdSyncViewChip === 'function') gdSyncViewChip();
  updateEntityList(graphData);
  if (typeof gdRefreshViewMembers === 'function') gdRefreshViewMembers();
  // An active search shows the server's pre-write matches — re-ask.
  if (typeof requerySearch === 'function') requerySearch();
}

/**
 * Initialize the graph editor
 */
async function initGraph({progressive = false, preserveSelection = false, selectCreatedId = null} = {}) {
  const selectionId = preserveSelection && typeof selectedFnId !== 'undefined' ? selectedFnId : null;
  const selectionHash = window.location.hash;
  const endRefresh = beginGraphRefresh();
  let current = () => true;
  let boot = null;
  try {
    const authEpoch = _graphAuthEpoch;
    resetGraphCaches();
    const typesEpoch = _subtreeResetEpoch;
    current = () => authEpoch === _graphAuthEpoch && typesEpoch === _subtreeResetEpoch;
    boot = progressive ? {ready: false, treeReady: false} : null;
    if (boot) {
      boot.metadata = new Promise(resolve => { boot.finish = resolve; });
      _progressiveGraph = boot;
    }
    // The tree remains the auth gate: an anonymous boot issues no metadata or
    // service requests. Start secondaries at the headers, paint at the body.
    const entResp = await fetch(API.api_graph_entities + '?scope=tree');
    if (!current()) return;
    if (entResp.status === 401) {
      if (boot) boot.finish(false);
      clearAuthPassword();
      // Clearing our own rejected credential emits gd-auth-changed. Only a
      // further auth change while awaiting accounts should cancel this wall.
      const wallEpoch = _graphAuthEpoch;
      const wallGraphEpoch = _subtreeResetEpoch;
      if (window.gdAccountsReady) await window.gdAccountsReady;
      if (wallEpoch !== _graphAuthEpoch || wallGraphEpoch !== _subtreeResetEpoch) return;
      if (typeof graphdenAccountsMode === 'function' && graphdenAccountsMode()) {
        const next = location.pathname + location.search + location.hash;
        location.href = '/login?next=' + encodeURIComponent(next);
      } else if (typeof openAuthPopover === 'function') {
        void openAuthPopover('Sign in to use the editor');
      }
      return;
    }
    if (!entResp.ok) throw new Error('Graph tree HTTP ' + entResp.status);
    const metadata = Promise.all([
      fetch(API.api_types).catch(() => null),
      fetch(API.api_value_kinds).catch(() => null),
    ]);
    // Services annotate the tree independently; they never certify editing.
    if (typeof loadServicesEager === 'function') {
      void loadServicesEager().then(() => {
        if (!current() || !graphData) return;
        updateEntityList(graphData);
        // Canvas badges consume the cache on their next ordinary render;
        // rebuilding overlays here would destroy an editor opened meanwhile.
      }).catch(() => {});
    }
    const tree = await entResp.json();
    if (!current()) return;
    let navigation = Promise.resolve();
    let emptyRender = Promise.resolve();
    const navigateHash = () => {
      const hash = window.location.hash.slice(1);
      if (typeof gdRouteSurfaceHash === 'function' && gdRouteSurfaceHash(decodeURIComponent(hash))) return Promise.resolve();
      if (selectionId && selectedFnId === selectionId && window.location.hash === selectionHash) {
        // Rename invalidates a name bookmark. Resolve the selected identity
        // against this fresh branch, without taking back newer navigation.
        return selectFnByName('fn:' + selectionId, false).then(() => {
          if (!current() || selectedFnId !== selectionId || window.location.hash !== selectionHash) return;
          const fn = lookups?.fnMap?.get(selectionId);
          if (fn) {
            const name = getQualifiedFnName(fn);
            window.history.replaceState({graphdenFn: {id: selectionId, name}}, '', '#' + name);
          }
        });
      }
      if (hash) return selectFnByName(decodeURIComponent(hash), false);
      // Reset cancelled any clearing render started by a selected-fn delete.
      // Replace it even without a hash; null selection needs no layout request.
      emptyRender = Promise.resolve(renderGraph(false));
      return emptyRender;
    };
    if (boot) {
      if (!await installGraphShell(tree, null, () => {}, authEpoch, typesEpoch)) return;
      boot.treeReady = true;
      repaintExplorer();
      syncProgressiveGraphFence();
      window.dispatchEvent(new Event('gd-explorer-ready'));
      navigation = navigateHash();
      // Observe early failures immediately while metadata is still in flight.
      navigation.catch(() => {});
    }
    const [typeResp, vkResp] = await (boot
      ? Promise.race([metadata, boot.metadata.then(() => [null, null])]) : metadata);
    if (!current()) return;
    let kindsReady = false;
    if (vkResp?.ok) {
      try {
        const parsed = await vkResp.json();
        if (!current()) return;
        VALUE_KINDS = parsed;
        kindsReady = true;
      } catch (err) {
        if (!current()) return;
        console.error(API.api_value_kinds + ' JSON parse failed', err);
        VALUE_KINDS = [];
      }
    }
    const onBadTypes = err => {
      console.error(API.api_types + ' JSON parse failed — type tooltips will be empty', err);
      richTypes = {};
    };
    if (boot) {
      const typesReady = await installGraphTypes(typeResp, onBadTypes, authEpoch, typesEpoch);
      if (!current()) return;
      if (!typesReady || !kindsReady) {
        boot.finish(false);
        throw new Error('Editor metadata unavailable; navigation remains available');
      }
      boot.ready = true;
      boot.finish(true);
      // The shell/subtree installed during navigation stay intact. Repaint
      // annotations; layout waits locally for types before sizing its nodes.
      updateEntityList(graphData);
      syncProgressiveGraphFence();
      // This fallback does not go through the tracked selection navigation.
      await emptyRender;
      if (typeof gdWaitForSelectionRender === 'function') await gdWaitForSelectionRender();
      else await navigation;
    } else {
      if (!await installGraphShell(tree, typeResp, onBadTypes, authEpoch, typesEpoch)) return;
      repaintExplorer();
      // A create response already identifies the destination. Resolving
      // the previous bookmark first would search and render the wrong card.
      if (selectCreatedId && window.location.hash === selectionHash) await selectJustCreatedFn(selectCreatedId);
      else await navigateHash();
    }
    if (!current()) return;
    if (typeof refreshQuotaBadge === 'function') refreshQuotaBadge();
  } catch (error) {
    if (boot) boot.finish(false);
    if (current()) throw error;
  } finally {
    endRefresh();
  }
}

// Re-fetch the graph state after a mutation (e.g. POST /api/secrets
// → new fn-def + binding appear in the graph). Callable from
// editor-secrets.js etc. so the ns-tree / graph pick up the new entries
// without a full page reload. Kept as a separate fn from `init()` so it
// doesn't also re-fire the auth / hash navigation work.
async function loadGraphData({keepExpandedTypePath} = {}) {
  const endRefresh = beginGraphRefresh();
  try {
  const authEpoch = _graphAuthEpoch;
  // Post-mutation refresh: re-fetch the namespace tree (counts can shift on
  // create/delete/rename) AND re-prime the current subtree.
  const prevRoot = _subtreeRootId;
  const keepExpanded = keepExpandedTypePath
    ? [...expandedTypePaths].filter(path => path === keepExpandedTypePath || path.startsWith(keepExpandedTypePath + '/'))
    : [];
  resetGraphCaches();
  const typesEpoch = _subtreeResetEpoch;
  let treeResp;
  let typesRequest;
  try {
    // Refresh the rich-type registry alongside the tree: a mutation can
    // change a fn's INFERRED type (literal narrowing, type-override,
    // structural edits), and `richTypes` feeds every type-chip. value-kinds
    // / services are NOT re-fetched (they only change on type-create /
    // service edits, which keep using `initGraph`).
    typesRequest = fetch(API.api_types).catch(() => null);
    treeResp = await fetch(API.api_graph_entities + '?scope=tree');
  } catch (err) {
    if (authEpoch !== _graphAuthEpoch) return;
    // Surface network drops in DevTools — caller (post-mutation
    // refresh) silently leaves stale state on the screen otherwise.
    console.error('loadGraphData fetch threw', err);
    return;
  }
  if (authEpoch !== _graphAuthEpoch) return;
  if (!treeResp.ok) {
    console.error('loadGraphData HTTP', treeResp.status, treeResp.statusText);
    return;
  }
  // The selected subtree needs the new shell but does not depend on
  // rich types. Keep edits locked until both reads finish for this generation.
  const installed = await installGraphShell(await treeResp.json(), null, () => {}, authEpoch, typesEpoch);
  if (!installed) {
    await typesRequest;
    return;
  }
  await Promise.all([
    typesRequest.then(resp => installGraphTypes(resp, () => {}, authEpoch, typesEpoch)),
    prevRoot && ensureSubtreeFor(prevRoot).catch(err => {
      console.error('loadGraphData subtree refresh failed', err);
    }),
  ]);
  if (authEpoch !== _graphAuthEpoch || typesEpoch !== _subtreeResetEpoch) return;
  if (keepExpanded.length > 0 && prevRoot === selectedFnId && prevRoot === _subtreeRootId) {
    for (const path of keepExpanded) expandedTypePaths.add(path);
  }
  repaintExplorer();

  // Exactly one render: `selectFnByName` → `selectFn` → `renderGraph`
  // when a hash is present, else `renderGraph` directly. An earlier
  // unconditional `renderGraph` here fired a second, redundant layout +
  // subtree re-fetch on every mutation.
  const hash = window.location.hash.slice(1);
  if (hash && hash.charAt(0) !== '@' && typeof selectFnByName === 'function') {
    await selectFnByName(decodeURIComponent(hash), false);
  } else if (typeof renderGraph === 'function') {
    // `@`-surface hash (management screen up) or no hash — just repaint.
    await renderGraph(true);
  }
  window.dispatchEvent(new Event('gd-graph-changed'));
  } finally {
    endRefresh();
  }
}

// ============================================================================
// HISTORY NAVIGATION
// ============================================================================

// `popstate` covers browser back/forward. `hashchange` covers direct
// URL-bar edits and `location.hash = '…'` assignments — popstate does
// NOT fire for those, so without hashchange a bookmark / shared link
// pasted into the address bar after the editor is loaded would do
// nothing.
function _onHashNav() {
  const hash = window.location.hash.slice(1);
  // Surface deep links (`#@settings` …) route to the shell; a fn-name (or
  // empty) hash also pulls the shell back to Build when a surface was up.
  if (typeof gdRouteSurfaceHash === 'function' && gdRouteSurfaceHash(decodeURIComponent(hash))) return;
  if (hash && graphData) selectFnByName(decodeURIComponent(hash), false);
}
window.addEventListener('popstate', _onHashNav);
window.addEventListener('hashchange', _onHashNav);

// ============================================================================
// DOM READY
// ============================================================================

// Apply width / theme / collapsed state ASAP — body exists once
// `editor-prefs.js` is loaded (it's in the bundled `<script>` at
// end of body).
if (typeof initPrefsEarly === 'function') initPrefsEarly();

document.addEventListener('DOMContentLoaded', async () => {
  // Landing demo entry (?demo=1) — may store a fresh bearer and reload;
  // in that case skip the rest of the boot (the reload re-runs it authed).
  if (typeof maybeStartLandingDemo === 'function' && (await maybeStartLandingDemo())) return;
  initAuthLock();
  initPrefsLate();
  if (typeof initBranchSelector === 'function') initBranchSelector();
  if (typeof initOrgSwitcher === 'function') initOrgSwitcher();
  // Management deep links do not need the graph. Route them before the
  // initial tree/type load so a slow rebuild cannot hold the surface closed.
  const bootHash = window.location.hash.slice(1);
  if (bootHash.startsWith('@') && typeof gdRouteSurfaceHash === 'function') {
    gdRouteSurfaceHash(decodeURIComponent(bootHash));
  }
  // Resolve the cookie identity before taking the graph's auth epoch. The
  // initial probe invalidates anonymous state but does not start another load.
  if (window.gdAccountsReady) await window.gdAccountsReady;
  // Top-level catch so a failed initial /api/graph/entities load (network
  // outage, 5xx, branch-router error) shows a user-visible error in the
  // header instead of leaving the editor silently broken with just an
  // uncaught-promise message in DevTools.
  initGraph({progressive: true}).then(() => {
    // Interactive tutorial (?tutorial=NN or a mid-lesson resume) — only
    // once the graph is loaded, since its step checks read graphData.
    if (typeof maybeStartTutorial === 'function') maybeStartTutorial();
  }).catch((err) => {
    console.error('initGraph failed', err);
    const banner = document.createElement('div');
    banner.className = 'editor-fatal-banner';
    banner.textContent =
      'Editor failed to load graph data. Check network / server logs, then reload.';
    document.body.appendChild(banner);
  });
});
