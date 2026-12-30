// Editor Execute — history panel.
//
// Persisted runs for the current fn (across all of its versions),
// fetched lazily when the user clicks the "History" toggle in the
// execute popover header. Server owns the panel hiccup
// (`/partials/execute-history?fn-id=…` returns the rows or empty
// state). This module owns: fetch glue, post-swap binding of the
// row expansion and Repeat. Only the current input form can supply
// the reader that validates and restores a saved execution.

// Build the per-row expand handler. The handler closes over the
// popover's `resultHost` so clicking a row paints the full result /
// error / runtime-effects in the same pane the inline submit uses.
//
// Body hiccup comes from `/partials/execute-result?id=…` — the
// server-rendered replacement for the JS `renderResultBody` /
// `renderTaintedPane` / `renderErrorPane` chain. The runtime-effects
// strip stays a separate fetch (already-migrated `/partials/execute-
// result-effects?runtime=…&declared=…`); we still need one tiny
// `/api/execute/:id` hit to pull `runtime-effects` + `declared-
// effects` for the strip URL params.
function makeRowExpander(resultHostEl) {
  return async (execId) => {
    resultHostEl.textContent = '';
    resultHostEl.appendChild(renderSubmitSpinner('Loading…'));
    try {
      const [bodyResp, jsonResp] = await Promise.all([
        authFetch('/partials/execute-result?id=' + encodeURIComponent(execId)),
        authFetch(API.api_execute_id(execId),
                  { method: 'GET' }),
      ]);
      resultHostEl.textContent = '';
      if (bodyResp.ok) {
        resultHostEl.innerHTML = await bodyResp.text();
      } else {
        resultHostEl.appendChild(renderErrorPane('Load error: HTTP '
                                                 + bodyResp.status));
      }
      if (jsonResp.ok) {
        const body = await jsonResp.json();
        appendRuntimeEffectsStrip(resultHostEl,
                                  body['runtime-effects'],
                                  body['declared-effects']);
        // Traced run (Debug P2) — offer the canvas path highlight.
        if (typeof appendPathViewAffordance === 'function') {
          appendPathViewAffordance(resultHostEl, body['path-trace'], body['fn-id']);
        }
      }
    } catch (e) {
      resultHostEl.appendChild(renderErrorPane('Load error: ' + e.message));
    }
  };
}


// The "Secret flows" chip's state, remembered for the tab's life
// (sessionStorage — survives a reload and a hash navigation, not a new
// tab): an auditor stepping through fns keeps the narrowed view instead
// of re-clicking the chip on every card. The accessor tolerates a
// blocked storage (private window, thumbnail capture).
const HISTORY_SECRETS_KEY = 'gd-history-secrets-only';
// The graph-anchor filter (`?graph-hash=`), remembered like the
// secrets chip; '' ≡ every run.
function historyGraphHash() {
  try { return window.__gdHistoryGraphHash || ''; } catch (_e) { return ''; }
}
function setHistoryGraphHash(h) {
  try { window.__gdHistoryGraphHash = h || ''; } catch (_e) { /* ignore */ }
}


function historySecretsOnly() {
  try { return sessionStorage.getItem(HISTORY_SECRETS_KEY) === '1'; } catch (_) { return false; }
}
function setHistorySecretsOnly(on) {
  try { sessionStorage.setItem(HISTORY_SECRETS_KEY, on ? '1' : '0'); } catch (_) {}
}


// Post-swap action wiring — both selectors point at markers the
// server fragment carries (`data-execution-id` on the row + the
// Repeat button; `.execute-history-repeat-btn` for the click target).
function bindHistoryActions(panel, fnEntity, resultHostEl, opts) {
  const onExpand = makeRowExpander(resultHostEl);
  panel.querySelectorAll('.execute-history-repeat-btn').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();   // don't bubble to row-click expand
      const id = btn.getAttribute('data-execution-id');
      if (opts?.repeat) await opts.repeat(id);
    });
  });
  // "path" button (Debug P2) — only present on rows whose execution
  // captured a :path-trace. One JSON fetch pulls the trace, then
  // `showExecutionPathView` (editor-path-view.js) highlights the
  // traversed fn cards on the canvas.
  panel.querySelectorAll('.execute-history-path-btn').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();   // don't bubble to row-click expand
      if (typeof showExecutionPathView !== 'function') return;
      try {
        const r = await authFetch(
          API.api_execute_id(btn.getAttribute('data-execution-id')),
          { method: 'GET' });
        if (!r.ok) return;
        const row = await r.json();
        showExecutionPathView(row['path-trace']);
      } catch (_) {}
    });
  });
  // "tree" button — the step-through call-tree panel of the same
  // trace (server-rendered /partials/execute-trace; lifecycle in
  // editor-trace-view.js). Same render condition as "path".
  panel.querySelectorAll('.execute-history-tree-btn').forEach((btn) => {
    btn.addEventListener('click', (e) => {
      e.stopPropagation();   // don't bubble to row-click expand
      if (typeof openTraceView === 'function') {
        openTraceView(btn.getAttribute('data-execution-id'));
      }
    });
  });
  panel.querySelectorAll('.execute-history-row[data-execution-id]').forEach((row) => {
    const saved = document.body?.dataset?.gdPersistedRun;
    if (saved && row.getAttribute('data-execution-id') === saved) row.setAttribute('data-latest-run', '');
    else row.removeAttribute('data-latest-run');
    row.addEventListener('click', (e) => {
      if (e.target.closest('button')) return;
      e.stopPropagation();
      onExpand(row.getAttribute('data-execution-id'));
    });
  });
  // ⌗ graph-anchor chips — a row's chip narrows the panel to runs of
  // that exact graph; the strip's active chip (empty hash) clears it.
  panel.querySelectorAll('.execute-history-hash[data-graph-hash]').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      const hash = btn.getAttribute('data-graph-hash') || '';
      setHistoryGraphHash(hash);
      const fresh = await buildHistoryPanel(fnEntity, resultHostEl, {...opts, graphHash: hash});
      if (!opts?.isCurrent || opts.isCurrent()) panel.replaceWith(fresh);
    });
  });
  // "Secret flows" chip — re-fetch the panel narrowed to (or widened
  // from) the audit-trail rows and swap it in place; a fresh fetch
  // re-binds everything above, so no htmx swap can strand a handler.
  panel.querySelectorAll('.execute-history-secrets-toggle').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      const secrets = btn.getAttribute('data-secrets') !== '1';
      setHistorySecretsOnly(secrets);
      const fresh = await buildHistoryPanel(fnEntity, resultHostEl, {...opts, secrets});
      if (!opts?.isCurrent || opts.isCurrent()) panel.replaceWith(fresh);
    });
  });
}


// Fetch the server-rendered panel hiccup, return a populated DOM
// element ready for the caller to append.
async function buildHistoryPanel(fnEntity, resultHostEl, opts) {
  const wrap = document.createElement('div');
  wrap.className = 'execute-history-host-wrap';
  const secrets = opts?.secrets ?? historySecretsOnly();
  const graphHash = opts?.graphHash ?? historyGraphHash();
  try {
    const r = await authFetch('/partials/execute-history?fn-id='
                              + encodeURIComponent(fnEntity.id)
                              + (secrets ? '&secrets=1' : '')
                              + (graphHash ? '&graph-hash=' + encodeURIComponent(graphHash) : ''), {signal: opts?.signal});
    if (opts?.isCurrent && !opts.isCurrent()) return wrap;
    if (!r.ok) {
      const err = document.createElement('div');
      err.className = 'execute-history-error';
      err.textContent = r.status === 401
        ? 'Sign in to view run history.'
        : ('HTTP ' + r.status);
      wrap.appendChild(err);
      return wrap;
    }
    const html = await r.text();
    if (opts?.isCurrent && !opts.isCurrent()) return wrap;
    wrap.innerHTML = html;
    if (!opts?.repeat) {
      for (const button of wrap.querySelectorAll('.execute-history-repeat-btn')) button.remove();
    }
    if (window.htmx?.process) window.htmx.process(wrap);
    bindHistoryActions(wrap, fnEntity, resultHostEl, opts);
    // A service fn's panel carries the «catch next request» block —
    // editor-debug.js polls it while a trap is armed.
    if (wrap.querySelector('.gd-run-trap') && typeof gdDebugTrapMounted === 'function') {
      gdDebugTrapMounted();
    }
  } catch (e) {
    if (opts?.isCurrent && !opts.isCurrent()) return wrap;
    const err = document.createElement('div');
    err.className = 'execute-history-error';
    err.textContent = 'Failed: ' + (e?.message || 'network error');
    wrap.appendChild(err);
  }
  return wrap;
}
