'use strict';

// editor-execute.js — the Run pane's submit state machine. Pinned:
//   * a double click on Run submits ONCE (Run is disabled while the POST is
//     in flight, and restored afterwards — through the effects confirm gate);
//   * the Cancel button a pending run reveals is hidden again once the run is
//     terminal, with its exec id dropped;
//   * two overlapping mounts (A selected, then B before A's subtree landed)
//     leave B's input controls active — B's Run never sends A's values;
//   * a second Run while one is pending keeps the NEW run's Cancel armed;
//   * a stale poll (the pane moved on to a newer run) writes nothing into
//     the result host and never stops the newer run's poll — on the HTTP
//     error, network error and terminal-result paths;
//   * a new Run retires the previous run's poll, so an inline result is not
//     painted over by an earlier pending run finishing.
// Runs under node's vm over mini-dom; no browser, no stack.

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { createDocument, MiniElement } = require('./mini-dom');

const SRC = fs.readFileSync(path.join(__dirname, '..', '..', 'resources', 'packages',
  'app', 'editor', 'editor-execute.js'), 'utf8');
const STRUCTURED = fs.readFileSync(path.join(__dirname, '..', '..', 'resources', 'packages',
  'app', 'editor', 'editor-execute-inputs.js'), 'utf8');
const FORMS = fs.readFileSync(path.join(__dirname, '..', '..', 'resources', 'packages',
  'web', 'runtime', 'graphden-forms.js'), 'utf8');

let fails = 0;
let passes = 0;
function assert(cond, msg) {
  if (cond) { passes += 1; return; }
  fails += 1;
  console.error('  ✗ ' + msg);
}

// The structured controls replace the body. The shell owns the effects
// gate and options outside that body.
function buildShell(doc, pane, {effects}) {
  const mk = (tag, cls, attrs) => {
    const e = doc.createElement(tag);
    if (cls) e.className = cls;
    for (const [k, v] of Object.entries(attrs || {})) e.setAttribute(k, v);
    return e;
  };
  const body = mk('div', 'execute-popover-body');
  pane.appendChild(body);
  if (effects) pane.appendChild(mk('input', 'execute-confirm-checkbox', {type: 'checkbox'}));
  pane.appendChild(mk('input', 'execute-persist-checkbox', {type: 'checkbox'}));
  const run = mk('button', 'execute-run-btn');
  if (effects) run.disabled = true;
  pane.appendChild(run);
  const cancel = mk('button', 'execute-cancel-btn');
  cancel.style.display = 'none';
  pane.appendChild(cancel);
  pane.appendChild(mk('div', 'execute-result-host'));
}

function boot({ effects = false } = {}) {
  const doc = createDocument();
  const runHost = doc.createElement('div');
  runHost.id = 'gd-insp-run-host';
  const runsHost = doc.createElement('div');
  runsHost.id = 'gd-insp-runs';
  doc.body.appendChild(runHost);
  doc.body.appendChild(runsHost);

  const posts = [];
  const timers = [];
  const histories = [];
  const descriptors = new Map(['A', 'B'].map(id => [id, {
    status: 'available', kind: 'input-record', 'run-available': true,
    fields: [{kind: 'input-field', type: 'text', name: id === 'A' ? 'x' : 'y', required: true, 'required-now?': true}],
  }]));
  let execResponse = () => ({ status: 'succeeded', 'execution-id': null, result: 1 });
  let pollStatus = 'pending';

  const res = (body, text) => ({ ok: true, status: 200, json: async () => body, text: async () => text ?? '' });
  const ctx = vm.createContext({
    console, Promise, JSON,
    document: doc,
    window: {},
    dereferenceType: type => type,
    API: { api_execute: '/api/execute', api_execute_id: (id) => '/api/execute/' + id,
           api_execute_id_cancel: (id) => '/api/execute/' + id + '/cancel' },
    lookups: { fnMap: new Map([['A', { id: 'A' }], ['B', { id: 'B' }]]) },
    isAuthenticated: () => true,
    gdStructuredInputFor: id => descriptors.get(id),
    renderSubmitSpinner: () => doc.createElement('span'),
    renderErrorPane: () => { const e = doc.createElement('span'); e.className = 'err'; return e; },
    renderPendingPane: () => doc.createElement('span'),
    appendRuntimeEffectsStrip() {},
    buildHistoryPanel: async (fn, _host, options) => {
      histories.push({id: fn.id, options});
      return doc.createElement('div');
    },
    authFetchErrorMessage: () => 'err',
    requestAnimationFrame() {},
    setTimeout: (fn) => { timers.push(fn); return timers.length; },
    clearTimeout() {},
    authFetch: async (url, opts) => {
      if (url.startsWith('/partials/execute-popover')) return res(null, 'SHELL');
      if (url === '/api/execute') {
        posts.push(JSON.parse(opts.body));
        await new Promise((r) => { ctx.__releasePost = r; });
        return res(execResponse());
      }
      if (url.startsWith('/api/execute/')) {
        if (ctx.__pollHandler) return ctx.__pollHandler(url);
        return res({ status: pollStatus });
      }
      if (ctx.__partialHandler) return ctx.__partialHandler(url);
      return res(null, '<p>result ' + url + '</p>');
    },
  });
  ctx.window = ctx;
  // innerHTML is how the shell lands; mini-dom does not parse HTML, so the
  // pane's shell is built by hand when the partial's body arrives.
  Object.defineProperty(MiniElement.prototype, 'innerHTML', {
    configurable: true,
    get() { return this.__html || ''; },
    set(v) {
      this.textContent = '';
      this.__html = v;
      if (v === 'SHELL') buildShell(doc, this, ctx.__shell);
    },
  });
  ctx.__shell = {effects};
  vm.runInContext(FORMS, ctx);
  vm.runInContext(fs.readFileSync(path.join(__dirname,
    '../../resources/packages/app/editor/editor-edit-structured-input.js'), 'utf8'), ctx);
  vm.runInContext(STRUCTURED, ctx);
  vm.runInContext(SRC, ctx);
  const flush = async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); };
  // A controllable response: `hold()` returns [promise, release(value)].
  const hold = () => { let release; const p = new Promise((r) => { release = r; }); return [p, release]; };
  return { ctx, doc, posts, timers, flush, descriptors, histories, res, hold,
           setExec: (f) => { execResponse = f; }, setPoll: (s) => { pollStatus = s; } };
}

(async () => {
  {
    const t = boot();
    const host = t.doc.createElement('div');
    const id = '1c60852a-f25e-4e50-a599-078ede2f0de3';
    const entry = t.ctx.structuredRunLeaf({name: 'id', type: ['union', 'uuid', 'null'],
      'tagged-input-kind': 'uuid'}, host, ['id']);
    const [input, useNull] = host.querySelectorAll('input');
    assert(!entry.supplied(), 'UUID starts omitted');
    input.value = 'not-an-id';
    assert(entry.read(true).error.includes('UUID'), 'invalid identifier blocked');
    input.value = id;
    assert(JSON.stringify(entry.read(true).value) === JSON.stringify(['uuid', id]), 'Run transmits a typed UUID');
    entry.fill(true, null)();
    assert(useNull.checked && entry.read(true).value === null, 'nullable UUID restored');
    entry.fill(true, ['uuid', id])();
    assert(!useNull.checked && input.value === id, 'UUID restored without wire syntax');
    assert(entry.fill(true, ['string', id]) === null, 'wrong carrier refused');
    const tags = t.ctx.structuredRunLeaf({name: 'tags', type: ['set', 'text'],
      'tagged-input-kind': 'set'}, host, ['tags']);
    const area = host.querySelector('textarea');
    area.value = '[]';
    assert(JSON.stringify(tags.read(true).value) === '["set",[]]', 'empty set has explicit set transport');
    area.value = '["red","red"]';
    assert(tags.read(true).error.includes('Duplicate'), 'duplicate member refused');
    tags.fill(true, ['set', [['string', 'red']]])();
    assert(area.value === '["red"]', 'Repeat shows an array for a declared set');
    assert(JSON.stringify(tags.read(true).value) === '["set",[["string","red"]]]', 'Repeat restores set transport');
    host.querySelector('select').value = 'tagged';
    area.value = '[]';
    assert(tags.read(true).error.includes('set'), 'tagged mode rejects ordinary lists');
    area.value = '["set", []]';
    assert(tags.read(true).value[0] === 'set', 'empty set supplied');
  }
  {
    const t = boot();
    const host = t.doc.createElement('div');
    const methods = t.ctx.structuredRunLeaf({name: 'methods', type: ['union', 'null', ['list', 'keyword']],
      'tagged-input-kind': 'list'}, host, ['methods']);
    const area = host.querySelector('textarea');
    assert(area.placeholder === '[":id", ":name"]', 'Run shows a keyword array example');
    area.value = '[":get",":api/post"]';
    const sent = {'tagged-list': ['vector', [['keyword', null, 'get'], ['keyword', 'api', 'post']]]};
    assert(JSON.stringify(methods.read(true).value) === JSON.stringify(sent), 'Run preserves typed list members');
    methods.fill(true, sent)();
    assert(area.value === '[":get",":api/post"]', 'Repeat restores a list without carrier syntax');
    area.value = '[":get",42]';
    assert(/Item 2.*keyword/.test(methods.read(true).error), 'invalid member identified by position');
    methods.fill(true, null)();
    assert(methods.read(true).value === null, 'nullable list restored');
    assert(methods.fill(true, {'tagged-list': ['set', []]}) === null, 'wrong list envelope refused');
    const series = t.doc.createElement('div');
    const nums = t.ctx.structuredRunLeaf({name: 'nums', type: ['list', 'numeric'], 'tagged-input-kind': 'list'}, series, ['nums']);
    const points = series.querySelector('textarea');
    assert(points.placeholder === '[1.5, 2.5]', 'Run shows a numeric series');
    points.value = '[0, false]';
    assert(/Item 2.*number/.test(nums.read(true).error), 'invalid point is identified before Run');
    points.value = '[0, 0.5]';
    assert(JSON.stringify(nums.read(true).value) === '[0,0.5]', 'mixed integer and fractional points remain numbers');
    const raw = t.doc.createElement('div');
    const list = t.ctx.structuredRunLeaf({name: 'items', type: ['list', 'any'], 'tagged-input-kind': 'list'}, raw, ['items']);
    for (const value of [[], ['vector', []], ['nil']]) {
      list.fill(true, value)();
      assert(JSON.stringify(list.read(true).value) === JSON.stringify(value), 'ordinary arrays remain untagged');
    }
    const rows = raw.querySelector('textarea');
    rows.value = '[{"__proto__":1,"__proto__":2}]';
    assert(list.read(true).error?.includes('Duplicate JSON'), 'duplicate properties rejected before Run');
    rows.value = JSON.stringify([{name: '{"name":1}', child: {name: 2}}, {name: 3}]);
    assert(JSON.stringify(list.read(true).value) === rows.value, 'keys scoped to each object and quoted syntax ignored');
    const records = t.doc.createElement('div');
    const people = t.ctx.structuredRunLeaf({name: 'people', type: ['list', {roles: ['set', 'keyword']}],
      'tagged-input-kind': 'list'}, records, ['people']);
    const draft = records.querySelector('textarea');
    draft.value = '[{"roles":[]},{"roles":["a",":a"]}]';
    assert(/people: Item 2.*Field "roles".*Item 2.*Duplicate set member/.test(people.read(true).error),
      'Run locates the duplicate in the nested set');
    draft.value = '[{"roles":[]},{"roles":["a",false]}]';
    assert(/Item 2.*Field "roles".*Item 2.*keyword/.test(people.read(true).error), 'invalid member is located');
    draft.value = '[{"roles":[]},{"roles":[":a",":b"]}]';
    people.fill(true, people.read(true).value)();
    assert(draft.value === '[{"roles":[]},{"roles":[":a",":b"]}]', 'corrected record list survives Repeat');
    const opaque = {'tagged-list': ['vector', [['keyword', null, 'ok']]]};
    list.fill(true, opaque)();
    assert(raw.querySelector('select').value === 'tagged', 'opaque list keeps explicit wire format');
    assert(JSON.stringify(list.read(true).value) === JSON.stringify(opaque), 'opaque list round trips');
  }
  console.log(' nullable booleans and numbers preserve omission, null and a typed draft');
  for (const [type, value] of [['bool', false], ['int', 0], ['numeric', 1.5]]) {
    const t = boot();
    const host = t.doc.createElement('div');
    const entry = t.ctx.structuredRunLeaf({name: 'amount', type: ['union', 'null', type]}, host, ['amount']);
    const control = host.querySelector(type === 'bool' ? 'select' : 'input');
    const toggle = host.querySelectorAll('input').at(-1);
    assert(!entry.supplied(), type + ' starts omitted');
    entry.fill(true, value)();
    assert(entry.read(true).value === value, type + ' restores a typed value');
    toggle.checked = true;
    toggle.dispatch('change');
    assert((type === 'bool' ? control.disabled : control.readOnly) && entry.read(true).value === null,
      type + ' uses explicit null');
    toggle.checked = false;
    toggle.dispatch('change');
    assert(entry.read(true).value === value, type + ' restores draft after null');
    entry.fill(true, null)();
    assert(entry.read(false).value === null, type + ' restores null');
    entry.fill(false)();
    assert(!entry.supplied() && !toggle.checked && !control.disabled, type + ' clears explicit null');
  }
  console.log(' nullable text keeps omission, null, empty text and literal null distinct');
  {
    const t = boot();
    const host = t.doc.createElement('div');
    const entry = t.ctx.structuredRunLeaf({name: 'label', type: ['union', 'text', 'null']}, host, ['label']);
    const [include, useNull] = host.querySelectorAll('input');
    const input = host.querySelector('textarea');
    assert(!entry.supplied(), 'starts omitted');
    include.checked = true;
    include.dispatch('change');
    assert(entry.read(false).value === '', 'included blank text is empty');
    input.value = 'null';
    assert(entry.read(false).value === 'null', 'typing null preserves the string');
    useNull.checked = true;
    useNull.dispatch('change');
    assert(input.readOnly && entry.read(false).value === null, 'explicit null preserves the draft');
    useNull.checked = false;
    useNull.dispatch('change');
    assert(!input.readOnly && entry.read(false).value === 'null', 'unchecking restores the draft');
    entry.fill(true, null)();
    assert(input.readOnly && entry.read(false).value === null, 'refill restores null');
    entry.fill(false)();
    assert(!input.readOnly && !entry.supplied() && !useNull.checked, 'omission clears null');
    entry.fill(true, 'null')();
    assert(entry.read(false).value === 'null', 'refill restores literal text');
  }

  console.log(' structured form submits only checked names and preserves false, null and empty text');
  {
    const t = boot();
    MiniElement.prototype.focus = function focus() { this.setAttribute('data-focused', 'true'); };
    const leaf = (name, type, required = false) =>
      ({kind: 'input-field', name, type, required, 'required-now?': required});
    let descriptor = {kind: 'input-record', status: 'available', 'run-available': true, fields: [
      {kind: 'input-field', name: 'profile', required: true, 'required-now?': true, fields: [
        leaf('id', 'int', true), leaf('active', 'bool'), leaf('extra', ['union', 'null', 'int', 'text']), leaf('name', 'text'),
      ]},
      {kind: 'input-field', name: 'config', required: true, 'required-now?': true, fields: []},
    ]};
    const [installing, install] = t.hold();
    t.ctx.ensureSubtreeFor = () => installing;
    t.ctx.gdStructuredInputFor = id => id === 'A' ? descriptor : null;
    const pending = t.ctx.gdMountRunPane('A');
    await t.flush();
    assert(!t.doc.querySelector('.execute-popover.visible'), 'pane waits for matching subtree');
    install(true);
    await pending;
    const run = t.doc.querySelector('.execute-run-btn');
    const status = t.doc.querySelector('[role="status"]');
    const [id, includeName] = t.doc.querySelectorAll('fieldset input');
    const [extra, name] = t.doc.querySelectorAll('fieldset textarea');
    const active = t.doc.querySelector('fieldset select');
    assert(!t.doc.querySelector('[data-slot-id]'), 'v2 replaces flat slot hosts');
    run.click();
    await t.flush();
    assert(t.posts.length === 0 && status.textContent.includes('profile.id'), 'missing required value blocks POST');
    assert(id.getAttribute('aria-invalid') === 'true' && id.getAttribute('data-focused') === 'true', 'invalid field is focused');
    id.value = '42';
    extra.value = 'bad JSON';
    run.click();
    await t.flush();
    assert(t.posts.length === 0 && status.textContent.includes('profile.extra'), 'invalid JSON blocks POST');
    extra.value = 'null';
    active.value = 'false';
    includeName.checked = true;
    includeName.dispatch('change');
    assert(name.value === '', 'included optional text may be explicitly empty');
    run.click();
    await t.flush();
    assert(JSON.stringify(t.posts[0]?.args) === '{"profile":{"id":42,"active":false,"extra":null,"name":""},"config":{}}',
      'structured values are serialized without losing presence');
    t.ctx.__releasePost();
    await t.flush();
    includeName.checked = false;
    includeName.dispatch('change');
    active.value = '';
    extra.value = '';
    run.click();
    await t.flush();
    assert(JSON.stringify(t.posts[1]?.args) === '{"profile":{"id":42},"config":{}}', 'unticked and blank optional fields are omitted');
    t.ctx.__releasePost();
    await t.flush();
    descriptor = {...descriptor};
    run.click();
    await t.flush();
    assert(t.posts.length === 2 && run.disabled, 'an obsolete descriptor cannot submit');
  }

  console.log(' Run and Repeat require an available, verified input record');
  for (const descriptor of [
    null, undefined,
    {status: 'unavailable', kind: 'input-record', 'run-available': true, fields: []},
    {status: 'available', kind: 'input-field', 'run-available': true, fields: []},
    {status: 'available', kind: 'input-record', fields: []},
    {status: 'available', kind: 'input-record', 'run-reference-paths': [], fields: []},
  ]) {
    const t = boot({effects: true});
    t.descriptors.set('A', descriptor);
    await t.ctx.gdMountRunPane('A');
    const run = t.doc.querySelector('.execute-run-btn');
    const confirm = t.doc.querySelector('.execute-confirm-checkbox');
    confirm.checked = true;
    confirm.dispatch('change');
    assert(run.disabled && !t.doc.querySelector('[data-slot-id]'), 'confirmation cannot override unavailable inputs');
    assert(!t.histories[0].options.repeat, 'unverified history has no Repeat');
    run.click();
    await t.flush();
    assert(t.posts.length === 0, 'unverified inputs cannot submit');
  }
  {
    const t = boot();
    t.descriptors.get('A').fields = [];
    await t.ctx.gdMountRunPane('A');
    assert(t.doc.querySelector('.execute-no-args-note'), 'verified empty input record is ready');
    await run(t, {status: 'succeeded', result: 1});
    assert(JSON.stringify(t.posts[0].args) === '{}', 'zero-field function runs only with a verified record');
  }

  console.log(' optional groups can supply required records without leaf values');
  {
    const t = boot();
    const host = t.doc.createElement('div');
    const record = (name, required, fields) => ({kind: 'input-field', name, required, 'required-now?': false, fields});
    const group = t.ctx.structuredRunGroup([
      record('profile', false, [record('settings', true, [record('options', true, [])])]),
      record('address', false, [{kind: 'input-field', name: 'id', type: 'int', required: true, 'required-now?': false}]),
    ], host);
    const [toggle, number] = host.querySelectorAll('input');
    const read = () => JSON.stringify(group.read(true).value);
    const saved = {profile: {settings: {options: {}}}};
    assert(read() === '{}', 'optional groups start absent');
    assert(host.querySelectorAll('input').length === 2 && toggle.type === 'checkbox' && number.type === 'number',
      'only a group that needs no leaf values offers an explicit presence control');
    toggle.checked = true;
    assert(read() === JSON.stringify(saved), 'explicit presence includes every required record');
    group.fill(true, {})();
    assert(!toggle.checked && read() === '{}', 'omission clears explicit presence');
    group.fill(true, saved)();
    assert(toggle.checked && read() === JSON.stringify(saved), 'Repeat preserves nested empty records');
    assert(!group.fill(true, {profile: {}}) && read() === JSON.stringify(saved),
      'missing required nested record cannot replace the draft');
    assert(!group.fill(true, {address: {}}) && read() === JSON.stringify(saved),
      'missing required leaf cannot replace the draft');
  }

  {
    const t = boot();
    const body = t.doc.createElement('div');
    const descriptor = {kind: 'input-record', status: 'available', 'run-available': true,
      'configure-only': ['target'], fields: [
        {kind: 'input-field', name: 'target', type: 'fn-ref', required: false, 'required-now?': false},
      ]};
    const form = t.ctx.mountStructuredRunInputs(body, descriptor);
    assert(body.querySelectorAll('input').length === 0 && JSON.stringify(form.read()) === '{}',
      'optional graph identities stay in the editor and cannot be sent through Run');
    assert(descriptor.fields.length === 1, 'the editor descriptor retains the binding target');
  }

  console.log(' structured Repeat restores atomically against a fresh authorized snapshot');
  {
    const t = boot();
    const body = t.doc.createElement('div');
    t.doc.body.appendChild(body);
    const basis = {'branch-id': 'branch', 'graph-hash': 'same-source', slots: {profile: 'profile-slot', config: 'config-slot'}};
    const descriptor = {kind: 'input-record', status: 'available', 'run-available': true, 'run-repeat': basis, fields: [
      {kind: 'input-field', name: 'profile', required: true, 'required-now?': true, fields: [
        {kind: 'input-field', name: 'id', type: 'int', required: true, 'required-now?': true},
        {kind: 'input-field', name: 'active', type: 'bool', required: false, 'required-now?': false},
      ]},
      {kind: 'input-field', name: 'config', required: false, 'required-now?': false, fields: []},
    ]};
    const form = t.ctx.mountStructuredRunInputs(body, descriptor);
    const input = body.querySelector('input');
    const dropdown = body.querySelector('select');
    const includeConfig = body.querySelectorAll('input').at(-1);
    assert(!Object.hasOwn(form.read() || {}, 'config'), 'untouched optional record is absent');
    const row = {id: 'run', 'fn-id': 'A', 'branch-id': 'branch', 'graph-hash': 'same-source', status: 'succeeded',
      args: [{'slot-id': 'profile-slot', value: {id: 42, active: false}, items: []},
        {'slot-id': 'config-slot', value: {}, items: []}]};
    let saved = row;
    let fresh = descriptor;
    let current = true;
    let historyWait = Promise.resolve();
    t.ctx.API.api_graph_entities = '/api/graph/entities';
    t.ctx.authFetch = async url => {
      if (url.startsWith('/api/graph/entities?')) {
        return t.res({fns: [{id: 'A', 'structured-input': fresh}]});
      }
      await historyWait;
      return t.res(saved);
    };
    const repeat = t.ctx.makeStructuredRepeat('A', descriptor, form, () => current);
    await repeat('run');
    assert(input.value === '42' && dropdown.value === 'false', 'exact saved nested values restored');
    assert(t.posts.length === 0, 'restoring never submits an execution');
    assert(includeConfig.checked && JSON.stringify(form.read().config) === '{}',
      'Repeat preserves an explicitly empty optional record');
    includeConfig.checked = false;
    assert(!Object.hasOwn(form.read(), 'config'), 'the empty record can be omitted again');
    saved = {...row, status: 'cancelled'};
    input.value = '7';
    await repeat('run');
    assert(input.value === '42' && !t.posts.length, 'cancelled run restores verified values without resubmitting');
    input.value = '7';
    for (const drift of [
      {...row, 'fn-id': 'other'},
      {...row, 'branch-id': 'other'},
      {...row, 'graph-hash': 'old'},
      {...row, status: 'failed'},
      {...row, status: 'pending'},
      {...row, status: 'cancelled', 'touched-secret?': true},
      {...row, 'touched-secret?': true},
      {...row, 'tainted?': true},
      {...row, args: [{...row.args[0], 'slot-id': 'unknown-slot'}]},
      {...row, args: [{...row.args[0], value: {id: 99, occupied: 'private'}}]},
    ]) {
      saved = drift;
      await repeat('run');
      assert(input.value === '7' && dropdown.value === 'false', 'stale, hidden or invalid history leaves draft unchanged');
    }
    saved = row;
    fresh = {...descriptor, 'run-repeat': {...basis, 'graph-hash': 'new-source'}};
    await repeat('run');
    assert(input.value === '7', 'a changed authorized subtree blocks Repeat');
    fresh = descriptor;
    const [wait, release] = t.hold();
    historyWait = wait;
    const pending = repeat('run');
    input.value = '8';
    body.dispatch('input');
    release();
    await pending;
    assert(input.value === '8', 'a new draft edit wins while history is in flight');
    current = false;
    await repeat('run');
    assert(input.value === '8', 'an old pane cannot restore history');
  }

  console.log(' summary Enter keeps native disclosure; text input Enter still submits');
  {
    const t = boot();
    await mountA(t);
    const pane = t.doc.querySelector('.execute-popover');
    const summary = t.doc.createElement('summary');
    const child = t.doc.createElement('span');
    summary.appendChild(child);
    pane.appendChild(summary);
    const nativeControls = ['button', 'a', 'select', 'textarea'].map(tag => t.doc.createElement(tag));
    for (const type of ['checkbox', 'radio', 'color', 'range']) {
      const control = t.doc.createElement('input');
      control.setAttribute('type', type);
      nativeControls.push(control);
    }
    for (const target of [summary, child, ...nativeControls]) {
      let prevented = false;
      pane.dispatch('keydown', {key: 'Enter', target, preventDefault() { prevented = true; }});
      await t.flush();
      assert(!prevented, 'native control Enter preserves browser default');
      assert(t.posts.length === 0, 'native control Enter never submits a run');
    }
    const input = pane.querySelector('textarea[data-run-text]');
    for (const event of [{shiftKey: true}, {isComposing: true}]) {
      let prevented = false;
      pane.dispatch('keydown', {key: 'Enter', target: input, ...event, preventDefault() { prevented = true; }});
      await t.flush();
      assert(!prevented && !t.posts.length, 'Shift+Enter and IME composition preserve the draft');
    }
    let prevented = false;
    pane.dispatch('keydown', {key: 'Enter', target: input, preventDefault() { prevented = true; }});
    await t.flush();
    assert(prevented && t.posts.length === 1, 'text input Enter still submits once');
    t.ctx.__releasePost();
    await t.flush();
  }

  console.log(' a mounted draft cannot run after its checked input is replaced or cleared');
  for (const cleared of [false, true]) {
    const t = boot();
    await mountA(t);
    const button = t.doc.querySelector('.execute-run-btn');
    assert(!button.disabled, 'the draft was runnable before refresh');
    if (cleared) t.descriptors.delete('A');
    else t.descriptors.set('A', {...t.descriptors.get('A')});
    button.click();
    await t.flush();
    assert(!t.posts.length && button.disabled, 'the stale draft cannot submit');
    assert(t.doc.querySelector('.err'), 'the user sees why the draft was blocked');
  }

  console.log(' focus and Enter target the active structured control');
  {
    const t = boot();
    const frames = [];
    t.ctx.requestAnimationFrame = fn => frames.push(fn);
    t.ctx.focusableWithin = host => host.querySelectorAll('input');
    t.descriptors.get('A').fields[0].type = 'int';
    await t.ctx.gdMountRunPane('A');
    const pane = t.doc.querySelector('.execute-popover');
    const input = pane.querySelector('.execute-popover-body input');
    let focused = 0;
    input.focus = () => { focused++; };
    frames.shift()();
    assert(focused === 1, 'a visible, current pane focuses its first structured control once');
    input.value = '7';
    let prevented = false;
    pane.dispatch('keydown', {key: 'Enter', target: input, preventDefault() { prevented = true; }});
    await t.flush();
    assert(prevented && t.posts.length === 1 && t.posts[0].args.x === 7, 'number input Enter submits a typed value once');
    t.ctx.__releasePost();
    await t.flush();
  }

  console.log(' double click on Run submits once; Run comes back after');
  {
    const t = boot();
    await mountA(t);
    const run = t.doc.querySelector('.execute-run-btn');
    run.click();
    run.click();
    await t.flush();
    assert(t.posts.length === 1, 'one POST, got ' + t.posts.length);
    assert(run.disabled === true, 'Run is disabled while the POST is in flight');
    t.ctx.__releasePost();
    await t.flush();
    assert(run.disabled === false, 'Run re-enabled after the run');
  }

  console.log(' effects gate: confirm box toggled mid-submit cannot re-enable Run');
  {
    const t = boot({ effects: true });
    await mountA(t);
    const run = t.doc.querySelector('.execute-run-btn');
    const cb = t.doc.querySelector('.execute-confirm-checkbox');
    cb.checked = true;
    cb.dispatch('change');
    assert(run.disabled === false, 'ticking confirm enables Run');
    run.click();
    await t.flush();
    cb.dispatch('change');
    assert(run.disabled === true, 'still disabled while in flight');
    t.ctx.__releasePost();
    await t.flush();
    assert(run.disabled === false, 'restored through the (ticked) gate');
  }

  console.log(' Cancel is hidden once a pending run turns terminal');
  {
    const t = boot();
    t.setExec(() => ({ status: 'pending', 'execution-id': 'e1' }));
    await mountA(t);
    const cancel = t.doc.querySelector('.execute-cancel-btn');
    t.doc.querySelector('.execute-run-btn').click();
    await t.flush();
    t.ctx.__releasePost();
    await t.flush();
    assert(cancel.style.display === '' && cancel.dataset.execId === 'e1', 'Cancel shown while pending');
    t.setPoll('succeeded');
    t.timers.shift()();
    await t.flush();
    assert(cancel.style.display === 'none', 'Cancel hidden after the run ended');
    assert(cancel.dataset.execId === undefined, 'stale exec id dropped');
  }

  console.log(' overlapping mounts keep the latest structured fields and history');
  {
    const t = boot();
    const [wait, release] = t.hold();
    t.ctx.ensureSubtreeFor = id => id === 'A' ? wait : true;
    const pa = t.ctx.gdMountRunPane('A');
    await t.flush();
    const stale = t.doc.querySelector('.execute-popover');
    await t.ctx.gdMountRunPane('B');
    const field = t.doc.querySelector('textarea[data-run-text]');
    field.value = 'b-val';
    release(true);
    await pa;
    assert(!stale.isConnected && !stale.querySelector('textarea'), 'late subtree never installs controls on A');
    assert(t.doc.querySelector('textarea[data-run-text]') === field, 'B retains the same input and draft');
    assert(t.histories.length === 1 && t.histories[0].id === 'B', 'only B owns a history panel');
    await run(t, {status: 'succeeded', result: 1});
    assert(t.posts.length === 1 && JSON.stringify(t.posts[0].args) === '{"y":"b-val"}',
      'only the current form supplies inputs');
    assert(t.posts[0]['fn-id'] === 'B', 'ran B');
  }

  async function mountA(t) {
    await t.ctx.gdMountRunPane('A');
    t.doc.querySelector('textarea[data-run-text]').value = 'a-val';
  }
  async function run(t, resp) {
    t.setExec(() => resp);
    t.doc.querySelector('.execute-run-btn').click();
    await t.flush();
    t.ctx.__releasePost();
    await t.flush();
  }
  const pollOf = (t) => vm.runInContext('pollState && pollState.execId', t.ctx);

  console.log(' a second pending Run keeps ITS Cancel armed');
  {
    const t = boot();
    await mountA(t);
    const cancel = t.doc.querySelector('.execute-cancel-btn');
    await run(t, { status: 'pending', 'execution-id': 'e1' });
    await run(t, { status: 'pending', 'execution-id': 'e2' });
    assert(cancel.style.display === '', 'Cancel visible for the second pending run');
    assert(cancel.dataset.execId === 'e2', 'Cancel targets e2, got ' + cancel.dataset.execId);
    assert(pollOf(t) === 'e2', 'polling e2');
  }

  console.log(' a stale poll that fails (HTTP / network) leaves the newer run alone');
  for (const mode of ['http', 'throw']) {
    const t = boot();
    await mountA(t);
    const cancel = t.doc.querySelector('.execute-cancel-btn');
    const host = t.doc.querySelector('.execute-result-host');
    await run(t, { status: 'pending', 'execution-id': 'e1' });
    const [held, release] = t.hold();
    t.ctx.__pollHandler = () => held;
    t.timers.shift()();          // e1's first poll goes out and hangs
    await t.flush();
    t.ctx.__pollHandler = null;
    await run(t, { status: 'pending', 'execution-id': 'e2' });
    const before = host.children.length;
    if (mode === 'http') release({ ok: false, status: 500, json: async () => ({}) });
    else release(Promise.reject(new Error('boom')));
    await t.flush();
    assert(pollOf(t) === 'e2', mode + ': e2 still polled, got ' + pollOf(t));
    assert(cancel.dataset.execId === 'e2' && cancel.style.display === '',
      mode + ': e2\'s Cancel still armed');
    assert(host.children.length === before && !host.querySelector('.err'),
      mode + ': no stale error written into the pane');
  }

  console.log(' a stale terminal poll does not paint over the newer run');
  {
    const t = boot();
    await mountA(t);
    const host = t.doc.querySelector('.execute-result-host');
    await run(t, { status: 'pending', 'execution-id': 'e1' });
    const [held, release] = t.hold();
    t.ctx.__partialHandler = () => held;
    t.setPoll('succeeded');
    t.timers.shift()();          // e1 turns terminal; its result partial hangs
    await t.flush();
    t.ctx.__partialHandler = null;
    t.setPoll('pending');
    await run(t, { status: 'pending', 'execution-id': 'e2' });
    release(t.res(null, 'E1-RESULT'));
    await t.flush();
    assert(host.innerHTML !== 'E1-RESULT', 'e1\'s result did not land over e2');
    assert(pollOf(t) === 'e2', 'e2 still polled');
  }

  console.log(' an inline result is not overwritten by an earlier run\'s poll');
  {
    const t = boot();
    await mountA(t);
    const host = t.doc.querySelector('.execute-result-host');
    await run(t, { status: 'pending', 'execution-id': 'e1' });
    await run(t, { status: 'succeeded', 'execution-id': 'e2', result: 2 });
    assert(host.innerHTML.includes('id=e2'), 'e2\'s result shown, got ' + host.innerHTML);
    t.setPoll('succeeded');
    while (t.timers.length) t.timers.shift()();
    await t.flush();
    assert(host.innerHTML.includes('id=e2'), 'still e2 after e1\'s timer fired, got ' + host.innerHTML);
    assert(t.doc.querySelector('.execute-cancel-btn').style.display === 'none',
      'no Cancel for a finished run');
  }

  console.log(' completed inline receipt belongs to the submitted UUID, not a later selection');
  {
    const t = boot();
    await mountA(t);
    const host = t.doc.querySelector('.execute-result-host');
    const fn = {id: 'A'};
    const pending = t.ctx.submitExecution(fn, {}, false, false, false, host,
      t.doc.querySelector('.execute-cancel-btn'));
    await t.flush();
    fn.id = 'B';
    t.ctx.__releasePost();
    await pending;
    assert(t.posts.at(-1)['fn-id'] === 'A', 'request was submitted for A');
    assert(host.gdExecutionFnId === 'A', 'completed receipt remains A despite the later selection');
  }

  console.log(' a late inline partial cannot stamp or repaint a newer completed run');
  {
    const t = boot();
    await mountA(t);
    const host = t.doc.querySelector('.execute-result-host');
    const cancel = t.doc.querySelector('.execute-cancel-btn');
    const [held, release] = t.hold();
    t.ctx.__partialHandler = () => held;
    const first = t.ctx.submitExecution({id: 'A'}, {}, false, false, false, host, cancel);
    await t.flush();
    t.ctx.__releasePost();
    await t.flush();
    t.ctx.__partialHandler = null;
    const second = t.ctx.submitExecution({id: 'B'}, {}, false, false, false, host, cancel);
    await t.flush();
    t.ctx.__releasePost();
    await second;
    const result = host.innerHTML;
    release(t.res(null, 'LATE-A'));
    await first;
    assert(host.gdExecutionFnId === 'B', 'B owns the current receipt');
    assert(host.innerHTML === result, 'late A cannot repaint B');
  }

  console.log(' pending, failed, cancelled and tainted runs clear the prior successful receipt');
  for (const status of ['pending', 'failed', 'cancelled', 'tainted', 'rejected']) {
    const t = boot();
    await mountA(t);
    const host = t.doc.querySelector('.execute-result-host');
    await run(t, {status: 'succeeded', result: 1});
    assert(host.gdExecutionFnId === 'A', status + ': prior success recorded');
    t.doc.querySelector('.execute-run-btn').click();
    await t.flush();
    assert(!host.gdExecutionFnId, status + ': pending request already clears receipt');
    t.setExec(() => ({status, 'execution-id': status === 'pending' ? 'next' : null}));
    t.ctx.__releasePost();
    await t.flush();
    assert(!host.gdExecutionFnId, status + ': no successful receipt synthesized');
  }

  console.log(' a completed poll records its actual row UUID');
  {
    const t = boot();
    await mountA(t);
    const host = t.doc.querySelector('.execute-result-host');
    await run(t, {status: 'pending', 'execution-id': 'poll-row'});
    t.ctx.__pollHandler = () => t.res({status: 'succeeded', 'fn-id': 'actual-row-fn'});
    t.timers.shift()();
    await t.flush();
    assert(host.gdExecutionFnId === 'actual-row-fn', 'poll identity comes from the completed stored row');
  }

  if (fails) { console.error(`✗ ${fails} failed, ${passes} passed`); process.exit(1); }
  console.log(`✓ ${passes} passed`);
})();
