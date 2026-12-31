// Compare mode — GHOST SUBTREES (UX-v4). When an arg is bound to a
// DIFFERENT fn on the compared branch (a replaced ref: `a → foo` here,
// `a → bar` there), the canvas shows the other side too: the compared
// branch's `bar`, with what it composes, drawn beside the card as a
// dashed, dimmed cluster — so "this branch of the graph was swapped for
// that one" reads as a picture, not as a label in a tooltip.
//
// A ghost is a diff artifact, not a card: it is read-only, built from
// the compared branch's `?scope=subtree` entities (fetched with an
// explicit `X-Graphden-Branch`) and laid out by this module as a
// column — root first, then the refs it binds, breadth-first, capped —
// rather than through the layout API, so it never competes with the
// real layout for space and never needs the full overlay machinery.
// Positioned in GRAPH coordinates inside the transformed graph layer,
// so it pans and zooms with everything else; re-anchored on every
// geometry sync (`gdDiffGhostsSync`) so a tween or a drag carries it.
//
// Exposes `gdDiffGhostsRender(container)` (called at the end of
// `createNodeOverlays`), `gdDiffGhostsSync()`, and the two invalidations
// compare mode calls: `gdDiffGhostsReset()` on enter / exit (drops the
// clusters AND the subtree cache), including after a comparison refresh.
// `gdDiffGhostsDropCache()` is available for a cache-only invalidation.

const GD_GHOST_MAX_CARDS = 8;
const GD_GHOST_MAX_ROWS = 6;
const GD_GHOST_GAP_Y = 36;
const GD_GHOST_CARD_W = 200;
// subtree fetches, keyed `branch|fn-id` → Promise<lookups-like|null>.
// Only successes stay: a failed read is evicted so the next render
// retries instead of showing no ghost until reload.
const _gdGhostCache = new Map();
// live clusters: {el, link, anchorId, rootId}
let _gdGhosts = [];
let _gdGhostEpoch = 0;

// The compared branch's subtree under `fnId`, indexed like `lookups`.
function gdDiffGhostSubtree(branch, fnId) {
  const key = branch + '|' + fnId;
  if (_gdGhostCache.has(key)) return _gdGhostCache.get(key);
  const p = (async () => {
    try {
      const r = await fetch(
        API.api_graph_entities + '?scope=subtree&root-id=' + encodeURIComponent(fnId),
        // Explicit branch header — the fetch wrap (editor-branch-context.js)
        // keeps it and attaches the bearer.
        { headers: { [BRANCH_HEADER]: branch } });
      if (!r.ok) return null;
      const sub = await r.json();
      if (!sub || !Array.isArray(sub.fns)) return null;
      return (typeof buildLookups === 'function') ? buildLookups(sub) : null;
    } catch (_) { return null; }
  })();
  _gdGhostCache.set(key, p);
  p.then((lk) => { if (!lk && _gdGhostCache.get(key) === p) _gdGhostCache.delete(key); });
  return p;
}

function _gdGhostValue(lk, b) {
  if (b['ref-fn-id']) {
    const t = lk.fnMap.get(b['ref-fn-id']);
    return { ref: b['ref-fn-id'], text: '→ ' + (t?.name ? ':' + t.name : '#' + String(b['ref-fn-id']).slice(0, 8)) };
  }
  const items = lk.itemsByBinding?.get(b.id);
  if (items?.length) {
    return { text: '[' + items.length + ' item' + (items.length === 1 ? '' : 's') + ']' };
  }
  if (b.value !== undefined && b.value !== null) {
    let v;
    try { v = typeof b.value === 'string' ? b.value : JSON.stringify(b.value); }
    catch (_) { v = String(b.value); }
    return { text: v.length > 28 ? v.slice(0, 27) + '…' : v };
  }
  return { text: '∅' };
}

// Cards of the ghost: root + the fns it refs, breadth-first, capped.
function _gdGhostPlan(lk, rootId) {
  const cards = [];
  const seen = new Set([rootId]);
  const queue = [rootId];
  while (queue.length && cards.length < GD_GHOST_MAX_CARDS) {
    const id = queue.shift();
    const fn = lk.fnMap.get(id);
    if (!fn) continue;
    const rows = [];
    const refs = [];
    for (const b of (lk.bindingsByFn.get(id) || [])) {
      const slot = lk.slotMap.get(b['slot-id']);
      const v = _gdGhostValue(lk, b);
      rows.push({ name: slot?.name || '?', text: v.text, ref: v.ref || null });
      if (v.ref && !seen.has(v.ref)) { seen.add(v.ref); refs.push(v.ref); }
      for (const it of (lk.itemsByBinding?.get(b.id) || [])) {
        if (it['ref-fn-id'] && !seen.has(it['ref-fn-id'])) {
          seen.add(it['ref-fn-id']); refs.push(it['ref-fn-id']);
        }
      }
    }
    const parents = (fn['parent-ids'] || [])
      .map((pid) => lk.fnMap.get(pid)?.name).filter(Boolean);
    cards.push({ id, name: fn.name || '(anonymous)', parents, rows, refs });
    queue.push(...refs);
  }
  return cards;
}

function _gdGhostCardEl(card, branch, isRoot) {
  const el = document.createElement('div');
  el.className = 'gd-ghost-card' + (isRoot ? ' gd-ghost-root' : '');
  el.dataset.ghostFnId = card.id;
  const head = document.createElement('div');
  head.className = 'gd-ghost-card-head';
  head.textContent = ':' + card.name;
  head.title = 'On "' + branch + '": :' + card.name
    + (card.parents.length ? ' ← ' + card.parents.map((n) => ':' + n).join(', ') : '');
  el.appendChild(head);
  if (card.parents.length) {
    const p = document.createElement('div');
    p.className = 'gd-ghost-card-parents';
    p.textContent = '← ' + card.parents.map((n) => ':' + n).join(', ');
    el.appendChild(p);
  }
  card.rows.slice(0, GD_GHOST_MAX_ROWS).forEach((r) => {
    const row = document.createElement('div');
    row.className = 'gd-ghost-row' + (r.ref ? ' gd-ghost-row-ref' : '');
    const k = document.createElement('span');
    k.className = 'gd-ghost-row-k';
    k.textContent = r.name;
    const v = document.createElement('span');
    v.className = 'gd-ghost-row-v';
    v.textContent = r.text;
    row.appendChild(k);
    row.appendChild(v);
    el.appendChild(row);
  });
  if (card.rows.length > GD_GHOST_MAX_ROWS) {
    const more = document.createElement('div');
    more.className = 'gd-ghost-row gd-ghost-more';
    more.textContent = '+' + (card.rows.length - GD_GHOST_MAX_ROWS) + ' more';
    el.appendChild(more);
  }
  return el;
}

// Build one cluster element for `rootId` on `branch`; `slotName` is the
// arg whose "there" side this is.
function _gdGhostClusterEl(lk, rootId, branch, slotName, anchorId) {
  const cards = _gdGhostPlan(lk, rootId);
  if (!cards.length) return null;
  const el = document.createElement('div');
  el.className = 'gd-ghost-cluster';
  el.dataset.anchorId = anchorId;
  el.dataset.ghostRoot = rootId;
  el.style.width = GD_GHOST_CARD_W + 'px';
  const head = document.createElement('button');
  head.type = 'button';
  head.className = 'gd-ghost-head';
  head.textContent = '◌ ' + slotName + ' there → :' + cards[0].name;
  head.title = 'On "' + branch + '" this arg points at :' + cards[0].name
    + ' — the compared branch’s subtree, read-only. Click to fold / unfold.';
  head.setAttribute('aria-expanded', 'true');
  head.addEventListener('mousedown', (e) => e.stopPropagation());
  head.addEventListener('click', (e) => {
    e.stopPropagation();
    const folded = el.classList.toggle('gd-ghost-folded');
    head.setAttribute('aria-expanded', String(!folded));
    gdDiffGhostsSync();
  });
  el.appendChild(head);
  const body = document.createElement('div');
  body.className = 'gd-ghost-body';
  cards.forEach((c, i) => { body.appendChild(_gdGhostCardEl(c, branch, i === 0)); });
  if (cards.length === GD_GHOST_MAX_CARDS) {
    const more = document.createElement('div');
    more.className = 'gd-ghost-row gd-ghost-more';
    more.textContent = '… deeper refs not drawn';
    body.appendChild(more);
  }
  el.appendChild(body);
  // Big clusters start folded: the chip says what it is, one click opens it.
  if (cards.length > 4) {
    el.classList.add('gd-ghost-folded');
    head.setAttribute('aria-expanded', 'false');
  }
  return el;
}

function _gdGhostLinkEl() {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('class', 'gd-ghost-link');
  svg.style.position = 'absolute';
  svg.style.overflow = 'visible';
  svg.style.pointerEvents = 'none';
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  svg.appendChild(path);
  return svg;
}

// Literal text and presence come from the same authorized diff snapshot.
function _gdGhostLiteralEl(want, branch) {
  if (!want.literal || !want.entityId || want.entityId !== want.bindingId) return null;
  const el = document.createElement('div');
  el.className = 'gd-ghost-cluster gd-ghost-literal';
  Object.assign(el.dataset, {anchorId: want.anchorId, entityId: want.entityId,
    fnId: want.fnId, slotId: want.slotId, bindingId: want.bindingId, branch});
  el.style.width = GD_GHOST_CARD_W + 'px';
  el.setAttribute('role', 'group');
  el.setAttribute('aria-label', 'Replacement literal on "' + branch + '", read-only: ' + want.text);
  const label = document.createElement('div');
  label.className = 'gd-ghost-literal-label';
  label.textContent = want.slot + ' · ' + branch + ' · read-only';
  const value = document.createElement('div');
  value.className = 'gd-ghost-literal-value';
  value.textContent = want.text;
  value.title = want.text;
  el.appendChild(label);
  el.appendChild(value);
  return el;
}

function _gdGhostReplacementLabel(link) {
  const text = document.createElementNS('http://www.w3.org/2000/svg', 'text');
  text.setAttribute('class', 'gd-ghost-replacement-label');
  text.textContent = 'replacement';
  link.appendChild(text);
}

// Anchor geometry in graph coords.
function _gdGhostAnchorBox(anchorId) {
  const n = gv.node(anchorId);
  if (!n) return null;
  const pos = n.position();
  const w = n.width();
  const h = n.height();
  return { x: pos.x - w / 2, y: pos.y - h / 2, w, h,
           right: pos.x + w / 2, bottom: pos.y + h / 2, cx: pos.x, cy: pos.y };
}

// ABOVE the anchor, left-aligned: a card's own args always hang to its
// RIGHT and the grid's next row sits BELOW, so above is the side that is
// free of the real graph's own wiring. The cluster's height is measured
// from the DOM (inside the scaled layer `offsetHeight` is graph units).
function _gdGhostPlace(g) {
  const box = _gdGhostAnchorBox(g.anchorId);
  if (!box) { g.el.hidden = true; g.link.hidden = true; return; }
  g.el.hidden = false;
  g.link.hidden = false;
  const h = g.el.offsetHeight || 40;
  const x = box.x + (g.offset || 0);
  const y = box.y - GD_GHOST_GAP_Y - h;
  g.el.style.left = x + 'px';
  g.el.style.top = y + 'px';
  // dashed riser from the anchor's top edge up to the cluster's bottom
  const x0 = box.x + Math.min(box.w, GD_GHOST_CARD_W) / 2;
  const x1 = x0 + (g.offset || 0);
  g.link.style.left = '0px';
  g.link.style.top = '0px';
  g.link.firstChild.setAttribute('d',
    'M' + x0 + ',' + box.y + ' L' + x1 + ',' + (y + h));
  const label = g.link.querySelector('.gd-ghost-replacement-label');
  if (label) {
    label.setAttribute('x', (x0 + x1) / 2 + 5);
    label.setAttribute('y', box.y - GD_GHOST_GAP_Y / 2);
  }
}

function gdDiffGhostsSync() {
  for (const g of _gdGhosts) _gdGhostPlace(g);
}

function gdDiffGhostsClear() {
  for (const g of _gdGhosts) { g.el.remove(); g.link.remove(); }
  _gdGhosts = [];
}

function gdDiffGhostsDropCache() {
  _gdGhostCache.clear();
}

function gdDiffGhostsReset() {
  gdDiffGhostsClear();
  gdDiffGhostsDropCache();
  // An in-flight render's promises land into a stale epoch and draw nothing.
  _gdGhostEpoch += 1;
}

// A structured literal need not have its own layout node. Keep the
// occurrence on the visible owner row, including expanded ancestors.
// Read both display values exclusively from the authorized diff.
function gdDiffMarkInputs(row, anchorId, fnId) {
  if (!anchorId || typeof gdDiffModeActive !== 'function' || !gdDiffModeActive()) return;
  for (const [slot, detail] of Object.entries(gdDiffSlotDetails(fnId) || {})) {
    const change = gdDiffLiteralChange(detail);
    if (!change) continue;
    const mark = document.createElement('span');
    mark.className = 'fn-diff-was gd-diff-input-literal arg-overlay-diff-focus';
    mark.textContent = (detail.label || change.field) + ': ' + gdDiffShort(change.target);
    Object.assign(mark.dataset, {anchorId, fnId, slot});
    row.appendChild(mark);
  }
}

// Which (anchor node, there-ref, slot) triples the current graph asks
// for: value / placeholder arg nodes carry the owning fn + slot; a ref
// bound HERE is an edge to a card, anchored on that card.
function _gdGhostWants(container) {
  if (typeof gdDiffModeActive !== 'function' || !gdDiffModeActive()) return [];
  if (typeof gdDiffArgDetails !== 'function' || typeof argRowFromNode !== 'function') return [];
  const wants = [];
  const seen = new Set();
  const consider = (arg, anchorId) => {
    if (!arg?.['fn-id'] || !arg['slot-id'] || !anchorId) return;
    const d = gdDiffArgDetails(arg);
    const literal = typeof gdDiffLiteralChange === 'function' ? gdDiffLiteralChange(d) : null;
    if (!literal && (!d?.sourceRef || d.sourceRef === d.targetRef)) return;
    const key = arg['fn-id'] + '|' + arg['slot-id'] + '|' + anchorId;
    if (seen.has(key)) return;
    seen.add(key);
    const slot = arg.name;
    wants.push({ fnId: arg['fn-id'], slot, anchorId, ref: d.sourceRef,
      ...(literal ? {literal: true, entityId: d.entityId, bindingId: d.bindingId,
        slotId: arg['slot-id'], text: literal.source} : {}) });
  };
  for (const n of gv.nodes()) {
    if (n.data('type') === 'fn' && !n.data('isPlaceholder')) continue;
    const arg = argRowFromNode(n.data());
    consider(arg, n.id());
  }
  for (const e of gv.edges()) {
    const name = e.data('argName');
    const t = e.target();
    if (!name || !t || t.data('type') !== 'fn' || t.data('isPlaceholder')) continue;
    consider(argRowFromNode(e.data()), t.id());
  }
  for (const mark of container?.querySelectorAll('.gd-diff-input-literal') || []) {
    const {fnId, slot, anchorId} = mark.dataset;
    const detail = gdDiffSlotDetails(fnId)?.[slot];
    if (gdDiffLiteralChange(detail)) {
      consider({'fn-id': fnId, 'slot-id': slot, name: detail.label}, anchorId);
    }
  }
  return wants;
}

function gdDiffGhostsRender(container) {
  gdDiffGhostsClear();
  const epoch = ++_gdGhostEpoch;
  const wants = _gdGhostWants(container);
  if (!wants.length) return;
  const branch = gdDiffModeBranch();
  const host = container || (typeof getGraphLayer === 'function' ? getGraphLayer() : null);
  if (!host) return;
  const offsets = new Map();
  for (const w of wants) {
    const offset = offsets.get(w.anchorId) || 0;
    offsets.set(w.anchorId, offset + GD_GHOST_CARD_W + 16);
    const subtree = w.literal ? Promise.resolve(null) : gdDiffGhostSubtree(branch, w.ref);
    subtree.then((lk) => {
      if (epoch !== _gdGhostEpoch || (!w.literal && !lk)) return;
      if (!gv.node(w.anchorId)) return;
      const el = w.literal ? _gdGhostLiteralEl(w, branch)
        : _gdGhostClusterEl(lk, w.ref, branch, w.slot, w.anchorId);
      if (!el) return;
      const link = _gdGhostLinkEl();
      if (w.literal) {
        link.classList.add('gd-ghost-literal-link');
        _gdGhostReplacementLabel(link);
      }
      host.appendChild(link);
      host.appendChild(el);
      const g = { el, link, offset, anchorId: w.anchorId, rootId: w.ref };
      _gdGhosts.push(g);
      _gdGhostPlace(g);
    });
  }
}

window.gdDiffGhostsRender = gdDiffGhostsRender;
window.gdDiffGhostsClear = gdDiffGhostsClear;
window.gdDiffGhostsReset = gdDiffGhostsReset;
window.gdDiffGhostsDropCache = gdDiffGhostsDropCache;
window.gdDiffGhostsSync = gdDiffGhostsSync;
window.gdDiffGhostSubtree = gdDiffGhostSubtree;
