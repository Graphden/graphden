// Editor Edit Re-parent — inline parent-set editing on the depth-1
// row of the nav-root card. Each parent cell carries a `×` remove
// button; the right edge of the row carries a `+` add-MI-parent
// button whose picker is filtered to compatible candidates.
//
// The local picker can prove cycles and disjoint roots from parent edges.
// Only the server preview sees the complete structured input and can
// decide whether the proposed combination conflicts.
//
// 0-parent case: the "set parent…" strip on the root card opens the
// fn-picker directly (no chooser popover), and the chosen fn becomes
// the sole parent.
//
// Each operation runs through `performReparentCascade` so orphan
// bindings are previewed by the server, explicitly confirmed, and deleted
// atomically with the parent-set change.
//
// Globals consumed: lookups, openFnPicker, runInheritanceCommand,
// initGraph, wouldCycle, getQualifiedFnName,
// withBusy, isOpInflight, isAuthenticated.

// =============================================================================
// COMPATIBILITY FILTER
// =============================================================================

// A visited set bounds both walks on deep chains and shared diamonds.
function parentClosure(seeds, adjacent) {
  const seen = new Set(seeds);
  for (const id of seen) {
    for (const next of adjacent(id) || []) seen.add(next);
  }
  return seen;
}

function compatibleMIParentInfo(targetFnId, currentParentIds) {
  const rows = lookups?.fnMap ?? new Map();
  const children = new Map();
  const unknown = new Set();
  for (const [id, row] of rows) {
    const parents = row['parent-ids'];
    if (row['concealed?'] || !Array.isArray(parents)) unknown.add(id);
    for (const parent of parents || []) {
      if (!rows.has(parent)) unknown.add(parent);
      if (!children.has(parent)) children.set(parent, []);
      children.get(parent).push(id);
    }
  }

  const ancestors = parentClosure(currentParentIds, id => rows.get(id)?.['parent-ids']);
  const complete = ancestors.size && ![...ancestors].some(id => !rows.has(id) || unknown.has(id));
  // Descendants of any current ancestor share a root. Candidates behind a
  // missing or concealed edge must remain eligible for a server preview.
  const possible = complete && parentClosure([...ancestors, ...unknown], id => children.get(id));
  const cycles = parentClosure([targetFnId], id => children.get(id));
  const existing = new Set(currentParentIds);
  const candidates = new Set();
  const rejected = {};
  for (const id of rows.keys()) {
    if (existing.has(id)) rejected[id] = 'already a parent';
    else if (cycles.has(id)) rejected[id] = 'cycle: candidate depends on this function';
    else if (possible && !possible.has(id)) rejected[id] = 'different base-fn — MI requires a shared root';
    else candidates.add(id);
  }
  return {candidateIds: candidates, rejected};
}

// =============================================================================
// CASCADE — orphan bindings + parent-ids PUT
// =============================================================================

let _lastCascadeError = null;

async function performReparentCascade(fnId, newParentIds) {
  _lastCascadeError = null;
  try {
    const result = await runInheritanceCommand({
      action: 'reparent',
      kind: 'parent-edge',
      'target-fn-id': fnId,
      'parent-ids': newParentIds,
    });
    return Boolean(result);
  } catch (error) {
    _lastCascadeError = error?.message || 'Inheritance change failed.';
    return false;
  }
}

async function _runCascadeWithBusy(fn, newParentIds, opLabel) {
  const opKey = 'reparent:' + fn.id;
  if (typeof isOpInflight === 'function' && isOpInflight(opKey)) return false;
  const display = (typeof getQualifiedFnName === 'function')
                  ? getQualifiedFnName(fn) : (fn.name || 'fn');
  const work = async () => {
    const ok = await performReparentCascade(fn.id, newParentIds);
    if (ok && typeof initGraph === 'function') await initGraph();
    return ok;
  };
  const ok = (typeof withBusy === 'function')
    ? await withBusy(opKey, opLabel + ' ' + display + '…', work)
    : await work();
  if (!ok && _lastCascadeError) {
    // Surface the backend's actual rejection reason (409 write-rej
    // bodies: cross-branch guard, resolver guard, free-args guard) —
    // the generic alert hid exactly the text that tells the user what
    // to change.
    const why = _lastCascadeError ? '\n\nServer said: ' + _lastCascadeError : '';
    alert('Re-parent failed.' + why);
    _lastCascadeError = null;
  }
  return ok;
}

// =============================================================================
// INLINE OPERATIONS
// =============================================================================

// Delete a single parent from the fn's parent set. Confirms before
// running because the cascade also drops orphan bindings, which can
// be a surprising side-effect for the user.
async function removeParentInline(fn, parentIdToRemove) {
  if (!fn || !parentIdToRemove) return;
  if (typeof isAuthenticated === 'function' && !isAuthenticated()) return;
  const current = fn['parent-ids'] || [];
  const next = current.filter(p => p !== parentIdToRemove);
  if (next.length === current.length) return;
  const removed = lookups?.fnMap?.get(parentIdToRemove);
  const removedName = removed
    ? ((typeof getQualifiedFnName === 'function')
       ? getQualifiedFnName(removed) : (removed.name || '(anonymous)'))
    : '(unknown)';
  const tail = next.length === 0
    ? '\n\nThis was the last parent — the fn will have no inheritance.'
    : '';
  if (!confirm('Remove parent "' + removedName + '"?'
               + tail)) return;
  await _runCascadeWithBusy(fn, next, 'Removing parent from');
}

// Add another MI parent — opens the fn-picker filtered to compatible
// candidates. Skips the picker entirely (and shows an alert) when no
// candidate exists, but `appendAddMIButton` already disables the
// button in that case so this is just a safety net.
function addMIParentInline(fn, anchorEl) {
  if (!fn) return;
  if (typeof isAuthenticated === 'function' && !isAuthenticated()) return;
  if (typeof openFnPicker !== 'function') return;
  const current = fn['parent-ids'] || [];
  // The picker searches the WHOLE graph (its rows come from the server),
  // while `compatibleMIParentInfo` only knows the fns `lookups` holds — so
  // it can rule fns OUT (a cycle, an already-parent, a disjoint root) but never rule the graph out. Exclude the known rejects and
  // let the pick be validated (client, then server) like any re-parent.
  const { rejected } = compatibleMIParentInfo(fn.id, current);
  const exclude = Object.keys(rejected || {});
  openFnPicker({
    anchorEl,
    excludeIds: exclude,
    fnNamespaceId: fn['namespace-id'],
    onPick: async (picked) => {
      if (!picked?.id) return;
      const next = [...current, picked.id];
      // Client-side: only the cycle check. The name-collision rule is the
      // SERVER's (`crud.validation/mi-collision-rej`) — the retired client
      // copy saw renamed views and type-row fields as
      // two args of one name (`ring-response`'s `body` next to
      // `ring-response-shape`'s) and refused the exact pair the corpus
      // ships as `:json-ok-response`. A refusal comes back with its
      // reason through the cascade's alert.
      const cyc = (typeof wouldCycle === 'function') ? wouldCycle(fn.id, picked.id) : { ok: true };
      if (!cyc.ok) {
        alert('Cannot add this parent: ' + cyc.reason);
        return;
      }
      await _runCascadeWithBusy(fn, next, 'Adding MI parent to');
    }
  });
}

// 0-parent path: "set parent…" strip click → direct fn-picker (no
// MI filter, just cycle / collision exclusion against the empty set).
function setInitialParentInline(fn, anchorEl) {
  if (!fn) return;
  if (typeof isAuthenticated === 'function' && !isAuthenticated()) return;
  if (typeof openFnPicker !== 'function') return;
  // Exclude self + descendants (cycle).
  const exclude = new Set([fn.id]);
  if (lookups?.fnMap) {
    lookups.fnMap.forEach((_, id) => {
      const cyc = (typeof wouldCycle === 'function')
                  ? wouldCycle(fn.id, id) : { ok: true };
      if (!cyc.ok) exclude.add(id);
    });
  }
  openFnPicker({
    anchorEl,
    excludeIds: Array.from(exclude),
    fnNamespaceId: fn['namespace-id'],
    onPick: async (picked) => {
      if (!picked?.id) return;
      await _runCascadeWithBusy(fn, [picked.id], 'Setting parent of');
    }
  });
}

// Entered from the parents-strip `Change parent` affordance
// (editor-overlay-strips.js).
function enterReparentEditMode(fn, anchorEl) {
  const pids = fn?.['parent-ids'] || [];
  if (pids.length === 0) setInitialParentInline(fn, anchorEl);
  else addMIParentInline(fn, anchorEl);
}
