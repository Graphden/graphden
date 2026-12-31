// Editor Execute — orchestrator.
//
// ▶ Run (fn-card root row / Explorer row ⋯) → the RUN PANE: the run
// form + result + this fn's history, mounted in the right inspector's
// Runs tab. It used to be a floating anchored popover; that shape
// fought the canvas it reports on — it parked over the very nodes a
// traced run highlights, could not be moved, and the first canvas pan
// dismissed it (lesson-29 finding). The inspector is a
// fixed column, so the canvas stays fully visible and pannable while
// a run session is open — finishing the 2026-08 shell redesign that
// already retired the Run surface in favour of "▶ action + inspector".
//
//   1. Mounts the checked input tree for the selected function.
//   2. Shows declared-effects chips when the fn isn't pure.
//   3. On Run: POSTs `/api/execute`, then either renders the inline
//      result OR (when the request flipped to async) starts a
//      polling loop with exponential backoff against
//      `/api/execute/:id` and offers Cancel.
//
// Splits:
//   * Pure rendering primitives → editor-execute-result.js
//   * History panel (fetch + render rows + Repeat)
//     → editor-execute-history.js — mounted BELOW the form in the
//     same tab (one list, with working Repeat / path / tree / expand
//     bindings; the tab's former htmx-only mount rendered those
//     buttons dead).
//
// Auth: ▶ is gated to authenticated users at the fn-card layer
// (matches the rest of the write-actions). The POST itself goes
// through `authFetch` so a stale session also surfaces a 401.

// graph-first-exception: the pane SHELL is server-rendered
// (/partials/execute-popover) and mounted here; this file owns the
// client-side input controls and the run, poll and cancel state.

let pollState = null;     // { execId, attempt, timer, cancelBtn }

// Ends the poll AND retires its Cancel: once the run is terminal (or the
// pane is gone) there is nothing to cancel, and a Cancel left on screen with
// a stale exec id would POST a cancel for a run that already ended.
function stopPolling() {
  if (pollState?.timer) {
    clearTimeout(pollState.timer);
  }
  const btn = pollState?.cancelBtn;
  if (btn) {
    btn.style.display = 'none';
    delete btn.dataset.execId;
  }
  pollState = null;
}


// === Polling ===============================================================
//
// Exponential backoff: 500ms → 1s → 2s → 5s → 30s (then 30s forever).
// `attempt` indexes into this schedule. Stops when the row status
// flips OFF :pending (resolved/failed/cancelled) or when the popover
// is dismissed (`stopPolling` clears the timer).

const POLL_DELAYS_MS = [500, 1000, 2000, 5000, 30000];


function nextPollDelay(attempt) {
  return POLL_DELAYS_MS[Math.min(attempt, POLL_DELAYS_MS.length - 1)];
}


function markSuccessfulRun(host, fnId) {
  host.gdExecutionFnId = fnId;
  // Copy only the text already rendered in this result. Never read a
  // response payload, execution history, or another pane's current value.
  const scalar = host.querySelector?.('.execute-result-scalar');
  if (!scalar?.textContent) return;
  const button = document.createElement('button');
  button.type = 'button';
  button.className = 'execute-copy-result';
  button.textContent = 'Copy result';
  button.addEventListener('click', async () => {
    if (!host.contains(scalar)) return;
    try {
      await navigator.clipboard.writeText(scalar.textContent);
      button.textContent = 'Copied';
    } catch (_) {
      if (!host.contains(scalar)) return;
      window.getSelection()?.selectAllChildren(scalar);
      button.textContent = 'Use the Copy command';
    }
    setTimeout(() => { button.textContent = 'Copy result'; }, 1600);
  });
  scalar.after(button);
}


async function pollOnce(execId, resultHostEl) {
  // The popover may have been dismissed (stopPolling nulls pollState), OR
  // a newer Run replaced pollState with a different execId, while an await
  // below was in flight. Every write into resultHostEl and every
  // stopPolling() is guarded by this — a stale poll would otherwise paint
  // over the newer run's pane, or kill its poll (and hide its Cancel).
  const current = () => pollState?.execId === execId && resultHostEl.isConnected !== false;
  try {
    const r = await authFetch(API.api_execute_id(execId),
                              { method: 'GET' });
    if (!current()) return;
    if (!r.ok) {
      resultHostEl.textContent = '';
      const msg = authFetchErrorMessage(r, {
        authExpired: 'Sign-in expired during polling. Re-authenticate from the top bar; the run continues in the background and can be reopened from the Runs tab.',
        fallback: (resp) => 'Polling failed: HTTP ' + resp.status,
      });
      resultHostEl.appendChild(renderErrorPane(msg));
      stopPolling();
      return;
    }
    const row = await r.json();
    if (!current()) return;
    const status = String(row.status || '').replace(/^:/, '');
    if (status === 'succeeded' || status === 'failed' || status === 'cancelled') {
      // Body hiccup comes from `/partials/execute-result?id=…` — the
      // server walks the row's status / taint / result / error and
      // emits the matching pane (scalar / list / record / tainted /
      // error). The /api/execute JSON we just got still feeds the
      // runtime-effects strip URL params (declared+runtime arrays).
      try {
        const bodyResp = await authFetch('/partials/execute-result?id='
                                         + encodeURIComponent(execId));
        const html = bodyResp.ok ? await bodyResp.text() : null;
        if (!current()) return;
        resultHostEl.textContent = '';
        if (bodyResp.ok) {
          resultHostEl.innerHTML = html;
          if (status === 'succeeded') markSuccessfulRun(resultHostEl, row['fn-id']);
        } else {
          resultHostEl.appendChild(renderErrorPane('Load error: HTTP '
                                                   + bodyResp.status));
        }
      } catch (e) {
        if (!current()) return;
        resultHostEl.textContent = '';
        resultHostEl.appendChild(renderErrorPane('Load error: ' + e.message));
      }
      appendRuntimeEffectsStrip(resultHostEl,
                                row['runtime-effects'],
                                row['declared-effects']);
      if (typeof appendPathViewAffordance === 'function') {
        appendPathViewAffordance(resultHostEl, row['path-trace'], row['fn-id']);
      }
      // A pending run changes failure counts only after it settles.
      if (typeof window.refreshProblemCaches === 'function') window.refreshProblemCaches('failures');
      stopPolling();
      return;
    }
    // Still pending — schedule the next poll.
    pollState.attempt += 1;
    pollState.timer = setTimeout(
      () => pollOnce(execId, resultHostEl),
      nextPollDelay(pollState.attempt));
  } catch (e) {
    if (!current()) return;
    resultHostEl.textContent = '';
    resultHostEl.appendChild(renderErrorPane('Polling error: ' + e.message));
    stopPolling();
  }
}


// Arms Cancel for THIS run only after retiring the previous poll: the
// stopPolling() below hides the (shared) Cancel button and drops its exec
// id, so arming it before would leave a second pending run uncancellable.
function startPolling(execId, resultHostEl, cancelBtn) {
  stopPolling();
  if (cancelBtn) {
    cancelBtn.style.display = '';
    cancelBtn.dataset.execId = execId;
  }
  pollState = { execId, attempt: 0, timer: null, cancelBtn: cancelBtn || null };
  pollState.timer = setTimeout(
    () => pollOnce(execId, resultHostEl),
    nextPollDelay(0));
}


// === Submit ================================================================

// Debug P3 — estimated cost line for the capture-values confirm dialog
// (PHILOSOPHY § Debugging constraint 3). Counts the fn's forward
// ref-closure over whatever graphData currently holds (the selected
// fn's subtree is loaded with it; the sidebar is lazy, so this is a
// lower bound on fns — the wording stays "up to ~N KB" per the 4 KB
// per-entry cap, honest in both directions).
function estimateTraceClosureSize(fnId) {
  const seen = new Set();
  const stack = [fnId];
  while (stack.length > 0) {
    const id = stack.pop();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    const fn = lookups?.fnMap?.get(id);
    (fn?.['parent-ids'] || []).forEach((p) => { stack.push(p); });
    (lookups?.bindingsByFn?.get(id) || []).forEach((b) => {
      if (b['ref-fn-id']) stack.push(b['ref-fn-id']);
      (lookups?.itemsByBinding?.get(b.id) || []).forEach((it) => {
        if (it['ref-fn-id']) stack.push(it['ref-fn-id']);
      });
    });
  }
  return seen.size;
}


function confirmCaptureValues(fnEntity) {
  const n = Math.max(1, estimateTraceClosureSize(fnEntity.id));
  return window.confirm(
    'Capture intermediate values for this run?\n\n'
    + 'Every traversed fn\'s return value will be recorded, up to 4 KB '
    + 'each. Estimated cost: up to ~' + (n * 4) + ' KB (~' + n
    + ' fn' + (n === 1 ? '' : 's') + ' in this fn\'s reach).\n\n'
    + 'Values that touch :secret-typed data are never captured.');
}


// Cloud interactive preview: the apps-domain URL needs a freshly-minted
// capsule (short-TTL, fn+branch-scoped), so the pane renders a BUTTON and
// we mint on click. Self-host renders a plain <a> instead — this handler
// only ever sees the button variant. Delegated: result panes arrive via
// innerHTML swaps.
document.addEventListener('click', async (e) => {
  const btn = e.target.closest('button.execute-result-open-preview[data-preview-fn-id]');
  if (!btn) return;
  e.preventDefault();
  btn.disabled = true;
  try {
    const r = await authFetch('/api/preview-token', { // api-url-drift-allow: route-collection (tenancy addon)
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ 'fn-id': btn.dataset.previewFnId }),
    });
    const body = await r.json().catch(() => null);
    if (r.ok && body?.url) {
      window.open(body.url, '_blank', 'noopener');
    } else {
      window.alert(body?.error
        || 'Interactive preview is unavailable (HTTP ' + r.status + ').');
    }
  } catch (err) {
    window.alert('Interactive preview failed: ' + err.message);
  } finally {
    btn.disabled = false;
  }
});


async function submitExecution(fnEntity, args, persist, trace, captureValues,
                               resultHostEl, cancelBtn) {
  // This run supersedes whatever the pane was still polling: left alive, an
  // earlier pending run's poll would land its result over this one's.
  stopPolling();
  const fnId = fnEntity.id;
  const generation = {};
  resultHostEl.gdExecutionGeneration = generation;
  delete resultHostEl.gdExecutionFnId;
  const current = () => resultHostEl.gdExecutionGeneration === generation
    && resultHostEl.isConnected !== false;
  resultHostEl.textContent = '';
  resultHostEl.appendChild(renderSubmitSpinner('Submitting…'));
  // The marker below describes THIS run: a lesson-11 persisted run
  // earlier in the same page-load must not vouch for an unticked one
  // now (lesson 19 gates its "Break it on purpose" step on it).
  delete document.body.dataset.gdPersistedRun;
  try {
    const ticket = typeof gdTourBeginQueueRun === 'function' ? gdTourBeginQueueRun(fnId, persist) : null;
    const r = await authFetch(API.api_execute, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ 'fn-id': fnId,
                              'args': args,
                              'persist?': persist,
                              'trace?': trace,
                              'capture-values?': captureValues }),
    });
    const body = await r.json().catch(() => null);
    if (ticket) gdTourQueueRunResult(ticket, r, body);
    if (!current()) return;
    resultHostEl.textContent = '';
    if (!r.ok) {
      const msg = authFetchErrorMessage(r, {
        authExpired: 'Sign-in expired. Re-authenticate from the top bar, then try Run again.',
        fallback: body?.error,
      });
      resultHostEl.appendChild(renderErrorPane(msg, body?.['error-data']));
      return;
    }
    const status = String(body?.status || '').replace(/^:/, '');
    const execId = body?.['execution-id'];
    // Mark "a persisted run happened this page-load" on <body> — the
    // interactive tour's lesson-11 step used to auto-pass off the mere
    // presence of the History toggle; this gives its `dom` check a real
    // signal to wait for.
    if (persist && status !== 'rejected') {
      document.body.dataset.gdPersistedRun = String(execId || 'yes');
      // A persisted run can add (failed) or resolve (a later success)
      // an unresolved failure — the failed lens's counts re-read.
      if (status !== 'pending' && typeof window.refreshProblemCaches === 'function') {
        window.refreshProblemCaches('failures');
      }
    }
    if (status === 'rejected') {
      resultHostEl.appendChild(renderErrorPane(body.error, body['error-data']));
    } else if (status === 'pending') {
      resultHostEl.appendChild(renderPendingPane(execId));
      startPolling(execId, resultHostEl, cancelBtn);
    } else {
      // Terminal status (succeeded / failed / tainted / cancelled) —
      // route the body through one of the two server partials so the
      // editor's render stays exclusively server-side. Persisted runs
      // (effectful + opt-in `persist?=true`) read off the stored row
      // via `?id=…`; non-persisted inline runs POST the response back
      // so the same `:render-execute-result-hiccup` walker emits the
      // same hiccup. Result preview, truncation note, list/record/
      // scalar dispatch, tainted pane all live source-side in
      // `crud.fn-execution/render-execute-result-hiccup`.
      try {
        const bodyResp = execId
          ? await authFetch('/partials/execute-result?id='
                            + encodeURIComponent(execId))
          : await authFetch('/partials/execute-result-inline', {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              // fn-id drives the typed-repr / component-preview
              // dispatch server-side; the inline /api/execute
              // response doesn't carry it.
              body: JSON.stringify({ ...body, 'fn-id': fnId }),
            });
        const html = bodyResp.ok ? await bodyResp.text() : null;
        if (!current()) return;
        if (bodyResp.ok) {
          resultHostEl.innerHTML = html;
          // Inline responses are correlated with the immutable submitted UUID;
          // they contain no fn-id. A selection change cannot relabel this run.
          if (status === 'succeeded') markSuccessfulRun(resultHostEl, fnId);
        } else {
          resultHostEl.appendChild(renderErrorPane('Load error: HTTP '
                                                   + bodyResp.status));
        }
      } catch (e) {
        if (!current()) return;
        resultHostEl.appendChild(renderErrorPane('Load error: ' + e.message));
      }
    }
    appendRuntimeEffectsStrip(resultHostEl,
                              body?.['runtime-effects'],
                              body?.['declared-effects']);
    // Traced run (Debug P2) — the inline response carries the captured
    // :path-trace; offer the canvas highlight right from the result pane.
    if (typeof appendPathViewAffordance === 'function') {
      appendPathViewAffordance(resultHostEl, body?.['path-trace'], fnEntity.id);
    }
  } catch (e) {
    if (!current()) return;
    resultHostEl.textContent = '';
    resultHostEl.appendChild(renderErrorPane('Network error: ' + e.message));
  }
}


async function submitCancel(execId, resultHostEl) {
  try {
    await authFetch(API.api_execute_id_cancel(execId),
                    { method: 'POST' });
    // The polling loop will observe the status flip on its next tick.
  } catch (e) {
    resultHostEl.appendChild(renderErrorPane('Cancel error: ' + e.message));
  }
}


// === Main entry points =====================================================

// ▶ Run — select the fn (the inspector is the SELECTION's detail
// surface; a run pane for an unselected fn would show one fn's form
// under another fn's head) and land its inspector on the Runs tab,
// where `gdMountRunPane` (called from the tab renderer) mounts the
// form. `anchorEl` is accepted for call-site compatibility; nothing
// anchors to it anymore.
function showExecutePopover(fnEntity, _anchorEl) {
  if (!fnEntity) return;
  if (typeof window.gdInspectorShowRuns !== 'function') return;
  if (typeof selectedFnId !== 'undefined' && selectedFnId !== fnEntity.id
      && typeof selectFn === 'function') {
    // selectFn re-renders the inspector; the tab preset below makes
    // that render land on Runs directly.
    window.gdInspectorShowRuns(fnEntity.id, { preselectOnly: true });
    selectFn(fnEntity.id);
    return;
  }
  window.gdInspectorShowRuns(fnEntity.id);
}


// Mount the run pane (form + result host + history) into the Runs
// tab's hosts. Called by the inspector's tab renderer — every mount
// is a fresh build, so per-mount state resets here.
async function gdMountRunPane(fnId, {autofocus = true, isCurrent = () => true, canFocus = () => true, captureRead} = {}) {
  const host = document.getElementById('gd-insp-run-host');
  const runsHost = document.getElementById('gd-insp-runs');
  if (!host) return;
  const fnEntity = (typeof lookups !== 'undefined')
    ? lookups?.fnMap?.get(fnId) : null;
  if (!fnEntity) return;
  if (typeof isAuthenticated === 'function' && !isAuthenticated()) {
    // The runs list already shows its own sign-in note; an
    // unauthenticated form would only 401 on Run.
    return;
  }
  stopPolling();
  const el = document.createElement('div');
  // Keeps the .execute-popover styling family (and the e2e suite's
  // `.execute-popover.visible` waits); `gd-insp-run` switches the
  // geometry from floating-fixed to in-panel static. `visible` is
  // added only once the shell + arg forms are mounted — the class
  // pair means "form ready", same contract the floating popover had.
  el.className = 'execute-popover gd-insp-run';
  el.setAttribute('role', 'form');
  el.setAttribute('aria-label', 'Run function');
  // Keyboard: Enter in a text/number input triggers Run when enabled.
  // Other controls keep their native keyboard activation. The pane is rebuilt per
  // mount, so binding here cannot stack stale listeners.
  el.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' || e.isComposing) return;
    if (e.target?.tagName === 'TEXTAREA') {
      if (e.shiftKey || e.target.getAttribute('data-run-text') === null) return;
    } else {
      if (e.target?.tagName !== 'INPUT') return;
      const type = e.target.type || e.target.getAttribute('type') || 'text';
      if (!['text', 'number', 'password', 'email', 'search', 'tel', 'url'].includes(type)) return;
    }
    const runBtn = el.querySelector('.execute-run-btn');
    if (!runBtn || runBtn.disabled) return;
    e.preventDefault();
    runBtn.click();
  });
  // The outgoing pane's CodeMirror views (code-typed args) are destroyed by
  // the inspector before it replaces the tab body (editor-inspector.js
  // renderInspTab) — by the time this runs, `host` is a fresh, empty node.
  host.textContent = '';
  host.appendChild(el);

  // The server supplies the shell, effect warnings and run options.
  let html;
  try {
    // Selection can render the inspector before the matching subtree
    // arrives. Share that read with the canvas and classify only its root.
    const [r, installed] = await Promise.all([
      authFetch('/partials/execute-popover?fn-id=' + encodeURIComponent(fnEntity.id)),
      window.ensureSubtreeFor?.(fnId),
    ]);
    if (!el.isConnected || !isCurrent()) return;
    if (installed === false) {
      el.textContent = 'Could not load the current inputs. Reopen Run to try again.';
      el.classList.add('visible');
      return;
    }
    if (!r.ok) {
      el.textContent = 'Could not load the run form (HTTP ' + r.status + ').';
      el.classList.add('visible');
      return;
    }
    html = await r.text();
  } catch (e) {
    if (!el.isConnected || !isCurrent()) return;
    el.textContent = 'Could not load the run form: ' + e.message;
    el.classList.add('visible');
    return;
  }
  // A newer mount (another fn selected, the tab re-rendered) replaced
  // this pane while the shell was in flight — wire nothing.
  if (!el.isConnected || !isCurrent()) return;
  el.innerHTML = html;

  // --- post-swap wiring ---
  const head = el.querySelector('.execute-popover-header');
  const confirmCb = el.querySelector('.execute-confirm-checkbox');
  const persistCb = el.querySelector('.execute-persist-checkbox');
  const traceCb = el.querySelector('.execute-trace-checkbox');
  const captureCb = el.querySelector('.execute-capture-values-checkbox');
  const runBtn = el.querySelector('.execute-run-btn');
  const cancelBtn = el.querySelector('.execute-cancel-btn');
  const resultHost = el.querySelector('.execute-result-host');

  // Branch indicator — which branch chip the user is on is CLIENT
  // state (URL ?branch= + localStorage), so the pill is inserted here
  // rather than baked into the partial. Inverted-pill style mirrors
  // the top-bar chip's "on a feature branch" affordance.
  if (head && typeof isOnDefaultBranch === 'function' && !isOnDefaultBranch()) {
    const branchPill = document.createElement('span');
    branchPill.className = 'execute-popover-branch';
    const branchName = typeof getCurrentBranchName === 'function'
      ? getCurrentBranchName() : '?';
    branchPill.textContent = 'on ' + branchName;
    branchPill.title = 'Run resolves to this fn as seen on branch "'
                       + branchName + '"; switch branches to run a different version';
    const titleEl = head.querySelector('.execute-popover-title');
    if (titleEl?.nextSibling) head.insertBefore(branchPill, titleEl.nextSibling);
    else head.appendChild(branchPill);
  }

  const descriptor = window.gdStructuredInputFor?.(fnId);
  if (!el.isConnected || !isCurrent()) return;
  const structuredForm = mountStructuredRunInputs(el.querySelector('.execute-popover-body'), descriptor, fnId);

  // Run is enabled iff no submit is in flight AND (when the fn declares
  // effects) the confirm box is ticked. One place decides, so the confirm
  // toggle cannot re-enable Run mid-submit.
  let submitting = false;
  const structuredCurrent = () => window.gdStructuredInputFor?.(fnId) === descriptor;
  const repeat = structuredForm ? makeStructuredRepeat(fnId, descriptor, structuredForm,
    () => el.isConnected && isCurrent() && structuredCurrent()) : null;
  const syncRunEnabled = () => {
    if (!runBtn) return;
    const unconfirmed = !!confirmCb && !confirmCb.checked;
    runBtn.disabled = submitting || unconfirmed || !structuredForm || !structuredCurrent();
    if (confirmCb) runBtn.title = unconfirmed ? 'Confirm side-effects acknowledgement first' : 'Run';
  };

  // Effect-confirm gate — the partial emits Run disabled when the fn
  // declares effects; live-toggle as the user checks/unchecks.
  if (confirmCb && runBtn) {
    confirmCb.addEventListener('change', syncRunEnabled);
  }
  syncRunEnabled();

  // Capture-values second-step control (Debug P3, PHILOSOPHY
  // § Debugging constraint 3): the server emits the checkbox disabled;
  // it only unlocks while "Trace path" is checked, and checking it
  // requires the explicit confirm dialog (with an estimated cost line)
  // before it sticks — declining reverts the checkbox.
  if (traceCb && captureCb) {
    traceCb.addEventListener('change', () => {
      if (traceCb.checked) {
        captureCb.disabled = false;
      } else {
        captureCb.checked = false;
        captureCb.disabled = true;
      }
    });
    captureCb.addEventListener('change', () => {
      if (captureCb.checked && !confirmCaptureValues(fnEntity)) {
        captureCb.checked = false;
      }
    });
  }

  // History — always mounted below the form in the same tab (the
  // Runs tab IS the history surface; the former in-form toggle is
  // gone). buildHistoryPanel binds Repeat / path / tree / row-expand
  // against this pane's resultHost.
  let historyGeneration = 0;
  async function mountHistory(filters = {}) {
    if (!runsHost || !isCurrent()) return;
    const generation = ++historyGeneration;
    const read = captureRead?.(runsHost, () => mountHistory(filters));
    if (read && !read.start) return;
    runsHost.textContent = '';
    runsHost.appendChild(renderSubmitSpinner('Loading runs…'));
    const panel = await buildHistoryPanel(fnEntity, resultHost, {
      ...filters,
      signal: read?.signal,
      repeat,
      // Filter changes start a new read after the previous one finished.
      refresh: next => {
        if (isCurrent() && generation === historyGeneration) return mountHistory(next);
      },
      isCurrent: () => isCurrent() && generation === historyGeneration && (!read || read.current()),
    });
    // A slow fetch may resolve after the tab re-rendered — only land
    // in the CURRENT runs host.
    const current = isCurrent() && generation === historyGeneration && (!read || read.current());
    read?.finish();
    if (!current || document.getElementById('gd-insp-runs') !== runsHost) return;
    runsHost.textContent = '';
    runsHost.appendChild(panel);
  }
  mountHistory();
  // A captured request landed (editor-debug.js): re-mount so its row is
  // on the tab.
  runsHost?.addEventListener('gd-refresh-runs', () => { mountHistory(); });

  runBtn.addEventListener('click', async (e) => {
    e.stopPropagation();
    // `submitting` too: a second click can land before the disabled
    // state is painted, and an effectful fn must not run twice.
    if (runBtn.disabled || submitting || !isCurrent()) return;
    if (!structuredCurrent()) {
      resultHost.replaceChildren(renderErrorPane('Inputs changed. Reopen Run to use the current inputs.'));
      syncRunEnabled();
      return;
    }
    const args = structuredForm?.read();
    if (!args) return;
    submitting = true;
    syncRunEnabled();
    try {
      await submitExecution(fnEntity, args, persistCb.checked,
                            !!traceCb?.checked, !!captureCb?.checked,
                            resultHost, cancelBtn);
    } finally {
      submitting = false;
      syncRunEnabled();
    }
    // Run completed — the new row (if persisted) belongs in the runs
    // list below; refresh it in place.
    mountHistory();
  });

  cancelBtn.addEventListener('click', async (e) => {
    e.stopPropagation();
    const id = cancelBtn.dataset.execId;
    if (id) await submitCancel(id, resultHost);
  });

  el.classList.add('visible');
  // Wait for deferred form widgets. Structured forms can start with an
  // optional group's presence checkbox, a type selector or a reference picker.
  requestAnimationFrame(() => {
    if (!autofocus || !isCurrent() || !canFocus() || !el.isConnected) return;
    const first = focusableWithin(el.querySelector('.execute-popover-body'))[0] || confirmCb || runBtn;
    if (!first) return;
    // A code field is CodeMirror-enhanced (editor-code.js) — the
    // textarea is hidden, focus its view instead.
    if (first.dataset?.cmEnhanced && window.gdCode) {
      try { window.gdCode.viewOf(first)?.focus(); } catch (_) {}
    } else {
      try { first.focus(); } catch (_) {}
    }
  });
}


window.showExecutePopover = showExecutePopover;
window.gdMountRunPane = gdMountRunPane;
