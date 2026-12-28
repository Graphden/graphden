// Editor Edit Modes (type-level) — inline edit popovers around a
// slot's TYPE: the compatible-type select (server-rendered option
// list), the arg-type flip with its picker-chaining rollback, and the
// free-arg literal-vs-ref binder. The popover skeleton and the shared
// network helpers live in editor-edit-modes.js.

// --- arg type flip (Phase 2) ---
//
// Type-chip click → small select of `value_kind` enum. On save we
// orchestrate two PUTs to /api/entities/arg/:id:
//
//   1. type=<new>&value=&ref-id=  — backend doesn't cascade type
//      changes, so we have to wipe both bindings explicitly. The
//      permissive parse honours empty form values now (Phase 2
//      backend change).
//   2. (only when new type is `:fn`) ref-id=<picked-fn-id> — opens
//      the fn-picker and writes the chosen ref-id, then refetches.
//
// Refetch is `initGraph()` because flipping type→fn restructures
// the canvas (arg-value node disappears, ref-edge appears).

// Populate `select` with every type-name T such that
// `T ⊆ expectedSlotType(arg)` per the server's alias-aware `subtype?`,
// so the dropdown only lists types the slot can legally narrow to —
// an fn-type slot like `:handler` never offers `:int`. One
// server-rendered option list (`/partials/compatible-type-options`,
// primitives included) — the per-name fan-out is gone.
async function populateCompatibleTypes(arg, select, cur, loadingOpt) {
  if (typeof expectedSlotType !== 'function') return;
  let expected = expectedSlotType(arg);
  // A null `expected` does NOT mean "nothing is compatible" — most of the time it
  // means the slots simply have not arrived yet. `initGraph()` rebuilds `lookups`
  // from `?scope=tree`, which carries namespaces + counts and NO slots; the slot /
  // binding rows land later, per view, through `ensureSubtreeFor()`. Open this
  // popover inside that window — the chip on screen is still the previous render's
  // — and `lookups.slotMap` is empty, so the slot is unknown and the picker used to
  // quietly drop its "loading…" placeholder and offer the current type alone.
  // Nothing re-ran it when the subtree landed, so the user was left with a type
  // picker that could not change the type, with no error to explain it.
  //
  // Measured, at the moment of the call rather than after the fact:
  //   {slotMapSize: 0, slotKnown: false, result: null}   <- the click
  //   {slotMapSize: 1, slotKnown: true,  result: "any"}  <- re-renders, too late
  //
  // So wait for the payload that carries slots, then ask again. `ensureSubtreeFor`
  // is idempotent and hands back the in-flight fetch, so this costs nothing when
  // the subtree is already there.
  if (!expected && typeof ensureSubtreeFor === 'function') {
    try {
      await ensureSubtreeFor(selectedFnId || arg?.['fn-id']);
    } catch (_) { /* fall through — reported as "no compatible types" below */ }
    expected = expectedSlotType(arg);
  }
  if (!expected) {
    if (loadingOpt) loadingOpt.remove();
    return;
  }
  await loadCompatibleTypeOptions(select, expected,
                                  { current: cur, includePrimitives: true });
  if (loadingOpt) loadingOpt.remove();
}
// The id of the PARENT-LESS fn named `typeName` — a primitive (`text`,
// `int`) or a refinement (`port`) — the only legal targets of a binding's
// `type-override-fn-id`. '' when there is none. Shared by the chip's
// "Change type" popover and the literal editor's "as:" chooser.
async function resolveTypeFnIdByName(typeName) {
  if (!typeName || !graphData) return '';
  const parentLess = f => !f['parent-ids'] || f['parent-ids'].length === 0;
  // Fast path: an already-loaded parent-less type-fn.
  const candidates = (graphData.fns || []).filter(f => f.name === typeName && parentLess(f));
  if (candidates.length > 1) return '';
  let [fn] = candidates;
  // Slow path: the type-fn (primitive / refinement) may not be loaded —
  // it lives in the root bucket. Resolve it by name via the server.
  if (!fn && typeof resolveFnByName === 'function') {
    const resolved = await resolveFnByName(typeName);
    if (resolved && parentLess(resolved)) fn = resolved;
  }
  return fn ? fn.id : '';
}

function enterArgTypeEditMode(arg, anchorEl) {
  if (!arg) return;
  openInlineEditPopover({
    anchorEl,
    ariaLabel: 'Change arg type',
    makeControl(root) {
      const select = document.createElement('select');
      select.className = 'arg-value-edit-input';
      const cur = arg.type ? String(arg.type).replace(/^:/, '') : '';
      // Seed with the current type so the popover renders something
      // immediately; the rest of the compatible options stream in
      // asynchronously below (the subtype filter needs the server's
      // alias-aware `subtype?` predicate, no JS analogue handles
      // refinements / records / fn-types fully).
      if (cur) {
        // `selected=true` + the option being the very first item is
        // enough signal for the user; appending " (current)" was
        // redundant chrome the inline-expand panel already dropped.
        const o = document.createElement('option');
        o.value = cur;
        o.textContent = cur;
        o.selected = true;
        select.appendChild(o);
      }
      const loading = document.createElement('option');
      loading.value = '';
      loading.textContent = 'loading compatible types…';
      loading.disabled = true;
      select.appendChild(loading);
      root.insertBefore(select, root.firstChild);
      // Fire-and-forget async populate. Only narrows the picker — if
      // it fails, user keeps the current-only option (still valid).
      populateCompatibleTypes(arg, select, cur, loading);
      return select;
    },
    async doSave(select) {
      const newType = select.value;
      const curType = arg.type ? String(arg.type).replace(/^:/, '') : null;
      if (newType === curType) return true;  // no-op
      const overrideFnId = await resolveTypeFnIdByName(newType);
      if (!overrideFnId) return false;
      const result = await writeBindingFields(arg, {'type-override-fn-id': overrideFnId});
      if (!result.ok) return result;
      arg.type = newType;
      return true;
    },
    onSaved() {
      if (typeof initGraph === 'function') {
        return initGraph();
      }
    }
  });
}
async function enterFreeArgBindEditMode(arg, anchorEl) {
  if (!arg) return;
  closeInlineEdit();
  // A mutation refreshes rich facts before the previous canvas is replaced.
  // Hydrate the selected graph, which contains the argument's owner even when
  // it is a child card. A child-only fetch would replace the selected root's
  // rows and can be superseded by the canvas render, silently losing the click.
  const selectedRoot = typeof selectedFnId === 'undefined' ? null : selectedFnId;
  const rootId = selectedRoot || arg['fn-id'];
  if (typeof ensureSubtreeFor === 'function') {
    try {
      let installed = false;
      for (let attempt = 0; attempt < 2 && !installed; attempt += 1) {
        installed = await ensureSubtreeFor(rootId);
        if (selectedRoot && selectedFnId !== selectedRoot) return;
      }
      if (!installed) return;
    }
    catch (_) { alert('The argument is still loading. Please try again.'); return; }
  }
  if (!lookups?.slotMap?.has(arg['slot-id'])) return;
  const expected = expectedSlotType(arg);
  // A graph refresh may replace the clicked button while the subtree loads.
  // Keep the pending action anchored to the live canvas in that case.
  const liveAnchor = () => anchorEl?.isConnected === false
    ? (document.getElementById('graph-surface') || document.body)
    : anchorEl;

  // Slot-level type drives the default action.
  const effType = arg.type ? String(arg.type).replace(/^:/, '') : null;

  // For `:fn` slots the only sensible binding is a fn-ref; jump straight
  // into the picker.
  if (effType === 'fn') {
    if (typeof openFnPicker === 'function') {
      openFnPicker({
        anchorEl: liveAnchor(),
        excludeIds: arg['fn-id'] ? [arg['fn-id']] : [],
        // The slot's structural type from /api/types — picker uses
        // it to highlight type-compatible fns.
        expectedType: expected,
        onPick: async (fn) => { await saveArgRef(arg, fn.id); }
      });
    }
    return;
  }

  // Otherwise show a literal-vs-ref chooser, then descend into the
  // appropriate input. A slot wrapped in a marker (`[:secret T]`) gets
  // its value through that marker's form (the vault path + value for a
  // secret) — the button says so, "Bind literal" hid where a secret is
  // bound; the fn-ref side stays for a secret from the Secrets panel.
  const marker = (typeof slotMarkerName === 'function') ? slotMarkerName(arg) : null;
  openLiteralVsRefChooser({
    anchorEl: liveAnchor(),
    ariaLabel: marker ? ('Bind ' + marker + ' slot') : 'Bind free arg',
    litLabel: marker ? ('Bind ' + marker) : 'Bind literal',
    refLabel: 'Bind fn-ref',
    // Fall through into the existing arg-value editor.
    onLiteral: () => enterArgValueEditMode(arg, liveAnchor()),
    onRef: () => {
      if (typeof openFnPicker === 'function') {
        openFnPicker({
          anchorEl: liveAnchor(),
          excludeIds: arg['fn-id'] ? [arg['fn-id']] : [],
          expectedType: expected,
          onPick: async (fn) => { await saveArgRef(arg, fn.id); }
        });
      }
    }
  });
}
