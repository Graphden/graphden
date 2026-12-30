// Editor fn-version history — popover showing every :fn-version row
// for one fn, joined with the branch name it was authored on. Anchored
// below the ⌛ History action in the fn-card row-actions popover (see
// editor-overlay-fn.js).
//
// Server owns the HTML projection (`/partials/fn-versions` returns
// hiccup composed in `app/editor/fns.edn`). Each row carries `hx-*`
// attributes that lazy-fetch the executions sub-list on click via
// `/partials/fn-version-executions` — no JS expansion code needed.
//
// This module owns: mount-point lifecycle, fetch (auth-aware), HTMX
// process-after-swap, anchoring, dismissal, plus the post-swap
// binding for switch + restore actions (those need page navigation /
// confirm() — wiring them through HTMX is a separate POC).

let _fnVersionsPopover = null;
let _fnVersionsAnchor = null;
let _fnVersionsFnId = null;
let _fnVersionsFnEntity = null;
let _fnVersionsEpoch = 0;

function ensureFnVersionsPopover() {
  if (_fnVersionsPopover) return _fnVersionsPopover;
  const el = document.createElement('div');
  el.id = 'fn-versions-popover';
  el.className = 'fn-versions-popover hidden';
  el.setAttribute('role', 'dialog');
  el.setAttribute('aria-label', 'Version history');
  document.body.appendChild(el);
  _fnVersionsPopover = el;
  if (typeof installPopoverDismiss === 'function') {
    installPopoverDismiss({
      getEl: () => _fnVersionsPopover,
      getAnchor: () => _fnVersionsAnchor,
      isVisible: () => _fnVersionsPopover
        && !_fnVersionsPopover.classList.contains('hidden'),
      onDismiss: closeFnVersionsPopover,
      trapFocus: true,
      getReturnFocus: () => _fnVersionsAnchor,
    });
  }
  return el;
}

function closeFnVersionsPopover() {
  _fnVersionsEpoch += 1;
  if (_fnVersionsPopover) {
    _fnVersionsPopover.classList.add('hidden');
    _fnVersionsAnchor = null;
    _fnVersionsFnId = null;
    _fnVersionsFnEntity = null;
  }
}

// The ONE way to write the popover body — every state (loading, error,
// the rendered history) goes through it.
//
// Two things it owns. `process` runs htmx over the fresh `hx-*` attributes
// in swapped content: htmx only auto-binds at page load, so subsequent
// innerHTML writes stay inert until we tell it about them. And the close ×
// is re-attached afterwards, because innerHTML replaces the whole subtree —
// the button is a child of the popover, so every body write drops it.
function mountFnVersionsContent(el, html, fnEntity) {
  el.innerHTML = html;
  if (window.htmx && typeof window.htmx.process === 'function') window.htmx.process(el);
  bindFnVersionsActions(el, fnEntity);
}

function setFnVersionsBody(el, html, process, fnEntity) {
  if (process) mountFnVersionsContent(el, html, fnEntity);
  else el.innerHTML = html;
  if (typeof ensurePopoverClose === 'function') {
    ensurePopoverClose(el, closeFnVersionsPopover, 'Close version history');
  }
}

async function showFnVersionsPopover(fnEntity, anchorEl) {
  if (!fnEntity?.id) return;
  const epoch = ++_fnVersionsEpoch;
  const popover = ensureFnVersionsPopover();
  _fnVersionsAnchor = anchorEl;
  _fnVersionsFnId = fnEntity.id;
  _fnVersionsFnEntity = fnEntity;

  setFnVersionsBody(popover, '<div class="fn-versions-loading">Loading history…</div>');
  popover.classList.remove('hidden');
  if (typeof anchorBelowClamped === 'function') {
    anchorBelowClamped(popover, anchorEl, { fallbackW: 320, fallbackH: 180 });
  }

  const currentBranch = (typeof getCurrentBranchName === 'function')
    ? getCurrentBranchName() : 'main';
  const title = fnEntity.name || '(anonymous)';
  const url = '/partials/fn-versions?fn-id=' + encodeURIComponent(fnEntity.id)
    + '&current-branch=' + encodeURIComponent(currentBranch)
    + '&title=' + encodeURIComponent(title);

  try {
    const resp = await window.authFetch(url);
    if (epoch !== _fnVersionsEpoch) return;
    if (resp.status === 401) {
      setFnVersionsBody(popover, '<div class="fn-versions-error">'
        + 'Sign in to view version history.</div>');
      return;
    }
    if (!resp.ok) {
      setFnVersionsBody(popover, '<div class="fn-versions-error">HTTP '
        + resp.status + '</div>');
      return;
    }
    const html = await resp.text();
    // Supersession check BEFORE the swap: opening another fn's history
    // while this fetch was in flight must NOT clobber the newer popover
    // content. (Previously the guard ran AFTER the swap, so a slow
    // response overwrote the fast one with wrong rows + dead buttons.)
    if (epoch !== _fnVersionsEpoch) return;
    setFnVersionsBody(popover, html, true, fnEntity);
  } catch (err) {
    if (epoch !== _fnVersionsEpoch) return;
    setFnVersionsBody(popover, '<div class="fn-versions-error">'
      + 'Failed: ' + (err?.message || 'network error') + '</div>');
    return;
  }

  if (typeof anchorBelowClamped === 'function') {
    anchorBelowClamped(popover, anchorEl, { fallbackW: 320, fallbackH: 180 });
  }
}

// Post-swap action wiring. Only switch + restore stay here — both
// need behavior HTMX doesn't replicate cleanly (page navigation,
// confirm() dialog). Row-expand-into-executions is HTMX-driven via
// the row's `hx-get` attributes; nothing to bind for it.
function bindFnVersionsActions(popover, fnEntity) {
  popover.querySelectorAll('[data-switch-to-branch]').forEach((btn) => {
    btn.addEventListener('click', (e) => {
      e.stopPropagation();   // don't trigger row-top hx-get
      const target = btn.getAttribute('data-switch-to-branch');
      if (target && typeof switchToBranch === 'function') switchToBranch(target);
    });
  });

  popover.querySelectorAll('.fn-versions-restore').forEach((btn) => {
    if (btn.disabled) return;
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();   // don't trigger row-top hx-get
      await restoreFnVersion(fnEntity, btn.getAttribute('data-fn-version-id'));
    });
  });
  popover.querySelectorAll('.fn-versions-restore-graph').forEach((btn) => {
    btn.addEventListener('click', async (e) => {
      e.stopPropagation();
      await restoreGraphRevision(fnEntity, btn.dataset.branchId, btn.dataset.revision);
    });
  });
}

async function runGraphRestore(fnEntity, branchId, revision, review) {
  if (!fnEntity?.id || !branchId || !revision) {
    return { ok: false, error: 'Missing history revision' };
  }
  const url = '/api/fns/' + encodeURIComponent(fnEntity.id) + '/history/restore';
  const query = new URLSearchParams({ 'branch-id': branchId, revision });
  const previewResponse = await window.authFetch(url + '/preview?' + query);
  if (!previewResponse.ok) {
    return { ok: false, error: 'Preview failed: HTTP ' + previewResponse.status };
  }
  const proposal = await previewResponse.json();
  const status = String(proposal.status || '').replace(/^:/, '');
  if (status === 'no-op') return { ok: true, noOp: true };
  if (status !== 'ready') {
    return { ok: false, error: 'Restore unavailable: ' + (proposal.reason || status) };
  }
  if (review) {
    const changes = proposal.changes || [];
    const value = (entry) => {
      const shown = typeof entry === 'string' ? entry : JSON.stringify(entry);
      return (shown || '∅').slice(0, 80);
    };
    const lines = changes.slice(0, 15).map((change) => {
      const fields = (change.fields || []).slice(0, 4).map((field) =>
        field.field + ': ' + value(field.before) + ' → ' + value(field.after)).join('; ');
      return change.kind + ' ' + change.status + (fields ? ': ' + fields : '');
    });
    if (changes.length > lines.length) lines.push('…and ' + (changes.length - lines.length) + ' more');
    const message = 'Restore graph "' + (fnEntity.name || '(anonymous)') + '"?\n\n'
      + lines.join('\n') + '\n\nThis creates a new graph revision. Parent and namespace topology stay current.';
    if (!confirm(message)) return { ok: false, cancelled: true };
  }
  const commitResponse = await window.authFetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ 'branch-id': branchId, revision,
                           'expected-current': proposal['expected-current'] }),
  });
  const result = await commitResponse.json();
  if (!commitResponse.ok || String(result.status || '').replace(/^:/, '') !== 'committed') {
    return { ok: false, error: 'Restore conflicted: ' + (result.reason || result.error || commitResponse.status) };
  }
  if (typeof gdWaitForGraphReady === 'function') await gdWaitForGraphReady();
  if (typeof loadGraphData === 'function') await loadGraphData();
  return { ok: true, previousRevision: proposal['current-revision'] };
}

async function restoreGraphRevision(fnEntity, branchId, revision) {
  try {
    const result = await runGraphRestore(fnEntity, branchId, revision, true);
    if (result.cancelled) return;
    if (result.noOp) {
      if (typeof gdToast === 'function') gdToast('Graph already matches this revision');
      return;
    }
    if (!result.ok) {
      alert(result.error);
      return;
    }
    closeFnVersionsPopover();
    if (typeof gdUndoRecord === 'function' && result.previousRevision > 0) {
      gdUndoRecord({
        label: 'Restored graph ' + (fnEntity.name || '(anonymous)'),
        undo: async () => runGraphRestore(fnEntity, branchId, result.previousRevision, false),
      });
    }
  } catch (err) {
    alert('Restore failed: ' + (err?.message || 'network error'));
  }
}


async function restoreFnVersion(fnEntity, versionId) {
  if (!fnEntity || !versionId) return;
  // Fetch the version row from the JSON API to pull the historic
  // field values — the partial is render-only, the data is in
  // `/api/fns/:id/versions`.
  let target;
  let current;
  try {
    const resp = await window.authFetch(
      API.api_fns_fn_id_versions(fnEntity.id));
    if (!resp.ok) {
      alert('Restore failed: HTTP ' + resp.status);
      return;
    }
    const body = await resp.json();
    const versions = body.versions || [];
    target = versions.find((v) => v.id === versionId);
    // The server compares each version to the branch's visible fields.
    // The newest entry can belong to a different branch.
    current = versions.find(v => v['restore-needed?'] === false);
  } catch (err) {
    alert('Restore failed: ' + (err?.message || 'network error'));
    return;
  }
  if (!target) {
    alert('Restore failed: version not found anymore (was it cleaned up?).');
    return;
  }
  // The history may have stayed open while another edit restored these fields.
  if (target['restore-needed?'] === false) return;
  const branchName = (typeof getCurrentBranchName === 'function')
    ? getCurrentBranchName() : 'main';
  const msg = 'Restore fn "' + (fnEntity.name || '(anonymous)')
    + '" on branch "' + branchName + '" to the state from '
    + (target['branch-name'] || '?') + ' @ ' + shortTimestamp(target['created-at']) + '?'
    + '\n\nThis writes a new version row with the historic fn-level fields'
    + ' (description, return-type, constraint, …) on the current'
    + ' branch. Bindings are NOT touched — see VERSIONING.md § Subtleties.';
  if (!confirm(msg)) return;
  const payload = {};
  for (const k of ['description', 'constraint',
                   'base-fn-id', 'element-fn-id', 'return-type-fn-id',
                   'anonymous-hash', 'expects-effects']) {
    // Avoid resubmitting unchanged type fields on a description restore.
    // Without a matching visible row, send all available historic fields.
    if (target[k] !== undefined && (!current || JSON.stringify(current[k]) !== JSON.stringify(target[k]))) {
      payload[k] = target[k];
    }
  }
  if (!Object.keys(payload).length) return;
  try {
    const params = new URLSearchParams();
    for (const [k, v] of Object.entries(payload)) {
      params.set(k, typeof v === 'string' ? v : JSON.stringify(v));
    }
    const resp = await window.authFetch(
      API.api_entities_type_id('fn', fnEntity.id),
      { method: 'PUT',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: params.toString() });
    if (!resp.ok) {
      const text = await resp.text();
      alert('Restore failed: HTTP ' + resp.status + ' — ' + text);
      return;
    }
    closeFnVersionsPopover();
    // Restore rewrote the fn's version row, so the editor must re-read it.
    // This used to call `applyGraphDataRefresh`, which was never defined — so
    // a restore silently left the canvas showing the OLD version until a manual
    // reload. `loadGraphData` re-fetches index + subtree + rich-types (and
    // clears the type-compatible cache), which is exactly what's needed.
    if (typeof loadGraphData === 'function') await loadGraphData();
  } catch (err) {
    alert('Restore failed: ' + (err?.message || 'network error'));
  }
}


function shortTimestamp(ts) {
  if (!ts) return '';
  const m = ts.match(/^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2})/);
  return m ? (m[1] + ' ' + m[2]) : ts;
}

window.showFnVersionsPopover = showFnVersionsPopover;
window.mountFnVersionsContent = mountFnVersionsContent;
