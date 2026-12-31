'use strict';

// editor-edit-modes.js — the inline edit popover skeleton
// (`openInlineEditPopover` / `closeInlineEdit`). Pinned:
//   * a `doSave` that THROWS (network drop) is a failed save: Save and Cancel
//     come back and the error says so — they used to stay disabled, silent;
//   * closing the popover destroys the CodeMirror views inside it (a
//     code-typed value form), which otherwise keep document observers alive;
//   * the value form's "{} raw" toggle does the same when it swaps the raw
//     textarea back out (editor-value-form.js).
// Runs under node's vm over mini-dom; no browser, no stack.

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { createDocument } = require('./mini-dom');

const ROOT = path.join(__dirname, '..', '..', 'resources', 'packages');

let fails = 0;
let passes = 0;
function assert(cond, msg) {
  if (cond) { passes += 1; return; }
  fails += 1;
  console.error('  ✗ ' + msg);
}

const flush = async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); };

function boot(files) {
  const doc = createDocument();
  const destroyed = [];
  const timers = [];
  const toasts = [];
  const ctx = vm.createContext({
    console, Promise, AbortController,
    document: doc,
    Event: class { constructor(type, o) { this.type = type; Object.assign(this, o || {}); } },
    installTabTrap() {},
    installPopoverDismiss() {},
    returnFocusTo() {},
    focusIntoDialog() {},
    pointerEventInTour: () => false,
    setTimeout: fn => { timers.push(fn); return timers.length; },
    innerWidth: 1200,
    innerHeight: 800,
    addEventListener() {},
    gdToast: (message, kind) => { toasts.push({message, kind}); },
  });
  ctx.window = ctx;
  ctx.gdCode = {
    enhanceWithin(root) {
      for (const ta of root.querySelectorAll('textarea')) ta.dataset.cmEnhanced = '1';
    },
    destroyWithin(root) { destroyed.push(root); },
    viewOf: () => null,
  };
  for (const f of files) {
    vm.runInContext(fs.readFileSync(path.join(ROOT, ...f), 'utf8'), ctx, { filename: f[f.length - 1] });
  }
  return { ctx, doc, destroyed, timers, toasts };
}

(async () => {
  const EDIT = [['web', 'runtime', 'graphden-popover.js'],
                ['app', 'editor', 'editor-edit-modes.js']];

  for (const payload of [null, {form: ['div', {'data-form-widget': 'secret-binding'}]}]) {
    const {ctx, doc} = boot(EDIT);
    const anchor = doc.createElement('button');
    anchor.getBoundingClientRect = () => ({bottom: 10, left: 10});
    ctx.expectedSlotType = () => 'text';
    ctx.fetchValueForm = async () => payload;
    const field = {'binding-id': 'bound', 'version-id': 'v2', path: ['secret']};
    let input = {'vault-controls': [field]};
    ctx.gdStructuredInputFor = () => input;
    let rotation;
    ctx.enterSecretBindingEditMode = (arg, el, opts) => { rotation = {arg, el, opts}; };
    const arg = {'fn-id': 'owner', 'binding-id': 'bound', 'version-id': 'v1'};
    ctx.enterArgValueEditMode(arg, anchor);
    await flush();
    assert(!rotation && !doc.querySelector('[data-form-field]'), 'missing or stale secret controls cannot expose plain text');
    if (payload) {
      ctx.enterArgValueEditMode({...arg, 'version-id': 'v2'}, anchor);
      await flush();
      assert(rotation?.opts.rotate && rotation.el === anchor && rotation.opts.isCurrent(), 'authorized version rotates in place');
      input = null;
      assert(!rotation.opts.isCurrent(), 'changing selection invalidates the rotation');
    }
  }

  console.log(' a throwing doSave re-enables Save / Cancel and says why');
  {
    const t = boot(EDIT);
    const anchor = t.doc.createElement('button');
    anchor.getBoundingClientRect = () => ({ bottom: 10, left: 10 });
    t.ctx.openInlineEditPopover({
      anchorEl: anchor,
      makeControl: (root) => root.appendChild(t.doc.createElement('input')),
      doSave: async () => { throw new Error('Failed to fetch'); },
    });
    const pop = t.doc.querySelector('.arg-value-edit-popover');
    const [cancel, save] = pop.querySelectorAll('.arg-value-edit-btn');
    save.click();
    await flush();
    assert(save.disabled === false && cancel.disabled === false, 'buttons re-enabled');
    const err = pop.querySelector('.arg-value-edit-error');
    assert(err.classList.contains('visible') && err.textContent.includes('Failed to fetch'),
      'error visible, got "' + err.textContent + '"');
    pop.dispatchEvent(new t.ctx.Event('input', {bubbles: true}));
    assert(!err.classList.contains('visible') && err.textContent === '',
      'editing clears the previous submission error and live alert text');
  }

  console.log(' choosing a boolean with Enter does not submit the edit');
  {
    const t = boot(EDIT);
    const anchor = t.doc.createElement('button');
    anchor.getBoundingClientRect = () => ({bottom: 10, left: 10});
    let saves = 0;
    t.ctx.openInlineEditPopover({
      anchorEl: anchor,
      makeControl: root => root.appendChild(t.doc.createElement('select')),
      doSave: async () => { saves++; return true; },
    });
    const pop = t.doc.querySelector('.arg-value-edit-popover');
    const enter = new t.ctx.Event('keydown', {bubbles: true, cancelable: true});
    enter.key = 'Enter';
    pop.querySelector('select').dispatchEvent(enter);
    assert(!enter.defaultPrevented && saves === 0, 'Enter stays with the native selector');
    pop.querySelectorAll('.arg-value-edit-btn')[1].click();
    await flush();
    assert(saves === 1, 'Save submits the selection once');
  }

  console.log(' closing the popover destroys its CodeMirror views');
  {
    const t = boot(EDIT);
    const anchor = t.doc.createElement('button');
    anchor.getBoundingClientRect = () => ({ bottom: 10, left: 10 });
    t.ctx.openInlineEditPopover({
      anchorEl: anchor,
      makeControl: (root) => root.appendChild(t.doc.createElement('textarea')),
      doSave: async () => true,
    });
    const pop = t.doc.querySelector('.arg-value-edit-popover');
    t.ctx.closeInlineEdit();
    assert(t.destroyed.includes(pop), 'destroyWithin(popover) before removal');
    assert(!pop.isConnected, 'popover removed');
  }

  console.log(' a failed post-save refresh reports that the mutation succeeded');
  {
    const t = boot(EDIT);
    const anchor = t.doc.createElement('button');
    anchor.getBoundingClientRect = () => ({ bottom: 10, left: 10 });
    let failRefresh;
    t.ctx.openInlineEditPopover({
      anchorEl: anchor,
      makeControl: root => root.appendChild(t.doc.createElement('input')),
      doSave: async () => true,
      onSaved: () => new Promise((_, reject) => { failRefresh = () => reject(new Error('layout unavailable')); }),
    });
    t.doc.querySelector('.arg-value-edit-popover').querySelectorAll('.arg-value-edit-btn')[1].click();
    await flush();
    assert(typeof failRefresh === 'function' && t.toasts.length === 0,
      'post-save refresh begins after the mutation succeeds');
    const originalError = console.error;
    console.error = () => {};
    failRefresh();
    await flush();
    console.error = originalError;
    assert(t.toasts.length === 1 && t.toasts[0].kind === 'error'
      && t.toasts[0].message.includes('Saved'),
    'refresh failure is shown as a post-save error without claiming the write failed');
  }

  console.log(' successful save restores focus when disabling submit blurs it');
  {
    const t = boot(EDIT);
    const anchor = t.doc.body.appendChild(t.doc.createElement('button'));
    anchor.getBoundingClientRect = () => ({ bottom: 10, left: 10 });
    anchor.focus = () => { t.doc.activeElement = anchor; };
    let focusedDuringRefresh;
    t.ctx.openInlineEditPopover({
      anchorEl: anchor,
      makeControl: root => root.appendChild(t.doc.createElement('input')),
      doSave: async () => {
        t.doc.activeElement = t.doc.body;
        return true;
      },
      onSaved: () => { focusedDuringRefresh = t.doc.activeElement; },
    });
    const save = t.doc.querySelector('.arg-value-edit-buttons').querySelectorAll('button')[1];
    t.doc.activeElement = save;
    save.click();
    await flush();
    assert(focusedDuringRefresh === anchor, 'focus returns to the anchor before reloading the graph');
  }

  console.log(' retirement cleans passive owners once; late saves/timers cannot close or focus the next editor');
  {
    const t = boot(EDIT);
    const anchor = t.doc.createElement('button');
    anchor.getBoundingClientRect = () => ({bottom: 10, left: 10});
    let complete;
    let closed = 0;
    let saved = 0;
    let lateFocus = 0;
    let first;
    t.ctx.openInlineEditPopover({anchorEl: anchor,
      makeControl(root) {
        first = root;
        const input = t.doc.createElement('input');
        input.focus = () => { lateFocus++; };
        return root.appendChild(input);
      },
      doSave: () => new Promise(resolve => { complete = resolve; }),
      onSaved: () => { saved++; },
      onClosed() {
        assert(first.isConnected, 'caller cleanup runs before DOM removal');
        closed++;
      },
    });
    first.querySelectorAll('.arg-value-edit-btn')[1].click();
    t.ctx.closeInlineEdit();
    t.ctx.closeInlineEdit();
    for (const fn of t.timers.splice(0)) fn();
    assert(closed === 1 && lateFocus === 0, 'one cleanup; no focus from retired timer');
    t.ctx.openInlineEditPopover({anchorEl: anchor,
      makeControl: root => root.appendChild(t.doc.createElement('input')),
      doSave: async () => true,
    });
    const next = t.doc.querySelector('.arg-value-edit-popover');
    complete(true);
    await flush();
    assert(next.isConnected, 'old save completion does not close current editor');
    assert(saved === 1, 'successful server mutation still invokes existing onSaved contract');
  }

  console.log(' raw toggle back to the form destroys the raw textarea\'s view');
  {
    const t = boot([['web', 'runtime', 'graphden-edn.js'], ['web', 'runtime', 'graphden-forms.js'],
                    ['app', 'editor', 'editor-value-form.js']]);
    const host = t.doc.createElement('div');
    const root = t.doc.createElement('div');
    root.setAttribute('data-form-root', '');
    root.setAttribute('data-field-kind', 'record');
    const field = t.doc.createElement('input');
    field.setAttribute('data-form-field', '');
    field.setAttribute('data-field-kind', 'int');
    field.setAttribute('data-path', '["n"]');
    field.value = '';
    root.appendChild(field);
    host.appendChild(root);
    t.doc.body.appendChild(host);
    t.ctx.installRawToggle(host, null);
    const btn = host.querySelector('.value-form-raw-toggle');
    btn.click();   // → raw
    assert(t.destroyed.length === 0, 'nothing destroyed entering raw mode');
    btn.click();   // → back to the typed form
    assert(t.destroyed.includes(root), 'destroyWithin(root) before the raw textarea is dropped');
  }

  if (fails) { console.error(`✗ ${fails} failed, ${passes} passed`); process.exit(1); }
  console.log(`✓ ${passes} passed`);
})();
