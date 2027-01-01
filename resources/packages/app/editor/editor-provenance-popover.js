// Shared dialog for server-rendered type diagnostics. Occupied structured
// inputs expose their checked type. Legacy slot badges expose narrowing
// tiers, and return-type badges explain the applied rule.

let provenancePopoverEl = null;
let provenancePopoverAnchor = null;
// Request token — same contract as editor-mismatch-explainer.js: every open,
// close and Escape bumps it, and a response carrying an older one is dropped
// instead of opening the popover after the reader moved on.
let _provenanceReq = 0;
// The request still in flight, by what it asks for: a repeat click on the
// same badge joins it instead of superseding it (a burst of clicks on a slow
// answer would otherwise drop every answer but one that never comes).
let _provenancePending = null;   // {key, req}
function _provenanceBegin(key) {
  if (_provenancePending?.key === key && _provenancePending.req === _provenanceReq) return null;
  const req = ++_provenanceReq;
  _provenancePending = { key, req };
  return req;
}
function _provenanceLive(req) {
  if (_provenancePending?.req === req) _provenancePending = null;
  return req === _provenanceReq;
}
document.addEventListener('keydown', (e) => { if (e.key === 'Escape') _provenanceReq += 1; }, true);

function ensureProvenancePopoverEl() {
  if (provenancePopoverEl) return provenancePopoverEl;
  const el = document.createElement('div');
  el.className = 'provenance-popover';
  el.setAttribute('role', 'dialog');
  document.body.appendChild(el);
  provenancePopoverEl = el;
  return el;
}

function provenancePopoverVisible() {
  return !!provenancePopoverEl
         && provenancePopoverEl.classList.contains('visible');
}

// Re-locate a provenance trigger in the CURRENT DOM by its stable
// identifiers. Overlay rebuilds replace badge nodes wholesale, so any
// aria write must target the live node, not the one we captured.
function locateLiveProvenanceAnchor(anchorEl) {
  if (anchorEl && document.body.contains(anchorEl)) return anchorEl;
  const bid = anchorEl?.getAttribute?.('data-binding-id');
  const iid = anchorEl?.getAttribute?.('data-item-id');
  if (!bid) return anchorEl;
  const sel = iid
    ? `.arg-type-provenance[data-binding-id="${bid}"][data-item-id="${iid}"]`
    : `.arg-type-provenance[data-binding-id="${bid}"]:not([data-item-id])`;
  return document.querySelector(sel) || anchorEl;
}

// Badge factories (editor-overlay-arg.js, edge-label) call this when
// (re)creating a trigger: an overlay rebuild AFTER the popover opened
// replaces the badge with a fresh node whose factory default is
// aria-expanded="false" — the popover is still open, so the fresh node
// must be born "true" or the disclosure state silently desyncs (caught
// by edit-type-chip-expand.test.js under host load, where the rebuild
// reliably lands inside the open window).
function isProvenanceOpenFor(bindingId, itemId) {
  if (!provenancePopoverVisible() || !provenancePopoverAnchor) return false;
  const bid = provenancePopoverAnchor.getAttribute?.('data-binding-id');
  if (!bid || String(bindingId) !== bid) return false;
  const iid = provenancePopoverAnchor.getAttribute?.('data-item-id') || null;
  return (itemId ? String(itemId) : null) === iid;
}

function hideProvenancePopover() {
  _provenanceReq += 1;
  if (!provenancePopoverEl) return;
  provenancePopoverEl.classList.remove('visible');
  provenancePopoverEl.style.display = 'none';
  // Sync `aria-expanded` on the trigger that opened the popover so
  // screen readers see the disclosure flip back to closed. Both
  // provenance triggers (arg-type-provenance, return-type-strip-
  // provenance) start at "false" when rendered and we set "true"
  // when opening from them — undo that here. Re-locate first: the
  // overlay may have rebuilt since open, and flipping the attribute
  // on a detached node would leave the LIVE badge claiming "open".
  if (provenancePopoverAnchor) {
    const live = locateLiveProvenanceAnchor(provenancePopoverAnchor);
    try {
      live.setAttribute('aria-expanded', 'false');
    } catch (_) {}
  }
  provenancePopoverAnchor = null;
}


// Reposition + state-sync helper shared by both show* entry points.
// Before swapping the tracked anchor:
//   - the PREVIOUS anchor (if any) needs aria-expanded="false" so a
//     stale trigger doesn't keep claiming "I'm open"
//   - the NEW anchor gets aria-expanded="true"
// Then we anchor-clamp + reveal.
//
// Re-locate the anchor in the current DOM by `data-binding-id`
// (+ optional `data-item-id`) before flipping aria-expanded — the
// async `/partials/provenance` fetch in `showProvenancePopover` is
// slow enough that the overlay manager can rebuild and replace the
// originally-clicked badge with an equivalent one carrying the same
// binding identifier. Setting the attribute on the detached badge is
// a no-op; finding the live one keeps the disclosure state correct.
function attachAndShow(anchorEl) {
  const liveAnchor = locateLiveProvenanceAnchor(anchorEl);
  if (provenancePopoverAnchor && provenancePopoverAnchor !== liveAnchor) {
    try {
      provenancePopoverAnchor.setAttribute('aria-expanded', 'false');
    } catch (_) {}
  }
  try {
    liveAnchor.setAttribute('aria-expanded', 'true');
  } catch (_) {}
  provenancePopoverEl.classList.add('visible');
  anchorBelowClamped(provenancePopoverEl, liveAnchor);
  provenancePopoverAnchor = liveAnchor;
}


// Fetch server-rendered popover and bind interactive surfaces. Steps
// 1-3 of the migration complete — header / Resolved-via / Allowed-
// values / Slot-effect-bound sections all ship from the partial.
// JS only attaches click handlers to `[data-explainer-close]` +
// `a[data-fn-id]`.
async function showProvenancePopover(arg, anchorEl, structured) {
  if (!arg || !anchorEl) return;
  const bindingId = arg['binding-id'];
  const itemId = arg['item-id'];
  // Server partial requires a binding to read from DB. Skip when
  // there's no binding-id (matches the original `!prov?.winner` bail).
  if (!bindingId) return;
  if (structured && (!structured.fnId || !arg['version-id'] || !structured.isCurrent())) return;
  const params = new URLSearchParams(structured
    ? { 'fn-id': structured.fnId, 'input-binding-id': bindingId, 'version-id': arg['version-id'] }
    : { 'binding-id': bindingId });
  if (!structured && itemId) params.set('item-id', itemId);
  if (structured && provenancePopoverVisible()) hideProvenancePopover();
  const req = _provenanceBegin('slot|' + params.toString());
  if (req == null) return;   // that very answer is already on its way
  let html;
  try {
    const r = await authFetch('/partials/provenance?' + params.toString());
    html = r.ok ? await r.text() : null;
  } catch (_) {
    html = null;
  }
  if (!_provenanceLive(req) || html == null) return;   // dismissed / superseded / failed
  if (structured && (!structured.isCurrent() || !document.body.contains(anchorEl))) return;
  const probe = document.createElement('div');
  probe.innerHTML = html;
  if (!probe.querySelector(structured ? '[data-checked-input-type]' : '.type-inline-resolution-tier')) return;

  const el = ensureProvenancePopoverEl();
  el.setAttribute('aria-label', structured ? 'Checked input type' : 'Type narrowing provenance');
  el.innerHTML = html;
  bindExplainerCloseAndFnLinks(el, hideProvenancePopover); // editor-mismatch-explainer.js
  attachAndShow(anchorEl);
}


// Use only the selected subtree's checked facts. No secondary read
// can replace the type while the user is inspecting its origin.
function beginInputProvenance(title) {
  hideProvenancePopover();
  const el = ensureProvenancePopoverEl();
  el.replaceChildren();
  el.setAttribute('aria-label', title);
  const add = (parent, tag, className, text) => {
    const node = document.createElement(tag);
    node.className = className;
    node.textContent = text;
    parent.appendChild(node);
    return node;
  };
  const header = add(el, 'div', 'provenance-popover-header', '');
  add(header, 'span', 'provenance-popover-title', title);
  const close = add(header, 'button', 'provenance-popover-close', '×');
  close.type = 'button';
  close.setAttribute('aria-label', 'Close');
  close.onclick = hideProvenancePopover;
  return {el, add};
}

function showInputTypeOrigin(anchor, owner, parent, field) {
  const {el, add} = beginInputProvenance('Type narrowing');
  const current = add(el, 'div', 'type-inline-resolution-row type-inline-resolution-active',
    ['Binding type-override', owner.name, field['type-origin']['override-name'], formatTypeHint(field.type)]
      .filter(Boolean).join(' · '));
  current.setAttribute('aria-current', 'true');
  const base = add(el, 'div', 'type-inline-resolution-row',
    'Slot declaration · ' + formatTypeHint(field['type-origin'].type));
  const link = add(base, 'a', 'type-inline-resolution-link', parent.name);
  link.href = '#fn:' + parent.id;
  link.dataset.fnId = parent.id;
  bindExplainerCloseAndFnLinks(el, hideProvenancePopover);
  attachAndShow(anchor);
}

// A checked structured rule travels with the active subtree. The
// server partial handles registry-backed cards by function identity.
async function showReturnTypeRulePopover(fnId, anchorEl, rule) {
  if (!fnId || !anchorEl) return;
  if (rule) {
    if (!anchorEl.isConnected || window.gdStructuredInputFor?.(fnId)?.['return-rule'] !== rule) return;
    const {el, add} = beginInputProvenance('Type rule');
    add(el, 'div', 'provenance-popover-intro', 'Return type computed by :' + rule.owner);
    const record = rule.result && typeof rule.result === 'object' && !Array.isArray(rule.result);
    add(el, 'div', 'provenance-popover-narrative',
      (record ? 'Result fields · ' : 'Result · ') + formatTypeHint(rule.result));
    add(el, 'strong', 'type-inline-resolution-tier', 'Inputs');
    for (const input of rule.inputs) {
      add(el, 'div', 'type-inline-resolution-row', input.name + ' · ' + formatTypeHint(input.type));
    }
    attachAndShow(anchorEl);
    return;
  }
  const req = _provenanceBegin('rule|' + fnId);
  if (req == null) return;
  let html;
  try {
    const r = await authFetch('/partials/return-type-rule?fn-id='
                              + encodeURIComponent(fnId));
    html = r.ok ? await r.text() : null;
  } catch (_) {
    html = null;
  }
  if (!_provenanceLive(req) || html == null) return;   // dismissed / superseded / failed
  // The partial renders the intro only when a rule-owning ancestor
  // exists — a header-only response means nothing to show.
  const probe = document.createElement('div');
  probe.innerHTML = html;
  if (!probe.querySelector('.provenance-popover-intro')) return;

  const el = ensureProvenancePopoverEl();
  el.setAttribute('aria-label', 'Type rule');
  el.innerHTML = html;
  bindExplainerCloseAndFnLinks(el, hideProvenancePopover); // editor-mismatch-explainer.js
  attachAndShow(anchorEl);
}

installPopoverDismiss({
  getEl: () => provenancePopoverEl,
  getAnchor: () => provenancePopoverAnchor,
  isVisible: provenancePopoverVisible,
  onDismiss: hideProvenancePopover,
  // Through locateLiveProvenanceAnchor: the overlay this popover was
  // opened from is rebuilt while it is open, and the remembered node is
  // detached by then — focusing it would drop focus on the document.
  getReturnFocus: () => locateLiveProvenanceAnchor(provenancePopoverAnchor),
});

window.showProvenancePopover = showProvenancePopover;
window.showReturnTypeRulePopover = showReturnTypeRulePopover;
window.hideProvenancePopover = hideProvenancePopover;
