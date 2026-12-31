// Editor Edit Modes — inline edit popovers for the graph editor.
//
// Inline edit flows share one singleton popover skeleton
// (`openInlineEditPopover`) and a small set of state-patching helpers
// (`patchFnFieldInState`) that don't escape this file.
//
// Globals consumed: authFetch/authMutate (editor-auth.js),
// fetchValueForm/renderValueForm/collectFormValue (editor-value-form.js
// + web/runtime), expectedSlotType/validateLiteralAgainstType
// (editor-literal-types.js), openFnPicker (editor-fn-picker.js),
// initGraph/renderGraph. fn-level and type-level modes live in
// editor-edit-modes-fn.js / editor-edit-modes-type.js.
//
// The sequence-item modes (chooser, append / insert,
// move, remove) are editor-edit-modes-seq.js, loaded right after this file.

// ============================================================================
// INLINE EDIT POPOVERS — arg-value, arg-rename, fn-rename, fn-return-type
// ============================================================================
//
// All four edits share the same singleton-popover skeleton: a small
// floating panel anchored below the click target with a single
// control (input or select) + Save/Cancel. Closed by Save (success),
// Cancel, Esc, or pointerdown outside.
//
// `openInlineEditPopover` builds the skeleton; the four `enter*EditMode`
// functions just feed it a control factory + save handler.

// graph-first-exception: inline edit popovers are keystroke-latency
// surfaces (live validation while typing, literal-vs-ref chooser) — the
// server sees the SUBMITTED value, not the editing state (secret mode
// must not stream keystrokes); server-owned forms mount via /api/value-form.
let inlineEditEl = null;
let inlineEditOutsideHandler = null;
// The row/chip the editor was opened from, so dismissing hands the keyboard
// back to it rather than dropping focus on the document.
let inlineEditAnchor = null;
let inlineEditClosed = null;
let stopInlineEditAnchorObservation = null;

// Installed once — reads the live element, inert while closed.
installTabTrap({
  getEl: () => inlineEditEl,
  isVisible: () => !!inlineEditEl,
});

// Escape closes the open popover from ANYWHERE — Cancel / Save, a seal
// checkbox, a radio the mode built, or with focus still on <body> while a
// server-rendered form loads — not only from its first control. Consumed,
// so a running tour does not read it as "end the lesson". Document-level
// and registered at load, so the tour's own listener sees the preventDefault.
document.addEventListener('keydown', (e) => {
  if (e.key !== 'Escape' || !inlineEditEl || e.defaultPrevented) return;
  // A popover stacked on top of this one (the fn picker, and the namespace
  // picker, which reuses its class) closes first.
  if (document.querySelector('.fn-picker-popover')) return;
  e.preventDefault();
  closeInlineEdit();
});

function closeInlineEdit({restoreFocus = false} = {}) {
  stopInlineEditAnchorObservation?.();
  stopInlineEditAnchorObservation = null;
  if (inlineEditOutsideHandler) {
    document.removeEventListener('pointerdown', inlineEditOutsideHandler);
    inlineEditOutsideHandler = null;
  }
  if (inlineEditEl) {
    const el = inlineEditEl;
    const anchor = inlineEditAnchor;
    const closed = inlineEditClosed;
    const hadFocus = restoreFocus || el.contains(document.activeElement);
    inlineEditEl = null;
    inlineEditAnchor = null;
    inlineEditClosed = null;
    // A code-typed value form is CodeMirror-enhanced; its view holds
    // document observers that outlive the removed node unless destroyed.
    try { closed?.(); }
    finally {
      window.gdCode?.destroyWithin?.(el);
      el.remove();
      if (hadFocus) returnFocusTo(anchor);
    }
  }
}

// `opts`: {anchorEl, makeControl(rootEl) → control, doSave(control) → bool|Promise<bool>, onSaved?, onClosed?}
// `onClosed` releases caller-owned passive renderers before the DOM is removed.
// `makeControl` builds the focusable element (input/select) and appends
// it inside rootEl. It must return that element so the skeleton can
// focus it and listen for Enter/Escape.
function openInlineEditPopover(opts) {
  closeInlineEdit();
  inlineEditAnchor = opts?.anchorEl || null;

  const el = document.createElement('div');
  el.className = 'arg-value-edit-popover';
  // Screen-reader semantics — every popover is a small modal-like
  // dialog. Caller provides `ariaLabel` describing the action
  // ("Edit value", "Rename", "Change type", …); Esc + outside-
  // click + Cancel all dismiss.
  el.setAttribute('role', 'dialog');
  el.setAttribute('aria-modal', 'false');
  el.setAttribute('aria-label', opts.ariaLabel || 'Edit');
  // The control can grow after an asynchronous value-form response. The
  // shared anchor primitive keeps the full form reachable as its size and
  // the viewport change, including when the trigger sits near the bottom.

  const control = opts.makeControl(el);

  const errorEl = document.createElement('div');
  errorEl.className = 'arg-value-edit-error';
  errorEl.setAttribute('role', 'alert');
  errorEl.setAttribute('aria-live', 'polite');
  const clearSaveError = () => {
    errorEl.classList.remove('visible');
    errorEl.textContent = '';
  };
  el.addEventListener('input', clearSaveError);
  el.addEventListener('change', clearSaveError);

  const buttons = document.createElement('div');
  buttons.className = 'arg-value-edit-buttons';

  const cancel = document.createElement('button');
  cancel.type = 'button';
  cancel.className = 'arg-value-edit-btn arg-value-edit-btn-secondary';
  cancel.textContent = 'Cancel';
  cancel.addEventListener('click', closeInlineEdit);

  const save = document.createElement('button');
  save.type = 'button';
  save.className = 'arg-value-edit-btn';
  if (opts.saveDanger) save.classList.add('arg-value-edit-btn-danger');
  save.textContent = opts.saveLabel || 'Save';
  // A CHOOSER stage (bind literal | bind fn-ref) commits nothing — a
  // Save button there was inert and read as "something is missing"
  // (tutorial finding). `noSave` renders Cancel only.
  if (opts.noSave) save.style.display = 'none';
  const doSave = async () => {
    if (opts.noSave || inlineEditEl !== el || save.disabled) return;
    const hadFocus = el.contains(document.activeElement);
    save.disabled = true;
    cancel.disabled = true;
    errorEl.classList.remove('visible');
    // `doSave` may return a bare boolean (legacy edit modes) or a
    // `{ok, error}` result — the latter lets a save surface the
    // server's rejection reason instead of the generic message. A throw
    // (network drop) is a failed save too — it used to leave Save and
    // Cancel disabled with no message.
    let res;
    try {
      res = await opts.doSave(control, el);
    } catch (err) {
      res = { ok: false, error: 'Save failed: ' + (err?.message || 'network error') };
    }
    const ok = (res === true) || !!res?.ok;
    if (ok) {
      if (inlineEditEl === el) {
        // Disabling the focused submit button may have moved focus to body.
        closeInlineEdit({restoreFocus: hadFocus && document.activeElement === document.body});
      }
      if (typeof opts.onSaved === 'function') {
        try { await opts.onSaved(); }
        catch (error) {
          console.error('Post-save editor refresh failed', error);
          if (typeof gdToast === 'function') {
            gdToast('Saved, but the editor could not refresh. Reload to see the change.', 'error');
          }
        }
      }
    } else if (inlineEditEl === el) {
      save.disabled = false;
      cancel.disabled = false;
      errorEl.textContent = res?.error
        || 'Save failed — check that you’re signed in.';
      errorEl.classList.add('visible');
    }
  };
  save.addEventListener('click', doSave);
  // Optional Delete button — for popovers that want to expose a
  // "drop the underlying entity" action alongside Save/Cancel.
  // Floated left (margin-right: auto on the row's first child) so
  // it visually separates from the commit/dismiss pair without
  // needing a new row. Caller's `onDelete(control)` runs after the
  // popover closes — typical use is "DELETE the binding so the slot
  // reverts to a free-arg".
  if (typeof opts.onDelete === 'function') {
    const del = document.createElement('button');
    del.type = 'button';
    del.className = 'arg-value-edit-btn arg-value-edit-btn-danger';
    del.textContent = 'Delete';
    del.addEventListener('click', () => {
      const ctl = control;
      closeInlineEdit();
      opts.onDelete(ctl);
    });
    buttons.appendChild(del);
  }
  buttons.appendChild(cancel);
  buttons.appendChild(save);

  el.appendChild(errorEl);
  el.appendChild(buttons);
  document.body.appendChild(el);
  inlineEditEl = el;
  inlineEditClosed = typeof opts.onClosed === 'function' ? opts.onClosed : null;
  const place = () => anchorBelowClamped(el, opts.anchorEl,
    {constrainHeight: true, display: 'flex'});
  place();
  stopInlineEditAnchorObservation = observePopoverAnchor(el, opts.anchorEl,
    place, typeof onViewportChanged === 'function' ? onViewportChanged : undefined);

  setTimeout(() => {
    if (inlineEditEl !== el) return;
    if (control && typeof control.focus === 'function') control.focus();
    if (control && typeof control.select === 'function') {
      try { control.select(); } catch (_) {}
    }
  }, 0);

  // A native select owns Enter while opening or confirming a choice.
  if (control && control.tagName !== 'SELECT') {
    control.addEventListener('keydown', (e) => {
      if (e.key === 'Enter')  { e.preventDefault(); doSave(); }
    });
  }
  // A control that cannot take focus (a server-rendered form still loading,
  // a plain div) leaves focus on <body>: put it on the first focusable
  // thing inside instead, so Escape / Tab land in the dialog.
  setTimeout(() => {
    if (inlineEditEl === el && !el.contains(document.activeElement)
        && typeof focusIntoDialog === 'function') focusIntoDialog(el);
  }, 0);

  inlineEditOutsideHandler = (e) => {
    if (!el.contains(e.target) && !pointerEventInTour(e)) closeInlineEdit();
  };
  const outsideHandler = inlineEditOutsideHandler;
  setTimeout(() => {
    if (inlineEditEl === el) document.addEventListener('pointerdown', outsideHandler);
  }, 0);
}

// --- arg-value edit (Phase 0) ---
//
// Type-validation helpers (expectedSlotType, classifyLiteralJS,
// refinementOK, primitiveSubtype, validateLiteralAgainstType,
// formatTypeHint, NUMERIC_SUPERS) live in editor-literal-types.js —
// loaded into the bundle before this file.

// The narrower types a WIDE slot (`:any` / `:jsonb`) can be edited — and
// narrowed to — from the literal editor. Kept to the primitives every
// deployment has; a refinement or record is what the chip's "Change
// type" popover (or a fn-def's `:refine`) is for.
const WIDE_SLOT_AS_CHOICES = [
  ['', 'auto (JSON or text)'], ['text', 'text'], ['int', 'int'], ['float', 'float'],
  ['bool', 'bool'], ['keyword', 'keyword'], ['jsonb', 'JSON'],
];

function isWideSlotType(expected) {
  return expected == null || expected === 'any' || expected === 'jsonb';
}

function enterArgValueEditMode(arg, anchorEl) {
  if (!arg) return;
  const expected = (typeof expectedSlotType === 'function')
                   ? expectedSlotType(arg) : null;
  // "as:" — on a wide slot the reader may say what the value IS (text,
  // int, …): the form becomes the typed control with its validation,
  // and Save narrows the binding to that type (`type-override-fn-id`),
  // so the slot stops being `any` at this use-site. The same narrowing
  // an fns.edn author writes as `:refine {slot {:type :text}}`; making a
  // typed child fn is for when the narrower interface is to be REUSED.
  // Not offered on a list item (items share the slot's type).
  let chosenAs = '';
  const offerAs = isWideSlotType(expected);
  openInlineEditPopover({
    anchorEl,
    ariaLabel: 'Edit arg value',
    makeControl(root) {
      // Hint line above the form — shown when the slot's expected
      // type is known.
      if (expected && typeof formatTypeHint === 'function') {
        const hint = document.createElement('div');
        hint.className = 'arg-value-edit-hint';
        const nominal = typeof namedRefinementPin === 'function' ? namedRefinementPin(arg) : null;
        hint.textContent = 'Expected: ' + (nominal || formatTypeHint(expected));
        hint.title = formatTypeHint(expected);
        root.appendChild(hint);
      }
      let asSelect = null;
      if (offerAs) {
        const asRow = document.createElement('label');
        asRow.className = 'extend-ns-row value-form-as-row';
        const cap = document.createElement('span');
        cap.className = 'extend-ns-cap';
        cap.textContent = 'as';
        asSelect = document.createElement('select');
        asSelect.className = 'extend-ns-select value-form-as-select';
        asSelect.setAttribute('aria-label', 'Edit this value as a narrower type — Save narrows the slot to it');
        asSelect.title = 'The slot takes anything. Pick what this value is: the form and its validation follow, and Save narrows the slot to that type here.';
        for (const [v, label] of WIDE_SLOT_AS_CHOICES) {
          const o = document.createElement('option');
          o.value = v;
          o.textContent = label;
          asSelect.appendChild(o);
        }
        asRow.appendChild(cap);
        asRow.appendChild(asSelect);
        root.appendChild(asRow);
      }
      // The form is fetched async, but `makeControl` must return a
      // control synchronously — so it returns a host div (with a
      // spinner) and fills it once /api/value-form responds.
      const host = document.createElement('div');
      host.className = 'value-form-host';
      host.tabIndex = -1;
      const loading = document.createElement('div');
      loading.className = 'value-form-loading';
      loading.textContent = 'Loading…';
      host.appendChild(loading);
      root.appendChild(host);

      const status = document.createElement('div');
      status.className = 'arg-value-edit-status';
      root.appendChild(status);

      // The backend resolves the slot type and serves the matching
      // control as hiccup. If the endpoint is unreachable, fall back
      // to a legacy single-line input so value-editing never breaks.
      // Re-run whenever the "as:" choice changes — the form for the
      // chosen type replaces the wide one, and the validator's
      // expected type follows the choice.
      let fetchSeq = 0;
      const load = () => {
        const seq = ++fetchSeq;
        window.gdCode?.destroyWithin?.(host);
        host.replaceChildren(loading);
        fetchValueForm(arg, chosenAs || undefined).then((payload) => {
          // The user may have dismissed the popover mid-fetch — `root`
          // is then detached from the document — or changed the choice.
          if (!root.isConnected || seq !== fetchSeq) return;
          if (!payload) {
            makeLegacyControl(host, arg, expected, status);
            return;
          }
          // Marker-typed slot (server-dispatched — the graph's
          // value-form registry mapped the slot's marker type to the
          // `secret-binding` widget; the editor knows no tag names):
          // a NEW binding routes to the path+value popover that writes
          // a resolver binding via POST /api/secret-bindings; an
          // EXISTING secret binding (resolver present) reopens as the
          // ROTATE form — path read-only, a new value — since editing
          // the stored path as text would re-point the binding without
          // touching the vault. A literal on a secret slot (auto-promote)
          // keeps the plain control.
          if (formWidgetName(payload.form) === 'secret-binding') {
            const bnd = arg['binding-id'] ? lookups?.bindingMap?.get(arg['binding-id']) : null;
            if (!arg['binding-id']) {
              enterSecretBindingEditMode(arg, anchorEl);
              return;
            }
            if (bnd?.['resolver-fn-id']) {
              enterSecretBindingEditMode(arg, anchorEl, { rotate: true, path: bnd.value });
              return;
            }
            makeLegacyControl(host, arg, expected, status);
            return;
          }
          renderValueForm(host, payload, { expected: chosenAs || expected, statusEl: status });
        });
      };
      if (asSelect) {
        asSelect.addEventListener('change', () => { chosenAs = asSelect.value; load(); });
        asSelect.addEventListener('keydown', (e) => { e.stopPropagation(); });
      }
      load();
      return host;
    },
    async doSave(control) {
      // "JSON" is the wide type itself — a parse choice, not a narrowing.
      return saveFormValue(arg, control, { as: (chosenAs && chosenAs !== 'jsonb') ? chosenAs : '' });
    },
    // Full refresh, not `renderGraph` — a value change alters binding/
    // item rows, leaving `lookups` stale. `loadGraphData` re-fetches the
    // index + subtree + rich-types (enough to reflect the value + any
    // inferred-type shift) WITHOUT `initGraph`'s value-kinds/services
    // re-fetch + graph re-render.
    onSaved() { return typeof loadGraphData === 'function' ? loadGraphData() : undefined; },
    // Delete drops the binding so the slot reverts to a free-arg
    // placeholder — the single inline path for switching a bound
    // literal to anything else.
    onDelete: arg['binding-id']
              ? () => { if (typeof deleteUseSiteBinding === 'function') deleteUseSiteBinding(arg); }
              : null
  });
}

// First `data-form-widget` attribute in a JSON-hiccup tree — the
// server-side value-form dispatch names the widget; the client only
// routes on it (no type-tag knowledge here).
function formWidgetName(node) {
  if (!Array.isArray(node)) return null;
  const attrs = node[1];
  if (attrs && typeof attrs === 'object' && !Array.isArray(attrs)
      && attrs['data-form-widget']) {
    return attrs['data-form-widget'];
  }
  for (let i = 1; i < node.length; i += 1) {
    const found = formWidgetName(node[i]);
    if (found) return found;
  }
  return null;
}

// Inline `:secret-path` form for a `[:secret T]`-typed slot. Two
// fields: vault path + initial value. Submit posts to
// /api/secret-bindings. Rotation addresses the existing binding only.
async function removeInlineSecret(arg, current) {
  if (!current() || !confirm('Remove the secret binding from this input?')) return;
  try {
    const result = await submitStructuredCommand({action: 'remove', 'fn-id': arg['fn-id'],
      'binding-id': arg['binding-id']}, arg['version-id'], current);
    if (!result.ok) throw new Error();
    await initGraph();
  } catch (_) {
    toast('Could not remove the secret binding. Refresh this function and try again.', 'error');
  }
}

function enterSecretBindingEditMode(arg, anchorEl, opts) {
  if (!arg) return;
  const rotate = !!opts?.rotate;
  openInlineEditPopover({
    anchorEl,
    ariaLabel: rotate ? 'Rotate secret' : 'Bind secret to slot',
    onDelete: rotate && arg['version-id'] && opts.isCurrent ? () => removeInlineSecret(arg, opts.isCurrent) : null,
    makeControl(root) {
      // Wrap in a div so `openInlineEditPopover`'s `control.focus()`,
      // `control.addEventListener('keydown', …)` calls work — they
      // expect an Element. The wrapper also lets `doSave` look up the
      // two inputs by `data-secret-field`.
      // graph-first-exception: the whole form is client-built by design —
      // the server must NOT see the vault path / secret value while the
      // user types (skill §6 security carve-out); its labels ride along
      // with the controls they caption.
      const wrap = document.createElement('div');
      wrap.className = 'arg-value-edit-secret-form';
      wrap.tabIndex = -1;
      if (rotate) wrap.classList.add('arg-value-edit-secret-form-rotate');
      const hint = document.createElement('div');
      hint.className = 'arg-value-edit-hint';
      hint.textContent = rotate
        ? 'Enter a new value for this OpenBao secret. The previous version is kept.'
        : 'Secret-typed slot — value goes to OpenBao at the path below.';
      wrap.appendChild(hint);
      const pathLbl = document.createElement('label');
      pathLbl.className = 'arg-value-edit-hint';
      pathLbl.textContent = 'Vault path';
      if (!rotate) wrap.appendChild(pathLbl);
      const pathInput = document.createElement('input');
      pathInput.type = 'text';
      pathInput.className = 'arg-value-edit-input';
      pathInput.placeholder = 'e.g. postgres/password';
      pathInput.dataset.secretField = 'path';
      if (!rotate) pathLbl.appendChild(pathInput);
      const valLbl = document.createElement('label');
      valLbl.className = 'arg-value-edit-hint';
      valLbl.textContent = rotate ? 'New value (never displayed again)' : 'Initial value (never displayed again)';
      wrap.appendChild(valLbl);
      const valInput = document.createElement('input');
      valInput.type = 'password';
      valInput.className = 'arg-value-edit-input';
      valInput.dataset.secretField = 'value';
      valInput.autocomplete = 'new-password';
      valLbl.appendChild(valInput);
      root.appendChild(wrap);
      setTimeout(() => { try { (rotate ? valInput : pathInput).focus(); } catch (_) {} }, 0);
      return wrap;
    },
    async doSave(wrap) {
      const pathInput = wrap.querySelector('[data-secret-field="path"]');
      const valInput = wrap.querySelector('[data-secret-field="value"]');
      const path = (pathInput?.value || '').trim();
      const value = valInput?.value || '';
      if (opts?.isCurrent && !opts.isCurrent()) return {ok: false, error: 'Refresh the selected function.'};
      if (!rotate && !path) return { ok: false, error: 'Vault path is required.' };
      if (!value) return { ok: false, error: rotate ? 'New value is required.' : 'Initial value is required.' };
      try {
        const r = rotate
          ? await authFetch(API.api_secret_bindings_binding_id(arg['binding-id']), {
              method: 'PUT',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({ value }),
            })
          : await authFetch(API.api_secret_bindings, {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({
                'fn-id': arg['fn-id'],
                'slot-id': arg['slot-id'],
                path,
                value,
              }),
            });
        if (r?.ok) {
          const body = await r.json().catch(() => null);
          if (body?.ok === false) return { ok: false, error: body.error || 'Save failed.' };
          return { ok: true };
        }
        return { ok: false, error: await responseError(r) };
      } catch (err) {
        console.error('value save fetch threw', err);
        return { ok: false, error: 'Save failed — network error.' };
      }
    },
    // A rotation changes nothing graphden draws; a new binding does.
    onSaved() { return !rotate && typeof initGraph === 'function' ? initGraph() : undefined; }
  });
}


// Legacy fallback control — a single text input, used ONLY when
// `/api/value-form` is unreachable. It carries the same `data-*`
// contract as a backend form-fn (`data-field-kind="any"` =
// smart-parse) so `saveFormValue` collects it through the identical
// path.
function makeLegacyControl(host, arg, expected, statusEl) {
  host.textContent = '';
  const input = document.createElement('input');
  input.type = 'text';
  input.className = 'arg-value-edit-input';
  input.setAttribute('data-form-field', '');
  input.setAttribute('data-field-kind', 'any');
  const v = arg.value;
  input.value = (typeof v === 'string') ? v
              : (v === null || v === undefined) ? ''
              : JSON.stringify(v);
  host.appendChild(input);
  try { input.focus(); input.select(); } catch (_) {}
  if (statusEl && expected && typeof installFormLiveValidation === 'function') {
    installFormLiveValidation(host, expected, statusEl);
  }
}

// Wrap the shared `extractResponseError` (editor-auth.js) with this
// module's mutation-specific 401 message + offline-network fallback.
// The shared helper uses the DOM parser so HTML entities decode
// correctly (vs the old regex strip).
async function responseError(r) {
  if (!r) return 'Save failed — network error.';
  return extractResponseError(r, {
    authExpired: 'Sign in to save this value.',
    fallback: 'Save failed (HTTP ' + r.status + ').',
  });
}

// A canvas gesture must identify one visible input on its owning function.
async function writeInputPolicy(arg, fields, path, undo, current) {
  const previous = arg.policy || {};
  const policy = {...previous};
  for (const [key, value] of Object.entries(fields)) {
    if (key === 'type' && value && typeof value === 'object') {
      delete policy['type-override-fn-id'];
      policy.type = value;
    } else if (key === 'type-override-fn-id' && value) policy[key] = value;
    else if (['terminal', 'required'].includes(key) && (value === 'true' || value === true)) policy[key] = true;
    else if (['terminal', 'required', 'type-override-fn-id'].includes(key) && (value === '' || value === false)) delete policy[key];
    else return {ok: false, error: 'Unsupported input constraint.'};
  }
  const command = {action: 'configure', 'fn-id': arg['fn-id'], path, previous, policy};
  const result = await submitStructuredCommand(command, null, current);
  if (result.committed) {
    // A structural proposal is interned on apply. Undo must compare the
    // persisted policy, including the returned type identity.
    const committed = result.policy ?? policy;
    arg.policy = committed;
    if (undo && typeof gdUndoRecord === 'function') gdUndoRecord({
      label: 'Configured ' + path.join('.'),
      async undo() {
        const restored = await submitStructuredCommand({...command, policy: previous, previous: committed});
        if (restored.ok) await loadGraphData();
        return restored;
      }
    });
  }
  return result;
}

async function writeBindingFields(arg, fields, opts = {}) {
  const fnId = arg?.['fn-id'];
  if (!fnId) return {ok: false, error: 'Select the function that owns this input.'};
  try {
    const view = window.gdStructuredInputFor?.(fnId) || await readStructuredOwner(fnId);
    const id = arg['binding-id'];
    const bound = id && view.occupied?.find(row => row['binding-id'] === id);
    const free = !id && view.fields?.find(row => row.name === arg.name);
    const configuring = ['terminal', 'required', 'type-override-fn-id'].some(k => Object.hasOwn(fields, k))
      && !Object.hasOwn(fields, 'value') && !Object.hasOwn(fields, 'ref-fn-id');
    const path = bound?.path || ((configuring || fields['rename-to']) ? free?.['rename-path'] : free?.['bind-path']);
    if (!path?.length || bound?.['has-scoped-bindings'] ||
        (arg['version-id'] && bound?.['version-id'] !== arg['version-id']) ||
        (arg['ref-id'] && bound?.['edit-ref']?.id !== arg['ref-id'])) {
      return {ok: false, error: 'Refresh the function and select an editable input.'};
    }
    if (configuring) return await writeInputPolicy(arg, fields, path, opts.undo !== false);
    const field = bound ? structuredEditorField(bound) : {path, type: free.type};
    const command = {'fn-id': fnId};
    if (fields['rename-to']) {
      Object.assign(command, {action: 'rename', path, 'new-name': fields['rename-to']});
    } else {
      if (id) Object.assign(command, {action: opts.remove ? 'remove' : 'edit', 'binding-id': id});
      else if (!opts.remove) Object.assign(command, {action: 'bind', path});
      else return {ok: false, error: 'This input is already free.'};
      if (!opts.remove) {
        if (fields['type-override-fn-id'] || Object.keys(fields).some(k => !['value', 'ref-fn-id', 'type-override-fn-id'].includes(k))) {
          return {ok: false, error: 'Edit the input declaration to change its type or constraints.'};
        }
        if (fields['ref-fn-id']) command['ref-fn-id'] = fields['ref-fn-id'];
        else Object.assign(command, structuredJsonCommand(JSON.parse(fields.value), field.type));
      }
    }
    const result = await submitStructuredCommand(command, field.versionId);
    if (opts.undo !== false) recordStructuredUndo(command, result, field, path.join('.'));
    return result;
  } catch (error) {
    return {ok: false, error: error.message || 'Could not change the input.'};
  }
}

// --- arg rename (Phase 1) ---
//
// Edge-label click → rename the arg row whose `fn-id` is the root.
// The backend already enforces unique `(fn-id, name)` so a clash will
// fail server-side; we just propagate the failure as "Save failed".

// `displayLabel` is the name the user currently SEES on the edge —
// the slot's effective name (closest binding's `:rename-to` or the
// slot's own `:name`). Pre-filling with it is the least-surprising
// default; if the user just hits Save, the binding gets an explicit
// `:rename-to` equal to the inherited label (rename-forwarding
// becomes explicit).
function enterArgRenameEditMode(arg, anchorEl, displayLabel) {
  if (!arg) return;
  openInlineEditPopover({
    anchorEl,
    ariaLabel: 'Rename arg',
    makeControl(root) {
      const input = document.createElement('input');
      input.type = 'text';
      input.className = 'arg-value-edit-input';
      input.value = arg.name || displayLabel || '';
      root.insertBefore(input, root.firstChild);
      return input;
    },
    async doSave(input) {
      const newName = (input.value || '').trim();
      if (!newName) return false;
      // Slot rename = binding's `:rename-to`. saveBindingFields
      // creates the binding when none exists yet (rename-only flag
      // on a fresh binding row).
      return await writeBindingFields(arg, { 'rename-to': newName });
    },
    // Full refresh, like the value editor above — a rename writes a
    // binding row + a rename-view slot, so `lookups` AND the inspector
    // are stale. `renderGraph` alone redrew the edge label (the layout
    // is fetched fresh) while the Runs pane kept the OLD field name, and
    // a Run from it was rejected with "Unknown arg(s)" (lesson 05, step
    // 13). `loadGraphData` re-selects, which re-renders the
    // inspector — the form asks for the new name.
    onSaved() { return typeof loadGraphData === 'function' ? loadGraphData() : undefined; }
  });
}


async function deleteUseSiteBinding(arg) {
  if (!arg) return false;
  if (typeof isAuthenticated === 'function' && !isAuthenticated()) return false;
  const bindingId = arg['binding-id'];
  if (!bindingId) return false;
  if (!confirm('Remove this value? The slot will revert to a free-arg '
               + '(default value, or pick a new one).')) return false;
  const result = await writeBindingFields(arg, {}, {remove: true});
  if (result.ok && typeof initGraph === 'function') await initGraph();
  if (!result.ok && typeof toast === 'function') toast(result.error, 'error');
  return result.ok;
}

async function saveArgRef(arg, refFnId) {
  // Picker contract retained — but the body now writes binding's
  // `:ref-fn-id` directly via the slot/binding API.
  if (!arg) return false;
  if ((await writeBindingFields(arg, { 'ref-fn-id': refFnId })).ok) {
    // A ref bound on a CHILD card is drawn only while that card is
    // unfolded — so unfold it (state only, before the render below), or
    // the reader who just bound `str-split` there sees nothing appear and
    // cannot reach its ⋯ to extend it in place (editor-expansion.js).
    if (typeof unfoldNodeForBuild === 'function') unfoldNodeForBuild(arg['fn-id']);
    // ref-fn-id change can shift the arg's inferred type — `loadGraphData`
    // refreshes rich-types + subtree, so the chip updates without initGraph.
    if (typeof loadGraphData === 'function') await loadGraphData();
    return true;
  }
  return false;
}
