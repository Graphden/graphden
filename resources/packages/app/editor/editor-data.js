// Editor Data - Data utilities, lookups, inheritance chain resolution
// Depends on: editor-state.js

// ============================================================================
// UTILITY FUNCTIONS
// ============================================================================

function truncateLabel(label, maxLen) {
  if (label.length > maxLen) {
    return label.substring(0, maxLen - 1) + '…';
  }
  return label;
}


// Structural deep-equality for JSON-shaped values (primitives,
// arrays, plain objects). Used by clientSubtype in place of
// `JSON.stringify(a) === JSON.stringify(b)` — the stringify path
// allocated two strings AND walked the structure twice (once per
// side); deep refinement chains paid the cost in every recursion
// frame.
function structEq(a, b) {
  if (a === b) return true;
  if (a == null || b == null) return false;
  if (typeof a !== typeof b) return false;
  if (Array.isArray(a)) {
    if (!Array.isArray(b) || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) if (!structEq(a[i], b[i])) return false;
    return true;
  }
  if (typeof a === 'object') {
    if (Array.isArray(b)) return false;
    const ak = Object.keys(a);
    if (ak.length !== Object.keys(b).length) return false;
    for (const k of ak) if (!structEq(a[k], b[k])) return false;
    return true;
  }
  return false;
}


// ============================================================================
// CLIENT-SIDE SUBTYPE CHECK
// ============================================================================
//
// Fast local approximation for the fn-picker's INITIAL paint only —
// primitives + numeric hierarchy (`primitiveSubtype`, defined in
// editor-literal-types.js; call-time resolution, so file order doesn't
// matter), unions, refinement erasure, covariant lists. Anything
// structural (records, maps, tuples, fn-types, refinement-constraint
// implication) answers false: the authoritative /api/types/candidates
// response upgrades those a moment later, and it only ever upgrades —
// a conservative miss self-heals, a false positive would stick. Don't
// grow a full structural mirror of the backend `subtype?` here — it
// would be redundant with the server call and drift from
// src/graphden/types/core.clj.
function clientSubtype(sub, sup) {
  // :sequence (storage primitive) ≡ [:list :any]
  if (sub === 'sequence') sub = ['list', 'any'];
  if (sup === 'sequence') sup = ['list', 'any'];
  if (sub == null || sup == null) return true;
  if (structEq(sub, sup)) return true;
  if (sup === 'any')  return true;
  if (sub === 'any')  return false;
  // Union LHS: every member must subtype.
  if (Array.isArray(sub) && sub[0] === 'union') {
    return sub.slice(1).every(m => clientSubtype(m, sup));
  }
  // Union RHS: at least one branch must accept.
  if (Array.isArray(sup) && sup[0] === 'union') {
    return sup.slice(1).some(m => clientSubtype(sub, m));
  }
  // Refinement erasure: [:refine B c] ⊆ B. Constraint implication
  // between two non-identical refinements is structural — server's call.
  if (Array.isArray(sub) && sub[0] === 'refine') {
    return clientSubtype(sub[1], sup);
  }
  if (Array.isArray(sup) && sup[0] === 'refine') return false;
  if (typeof sub === 'string' && typeof sup === 'string') {
    if (primitiveSubtype(sub, sup)) return true;
    if (sup === 'jsonb') return sub !== 'fn';   // fn is not a json value
    return false;
  }
  // List subtype: covariant elem.
  if (Array.isArray(sub) && Array.isArray(sup) && sub[0] === 'list' && sup[0] === 'list') {
    return clientSubtype(sub[1], sup[1]);
  }
  // Any remaining json-shaped value (list / map / tuple / record) IS
  // a valid :jsonb.
  if (sup === 'jsonb' && typeof sub !== 'string') return true;
  return false;
}

// ============================================================================
// LOOKUP MAPS
// ============================================================================

// Build lookup maps from raw graph data.
//
// Produces TWO parallel lookup sets:
//
// NEW (slot/binding model — direct from the rewrite tables):
//   slotMap            — id → slot row
//   fnSlotsByFn        — fn-id → [fn-slot junction] sorted by :position
//   slotOwnerById      — slot-id → the fn-id whose fn-slot row DECLARES it
//                        (the only fn that may change the slot's own
//                        `:required` — editor-overlay-seal.js)
//   slotByFnAndName    — [fn-id, slot-name-keyword] → slot row
//   bindingMap         — id → binding row
//   bindingsByFn       — fn-id → [bindings on it]
//   bindingByFnSlot    — [fn-id, slot-id] → binding row
//   itemsByBinding     — binding-id → [list-items] sorted by :position
//
// Plus shared maps:
//   fnMap, nsMap, nsPathMap
//   fnUsedAsParent, fnUsedAsRef, nsHasChildNs, nsHasChildFn, nsTypeErrors,
//   nsTypeCounts, nsFnCounts
function buildLookups(data) {
  const fnMap = new Map();
  const slotMap = new Map();
  const fnSlotsByFn = new Map();
  const slotByFnAndName = new Map();
  const bindingMap = new Map();
  const bindingsByFn = new Map();
  const bindingByFnSlot = new Map();
  const itemsByBinding = new Map();
  const nsMap = new Map();
  const nsPathMap = new Map();

  (data.fns || []).forEach(f => { fnMap.set(f.id, f); });

  // --- new model ---
  (data.slots || []).forEach(s => { slotMap.set(s.id, s); });
  const sortedFnSlots = (data['fn-slots'] || []).slice()
    .sort((a, b) => (a.position || 0) - (b.position || 0));
  // Phase 6c — index renamed-view slots by (fn-id, source-slot-id)
  // so getEffectiveSlotName can answer in O(1) without scanning
  // fn-slots. A renamed slot is an own slot (fn-slot row on F)
  // whose `:source-slot-id` FK points back at the slot it renames.
  const slotByFnSourceSlot = new Map();
  const slotOwnerById = new Map();
  sortedFnSlots.forEach(fs => {
    const fnId = fs['fn-id'];
    if (!fnSlotsByFn.has(fnId)) fnSlotsByFn.set(fnId, []);
    fnSlotsByFn.get(fnId).push(fs);
    if (fs['slot-id'] && !slotOwnerById.has(fs['slot-id'])) slotOwnerById.set(fs['slot-id'], fnId);
    const slot = slotMap.get(fs['slot-id']);
    if (slot?.name) {
      slotByFnAndName.set(fnId + '|' + slot.name, slot);
    }
    if (slot?.['source-slot-id']) {
      slotByFnSourceSlot.set(fnId + '|' + slot['source-slot-id'], slot);
    }
  });
  (data.bindings || []).forEach(b => {
    bindingMap.set(b.id, b);
    const fnId = b['fn-id'];
    if (fnId) {
      if (!bindingsByFn.has(fnId)) bindingsByFn.set(fnId, []);
      bindingsByFn.get(fnId).push(b);
    }
    if (fnId && b['slot-id']) {
      bindingByFnSlot.set(fnId + '|' + b['slot-id'], b);
    }
  });
  // Flat {item-id -> item-row} index sits next to itemsByBinding so
  // argRowFromNode can resolve an arg by `itemId` in O(1) — the
  // previous code looped EVERY bindings' item array (O(N×M) per
  // arg-overlay render).
  const itemByItemId = new Map();
  const sortedItems = (data['list-items'] || []).slice()
    .sort((a, b) => (a.position || 0) - (b.position || 0));
  sortedItems.forEach(it => {
    const bid = it['binding-id'];
    if (!bid) return;
    if (!itemsByBinding.has(bid)) itemsByBinding.set(bid, []);
    itemsByBinding.get(bid).push(it);
    if (it.id) itemByItemId.set(it.id, it);
  });

  // Build namespace maps
  (data.namespaces || []).forEach(ns => { nsMap.set(ns.id, ns); });
  // Compute full paths for each ns (walk parent chain)
  nsMap.forEach((ns, id) => {
    const parts = [];
    let cur = ns;
    for (let i = 0; i < 20 && cur; i++) {
      parts.unshift(cur.name);
      cur = cur['parent-id'] ? nsMap.get(cur['parent-id']) : null;
    }
    nsPathMap.set(id, parts.join('.'));
  });

  // Deletability sets. The sidebar holds no full-fns mirror to count
  // against, so the whole-graph reverse-ref tallies come from the
  // SERVER instead of a client scan:
  //   - fnUsedAsParent / fnUsedAsRef: read off each fn row's
  //     `:used-as-parent-count` / `:used-as-ref-count`, which the
  //     `:namespace` / `:search` / `:subtree` payloads compute over the
  //     whole graph (see crud/entities `reverse-ref-index`). Keyed by the
  //     REFERENCED fn's id — exactly what `fnDeleteBlockReason` looks up.
  //   - nsHasChildFn: from the `:tree` `:counts` payload (named fns per
  //     namespace), authoritative even though the leaves load lazily.
  //   - nsHasChildNs: still derived from the (complete) namespace list.
  const fnUsedAsParent = new Map();
  const fnUsedAsRef    = new Map();
  const nsHasChildNs   = new Map();
  const nsHasChildFn   = new Map();
  // Per-namespace recorded-type-diagnostic counts (Phase 3) — from the
  // `:tree` counts payload's additive `:type-error-count`; feeds the
  // sidebar's ⚠ chip on namespace rows.
  const nsTypeErrors   = new Map();
  // Per-namespace NAMED type-row counts — the `:tree` payload's additive
  // `:type-count`. Lets the types lens keep a not-yet-loaded namespace
  // visible (its leaves only exist client-side after an expand).
  const nsTypeCounts   = new Map();
  // Same for plain fns (`:fn-count` — named, not a type-row, not
  // secret-shaped): the fn lens's unloaded-namespace signal.
  const nsFnCounts     = new Map();
  const bump = (m, k) => { if (k) m.set(k, (m.get(k) || 0) + 1); };

  (data.fns || []).forEach(f => {
    const ap = f['used-as-parent-count'];
    const ar = f['used-as-ref-count'];
    if (ap) fnUsedAsParent.set(f.id, ap);
    if (ar) fnUsedAsRef.set(f.id, ar);
  });
  (data.counts || []).forEach(c => {
    if (c.count) nsHasChildFn.set(c['namespace-id'], c.count);
    if (c['type-error-count']) nsTypeErrors.set(c['namespace-id'], c['type-error-count']);
    if (c['type-count']) nsTypeCounts.set(c['namespace-id'], c['type-count']);
    if (c['fn-count']) nsFnCounts.set(c['namespace-id'], c['fn-count']);
  });
  (data.namespaces || []).forEach(ns => { bump(nsHasChildNs, ns['parent-id']); });

  // Per-lookups cache for getInheritanceLevels — auto-invalidated
  // whenever buildLookups runs again (graph mutation refresh).
  const inheritanceLevelsCache = new Map();

  return { fnMap,
           slotMap, fnSlotsByFn, slotByFnAndName, slotByFnSourceSlot, slotOwnerById,
           bindingMap, bindingsByFn, bindingByFnSlot, itemsByBinding, itemByItemId,
           nsMap, nsPathMap,
           fnUsedAsParent, fnUsedAsRef, nsHasChildNs, nsHasChildFn,
           nsTypeErrors, nsTypeCounts, nsFnCounts,
           inheritanceLevelsCache };
}


// === Slot/binding helpers (new model) =====================================
//
// Replace `arg.X` accessors / `lookups.argMap` walks with these so
// editor JS can migrate off the synth-arg shape one callsite at a time.


// Effective name of a slot at a particular fn — walks the
// inheritance chain (closest-first) looking for an own renamed-view
// slot whose `source-slot-id` FK matches; the renamed slot's name
// wins. Falls back to the source slot's own name.
//
// Phase 6c: switched from `binding.rename-to` (text) to
// `slot.source-slot-id` (FK). Both sources currently agree —
// parser + Phase 6b's ensure-rename-slot! emit them in lock-step.
function getEffectiveSlotName(fnId, slotId) {
  if (!lookups?.fnMap) return null;
  const chain = getInheritanceChain(fnId);
  const owned = new Set(chain.flatMap(id => (lookups.fnSlotsByFn?.get(id) || []).map(fs => fs['slot-id'])));
  for (const fid of chain) {
    const junctions = lookups.fnSlotsByFn?.get(fid) || [];
    const own = new Set(junctions.map(fs => fs['slot-id']));
    const hidden = new Set(junctions.map(fs => lookups.slotMap.get(fs['slot-id'])?.['source-slot-id'])
      .filter(id => own.has(id)));
    const matches = [];
    for (const fs of junctions) {
      if (hidden.has(fs['slot-id'])) continue;
      const view = lookups.slotMap.get(fs['slot-id']);
      let source = view?.['source-slot-id'];
      const seen = new Set([view?.id]);
      while (source && !seen.has(source) && seen.size < 32) {
        if (source === slotId) { matches.push(view); break; }
        if (!owned.has(source)) break;
        seen.add(source);
        source = lookups.slotMap.get(source)?.['source-slot-id'];
      }
    }
    if (matches.length === 1) return matches[0].name;
    if (matches.length > 1) return null;
  }
  return lookups.slotMap?.get(slotId)?.name || null;
}

// The editor can follow only references exposed by the active input view.
// The server checks the full dependency graph before any write.
function visibleInputReferences(fnId) {
  const view = window.gdStructuredInputFor?.(fnId);
  const refs = new Set();
  for (const field of view?.occupied || []) {
    if (field['edit-ref']?.id) refs.add(field['edit-ref'].id);
  }
  return refs;
}

// A layout anchor identifies a field, while the authorized owner view
// supplies the editable binding, its version and the complete path.
function argRowFromNode(nodeData) {
  if (!nodeData) return null;
  const data = (typeof nodeData.data === 'function') ? nodeData.data() : nodeData;
  if (!data) return null;
  // Node-data carries `argId`; edge-data carries `sourceArgId` for the
  // bound-arg side. Both name the same logical entity (the arg row /
  // synth row); accept either so the helper covers both sources.
  const argId = data.argId || data.sourceArgId;
  const slotId = data.slotId;
  const fnId = data.fnId;
  if (!argId && !slotId) return null;
  const slot = slotId && lookups?.slotMap?.get(slotId);
  const view = fnId && window.gdStructuredInputFor?.(fnId);
  const field = view?.occupied?.find(row => row['display-id'] === (slotId || argId));
  const effName = fnId && slotId && (typeof getEffectiveSlotName === 'function')
                  ? getEffectiveSlotName(fnId, slotId) : null;
  const name = field?.path?.at(-1) || effName || slot?.name || null;
  const path = field?.path || view?.fields?.find(row => row.name === name)?.['rename-path'];
  const policy = view?.policies?.find(row => JSON.stringify(row.path) === JSON.stringify(path))?.policy || {};
  return {
    id: argId,
    'fn-id': fnId,
    'slot-id': field?.['display-id'] || slotId,
    'binding-id': field?.['binding-id'],
    'version-id': field?.['version-id'],
    name, policy,
    editable: !!path?.length && !field?.['has-scoped-bindings'],
    'type-override-fn-id': policy['type-override-fn-id'],
    type: field?.type || data.argType || (slot?.['type-fn-id']
                            ? lookups.fnMap.get(slot['type-fn-id'])?.name
                            : null),
    value: field && Object.hasOwn(field, 'edit-value') ? field['edit-value'] : (data.value ?? null),
    'ref-id': field?.['edit-ref']?.id || null,
    description: slot?.description || null
  };
}


// Editability gate — mirror of the backend's "fn-in-use-reason" delete
// check: a fn can be edited inline only if it's not used as a parent
// of any other fn AND not referenced as ref-id by any arg. Same rule
// as "deletable", on purpose: if the fn is wired into other places,
// changing its shape would break those places, so we force the user
// to navigate to the dependents and detach them first.
function isFnEditable(fnId) {
  if (!fnId || !lookups) return false;
  if (isPackageOwnedFn(fnId)) return false;
  const usedAsParent = (lookups.fnUsedAsParent?.get(fnId)) || 0;
  const usedAsRef    = (lookups.fnUsedAsRef?.get(fnId))    || 0;
  return usedAsParent === 0 && usedAsRef === 0;
}


// A fn the boot package sync owns (`package-owned` on the row, set
// server-side from the `packages.owned` registry). Its bindings are
// re-synced declaratively every boot, so the API refuses edits and
// deletes on it with a 403 — the editor mirrors that by not offering
// the affordance at all. EXTENDING it into a child stays available;
// that is the supported way to customize a package fn.
function isPackageOwnedFn(fnId) {
  if (!fnId || !lookups?.fnMap) return false;
  return !!lookups.fnMap.get(fnId)?.['package-owned'];
}

// Human-readable explanation when `isFnEditable` returns false — used
// by disabled-state row-action icons so a click reveals the concrete
// reason ("used as :parent by 3 fn(s)…") instead of nothing happening.
// Returns null when the fn IS editable.
function getFnEditBlockReason(fnId) {
  if (!fnId || !lookups) return null;
  if (isPackageOwnedFn(fnId)) {
    return 'Package fn — synced declaratively from its package, so an edit '
      + 'here changes every descendant and is reverted on the next boot '
      + '(the API refuses it). Extend it into a child fn and edit that.';
  }
  const asParent = (lookups.fnUsedAsParent?.get(fnId)) || 0;
  const asRef    = (lookups.fnUsedAsRef?.get(fnId))    || 0;
  if (asParent === 0 && asRef === 0) return null;
  const parts = [];
  if (asParent > 0) parts.push('extended by ' + asParent + ' fn' + (asParent === 1 ? '' : 's'));
  if (asRef    > 0) parts.push('referenced by ' + asRef    + ' arg' + (asRef    === 1 ? '' : 's'));
  return 'In use — ' + parts.join(' and ')
    + '. Detach those first — the inspector Overview lists them under "Used by".';
}

// Look up a fn's namespace as a dotted path (e.g. "core.collections")
// or null if the fn has no namespace assigned.
function getFnNamespace(fn) {
  if (!fn?.['namespace-id'] || !lookups?.nsPathMap) return null;
  return lookups.nsPathMap.get(fn['namespace-id']) || null;
}

// Get the qualified name for a fn (ns.path.name or just name if no ns)
function getQualifiedFnName(fn) {
  if (!fn) return '(anonymous)';
  const name = fn.name || '(anonymous)';
  const nsId = fn['namespace-id'];
  if (nsId && lookups?.nsPathMap) {
    const nsPath = lookups.nsPathMap.get(nsId);
    if (nsPath) return nsPath + '.' + name;
  }
  return name;
}


// Visible label for a fn-name in the editor — strips a single leading
// `_` that marks a fn as private (graphden-fn-design SKILL). The full
// name with prefix is still the canonical identifier used in
// `getQualifiedFnName`, URL hashes, EDN refs, and the i-tooltip's
// canonical-name line. This helper is purely for visual labels (sidebar
// rows, ancestor-overlay rows, fn-picker entries). Non-private names
// pass through unchanged.
function displayLabel(name) {
  if (!name || typeof name !== 'string') return name;
  return name.startsWith('_') ? name.slice(1) : name;
}

// ============================================================================
// INHERITANCE CHAIN
// ============================================================================

// Get inheritance as BFS layers: [[fnId], [parent1, parent2, ...], [gp1, gp2, ...], ...]
// Each layer holds all fns reachable in exactly N parent-hops, deduped so each
// fn appears only at its shallowest depth.
//
// Memoised in `lookups.inheritanceLevelsCache` for the lifetime of
// the current lookups object — fn-overlay rendering calls this many
// times for the same fn-id (once per render + once per anonymous
// ancestor in buildAncestorLevels). The cache turns repeated BFS
// walks into single Map.get() calls.
function getInheritanceLevels(fnId) {
  const cache = lookups?.inheritanceLevelsCache;
  if (cache?.has(fnId)) return cache.get(fnId);
  const levels = [];
  let currentLevel = [fnId];
  const visited = new Set([fnId]);
  while (currentLevel.length > 0) {
    levels.push(currentLevel);
    const nextLevel = [];
    for (const id of currentLevel) {
      const fn = lookups.fnMap.get(id);
      const parentIds = fn ? fn['parent-ids'] : null;
      if (!parentIds) continue;
      for (const pid of parentIds) {
        if (!visited.has(pid)) {
          visited.add(pid);
          nextLevel.push(pid);
        }
      }
    }
    currentLevel = nextLevel;
  }
  if (cache) cache.set(fnId, levels);
  return levels;
}

// Flat BFS-ordered list of all reachable ancestors (including fnId itself).
// Use getInheritanceLevels when you need the per-level structure.
function getInheritanceChain(fnId) {
  return getInheritanceLevels(fnId).flat();
}

// Return a use-site path only when the source has one route from this card.
// A diamond needs an explicit route choice; the BFS row alone cannot name it.
function uniqueInheritancePath(targetId, sourceId) {
  let found = null;
  let inspected = 0;
  const visit = (id, path) => {
    if (found === false) return;
    if (++inspected > 256 || path.length > 64) { found = false; return; }
    if (path.slice(0, -1).includes(id)) return;
    if (id === sourceId) {
      if (found) found = false;
      else found = path;
      return;
    }
    const fn = lookups?.fnMap?.get(id);
    for (const parentId of fn?.['parent-ids'] || []) {
      visit(parentId, [...path, parentId]);
      if (found === false) return;
    }
  };
  visit(targetId, [targetId]);
  return found || null;
}

// ============================================================================
// ARG RESOLUTION
// ============================================================================

// Check if fn sets any of its slots — a binding row with a value,
// a ref, or list-append. These are the bindings that make ancestor
// rows "interesting" enough to render as their own group on the
// fn-overlay.
function fnSetsArgs(fnId) {
  const bindings = (lookups.bindingsByFn?.get(fnId)) || [];
  return bindings.some(b => {
    const hasValue = b.value !== null && b.value !== undefined;
    const hasRef = !!b['ref-fn-id'];
    const hasItems = !!b['list-append'];
    return hasValue || hasRef || hasItems;
  });
}

// ============================================================================
// ANCESTOR LEVELS (for overlay display)
// ============================================================================

// Build ancestor levels for display in node overlay.
// Each BFS level is rendered as ONE visual line. Multi-fn levels (multiple
// inheritance) display every parent on the same line, separated by a
// vertical bar; each parent is individually clickable.
//
// Grouping: an "empty" level (whose fns set no args) joins the previous
// "real" level — no separator between them. Multi-fn levels (MI) ALWAYS
// start a new group, and the empty level immediately after an MI also
// starts a new group, so MI never visually merges with neighbours.
//
// Returns: [{
//   depth: number,
//   fns: [{fnId, name, setsArgs}],
//   isMI: bool,
//   anySets: bool,
//   groupId, groupMaxDepth
// }]
function buildAncestorLevels(levels, useSite = false) {
  const enriched = levels.map((fnIds, depth) => {
    const topLevel = depth === 0;
    const fns = fnIds.map(fnId => {
      const fn = lookups.fnMap.get(fnId);
      // Name rendering: at the top level (depth=0) an anonymous fn stays
      // empty so the black header bar visually shows "no own name" and the
      // REAL parent chain renders on the rows below (which the user can
      // then expand). For deeper levels (>=1) we still fall back to the
      // nearest named ancestor so each row shows something meaningful.
      let displayName = fn?.name;
      if (!displayName && fn && !topLevel) {
        const chain = getInheritanceChain(fnId);
        for (let i = 1; i < chain.length; i++) {
          const ancestor = lookups.fnMap.get(chain[i]);
          if (ancestor?.name) { displayName = ancestor.name; break; }
        }
      }
      return {
        fnId,
        name: displayName || (topLevel ? '' : '(anonymous)'),
        description: fn?.description,
        setsArgs: fnSetsArgs(fnId),
        isClickable: fnSetsArgs(fnId)  // has value or ref-id → produces new nodes on expand
      };
    });
    return {
      depth,
      fns,
      isMI: fns.length > 1,
      anySets: fns.some(f => f.setsArgs),
      anyClickable: fns.some(f => f.isClickable)
    };
  });

  // Every real fn row has its own native actions, including anonymous rows
  // displaying an inherited name. They are never presentation-equivalent:
  // suppressing one would erase its exact info/open/parent-edit owner.
  const facts = enriched.map((level, position) => ({position, depth: level.depth,
    mi: level.isMI, clickable: level.anyClickable, 'duplicate-next': false}));
  const receipts = window.gdCanvasInheritanceGraph.groups(facts, useSite);
  const visible = receipts.filter(row => row.visible);
  const receiptIndex = new Map(visible.map((row, index) => [row.position, index]));
  const maxDepthByGroup = new Map();
  for (const row of visible) maxDepthByGroup.set(row.group, row.depth);
  // Materialize graph-declared groups, rejoining the exact native rows by
  // their original ordinal. No UUID or control owner crosses the graph ABI.
  return visible.map(row => ({...enriched[row.position], groupId: row.group,
    groupMaxDepth: maxDepthByGroup.get(row.group), blockIsRoot: row.root,
    followsMI: row['follows-mi'] < 0 ? -1 : receiptIndex.get(row['follows-mi'])}));
}

// Look up a fn's RICH return type + effects from /api/types when
// available — that's the structural shape (records, lists,
// refinements) that the type-checker actually uses, plus the
// computed effect set. Falls back to the flat `return-type` column
// for fns the registry hasn't snapshot'd yet.
function fnRichInfo(f) {
  const rich = (typeof richTypeEntryOf === 'function')
               ? richTypeEntryOf(f) : null;
  return {
    return: (rich && rich.return != null) ? rich.return : (f['return-type'] || null),
    effects: (rich && Array.isArray(rich.effects)) ? rich.effects : [],
  };
}
