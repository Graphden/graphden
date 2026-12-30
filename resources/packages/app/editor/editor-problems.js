// Editor — problem caches for the Explorer's PROBLEM lenses (failed runs /
// type errors / lint), the per-namespace chips and the per-row / card
// count markers.
//
// The tree payload stays at its one-SQL budget (docs/PERF_BUDGETS.md), so
// the two problem kinds that need their own read are primed like the
// tests lens is: one JSON fetch each, cached here, re-primed per graph
// load and after a run.
//
//   GET /api/failures  →  [{fn-id, fn-name, namespace-id, count} …]
//                         the branch view's UNRESOLVED failures per fn
//                         (same predicate as the Inspector's Runs tab)
//   GET /api/lint      →  [{rule, message, fn-ids, fns:[{id,name,ns}]} …]
//                         the branch's graph-lint warnings (docs/GRAPH_LINT.md)
//
// Type errors need no fetch: `:type-error-count` rides on every fn row the
// tree scopes project, and the `:tree` counts payload carries the
// per-namespace sum (lookups.nsTypeErrors).
//
// Globals consumed: authFetch, isAuthenticated, lookups, graphData,
// repaintAfterPrime (editor-sidebar.js), syncKindFilterBar, gdDiagUpdateBadges.

let _failureCounts = null;   // Map fn-id → {count, name, nsId}
let _lintRows = null;        // the warnings array
let _lintCounts = null;      // Map fn-id → {count, nsId} — findings naming the fn
let _failedByNamespace = null;
let _lintByNamespace = null;

function getFailureCountForFnId(fnId) {
  return _failureCounts ? (_failureCounts.get(fnId)?.count || 0) : 0;
}

function getLintCountForFnId(fnId) {
  return _lintCounts ? (_lintCounts.get(fnId)?.count || 0) : 0;
}

// Per-namespace tallies for the namespace-row chips: failed RUNS in the
// namespace; fns with lint findings in the namespace. `null` is the root
// bucket.
function problemTotalsByNamespace(entries, weight) {
  const totals = new Map();
  for (const entry of entries.values()) {
    if (entry.nsId === undefined) continue;
    totals.set(entry.nsId, (totals.get(entry.nsId) || 0) + weight(entry));
  }
  return totals;
}

function nsFailureCount(nsId) {
  return _failedByNamespace?.get(nsId) || 0;
}

function nsLintCount(nsId) {
  return _lintByNamespace?.get(nsId) || 0;
}

function getLintRowsForFnId(fnId) {
  if (!_lintRows) return [];
  return _lintRows.filter((r) => (r['fn-ids'] || []).includes(fnId));
}

// Namespace ids holding at least one fn with a problem — the lens's
// "keep this unloaded namespace visible" signal (see nsHoldsLensKind).
function failedNsIds() {
  return new Set(_failedByNamespace?.keys());
}

function lintNsIds() {
  return new Set(_lintByNamespace?.keys());
}

// Chip totals. Failed runs count RUNS (what the panel lists); lint counts
// FINDINGS (one row per group); type errors count DIAGNOSTICS (the
// per-namespace sums the tree payload already carries).
function getFailureTotal() {
  if (!_failureCounts) return null;
  let n = 0;
  _failureCounts.forEach((v) => { n += v.count; });
  return n;
}

function getLintTotal() {
  return _lintRows ? _lintRows.length : null;
}

function getTypeErrorTotal() {
  const m = (typeof lookups !== 'undefined') ? lookups?.nsTypeErrors : null;
  if (!m) return null;
  let n = 0;
  m.forEach((v) => { n += v; });
  return n;
}

let failureRequest = 0;
function loadFailureCounts() {
  if (!(window.API && API.api_failures)) return Promise.resolve(null);
  const request = ++failureRequest;
  return authFetch(API.api_failures)
    .then((r) => (r.ok ? r.json() : []))
    .then((rows) => {
      if (request !== failureRequest) return null;
      _failureCounts = new Map((rows || []).map((row) => [row['fn-id'],
        { count: row.count || 0, name: row['fn-name'], nsId: row['namespace-id'] ?? null }]));
      _failedByNamespace = problemTotalsByNamespace(_failureCounts, entry => entry.count);
      return _failureCounts;
    })
    .catch(() => null);
}

let lintRead = null;
function loadLintRows() {
  if (!(window.API && API.api_lint)) return Promise.resolve(null);
  lintRead?.abort();
  const controller = new AbortController();
  lintRead = controller;
  return authFetch(API.api_lint, {signal: controller.signal})
    .then((r) => (r.ok ? r.json() : []))
    .then((rows) => {
      if (controller.signal.aborted) return null;
      _lintRows = rows || [];
      _lintCounts = new Map();
      const pathMap = (typeof lookups !== 'undefined' && lookups?.nsPathMap) ? lookups.nsPathMap : null;
      const idsByPath = new Map();
      for (const [id, path] of pathMap || []) {
        if (!idsByPath.has(path)) idsByPath.set(path, id);
      }
      _lintRows.forEach((row) => {
        (row.fns || []).forEach((f) => {
          // The JSON carries the dotted path; the tree keys namespaces by
          // id — resolve through the path map when it is loaded.
          const nsId = pathMap && f.ns ? idsByPath.get(f.ns) : null;
          const cur = _lintCounts.get(f.id) || { count: 0, nsId };
          cur.count += 1;
          _lintCounts.set(f.id, cur);
        });
      });
      _lintByNamespace = problemTotalsByNamespace(_lintCounts, () => 1);
      return _lintRows;
    })
    .catch(() => null)
    .finally(() => { if (lintRead === controller) lintRead = null; });
}

window.addEventListener?.('gd-auth-changed', () => {
  failureRequest++;
  lintRead?.abort();
  _failureCounts = _lintRows = _lintCounts = null;
  _failedByNamespace = _lintByNamespace = null;
  _problemsPrimedGraph = null;
});

// Running a function changes its failure history, not its definition.
function loadProblemCaches(scope) {
  const reads = scope === 'failures' ? loadFailureCounts() : Promise.all([loadFailureCounts(), loadLintRows()]);
  return reads.then(() => {
    if (typeof syncKindFilterBar === 'function') syncKindFilterBar();
    if (typeof window.gdDiagUpdateBadges === 'function') window.gdDiagUpdateBadges();
    return true;
  });
}

// Per-graph-load prime (same shape as primeTestStatusesOnce): the tree
// markers read the caches sync'ly, so re-prime whenever the graph reloads.
let _problemsPrimedGraph = null;
function primeProblemCachesOnce() {
  if (typeof isAuthenticated !== 'function' || !isAuthenticated()) return;
  if (typeof graphData === 'undefined' || _problemsPrimedGraph === graphData) return;
  // Mark primed only once the route-path cache can answer — the first
  // sidebar paint can run before `window.API` lands, and a prime marked
  // then would never retry (the tests prime guards the same way).
  if (!(window.API && API.api_failures && API.api_lint)) return;
  if (typeof authFetch !== 'function') return;
  _problemsPrimedGraph = graphData;
  loadProblemCaches().then(() => {
    if (typeof repaintAfterPrime === 'function') repaintAfterPrime();
  });
}

// "✕ Dismiss all" under the failed lens — dismiss every unresolved failure
// the branch view lists, next to the lens that shows them: POST /api/failures/ack-all, then
// re-prime (the counts drop to nothing).
function gdAckAllFailures(btn) {
  if (!(window.API && API.api_failures_ack_all)) return;
  if (btn) btn.disabled = true;
  authFetch(API.api_failures_ack_all, { method: 'POST' })
    .catch(() => null)
    .then(() => refreshProblemCaches('failures'))
    .then(() => { if (btn) btn.disabled = false; });
}
window.gdAckAllFailures = gdAckAllFailures;

// A run just finished (or the drawer re-fetched): failures may have
// changed without a graph write.
function refreshProblemCaches(scope) {
  if (typeof isAuthenticated !== 'function' || !isAuthenticated()) return Promise.resolve(null);
  return loadProblemCaches(scope).then(() => {
    if (typeof repaintAfterPrime === 'function') repaintAfterPrime();
  });
}
window.refreshProblemCaches = refreshProblemCaches;

// An action inside the Inspector (Not an issue / Restore in the Lint
// section, ✕ on a Runs-tab failure) or the drawer changes the facts the
// lenses count — re-prime after the swap settles.
if (typeof document !== 'undefined') {
  document.addEventListener('htmx:afterSettle', (ev) => {
    const t = ev.target;
    if (!t || typeof t.closest !== 'function') return;
    if (t.closest('.execute-history-failures, .error-log-body')) {
      refreshProblemCaches('failures');
    } else if (t.closest('.gd-insp-lint, .lint-body')) {
      refreshProblemCaches();
    }
  });
}
