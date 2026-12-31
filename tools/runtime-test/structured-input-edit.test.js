'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname,
  '../../resources/packages/app/editor/editor-edit-structured-input.js'), 'utf8');

// Exercise the real passive projection on initial render and repaint.
{
  const {createDocument} = require('./mini-dom');
  const seen = [];
  let repaint;
  const ctx = vm.createContext({
    document: createDocument(), inlineTypeLabel: String, formatTypeHint: String,
    formatTypeHumanReadable: String, isTypeExpandable: () => false,
    window: {
      gdCanvasTypeStructureGraph: {bind(_owner, callback) { repaint = callback; }},
      gdCreatePassiveCanvas({projection}) {
        return {mount(_owner, _host, surface, facts) {
          const update = data => seen.push(projection(surface, data).label);
          update(facts);
          return {update};
        }};
      },
    },
  });
  for (const asset of ['canvas-values-graph', 'type-expand-render']) {
    vm.runInContext(fs.readFileSync(path.join(__dirname,
      '../../resources/packages/app/editor/editor-' + asset + '.js'), 'utf8'), ctx);
  }
  const row = ctx.buildInlineTypeRow('', 'text', '/bound', null, {}, true);
  assert.equal(row.querySelector('.arg-type-chip').title, 'Type: text');
  repaint();
  assert.deepEqual(seen, ['text', 'text']);
}

async function checkRefreshFence() {
  const {createDocument} = require('./mini-dom');
  const document = createDocument();
  let ready = false;
  let finish;
  const refreshed = new Promise(resolve => { finish = resolve; });
  let opened = 0;
  const ctx = vm.createContext({
    document,
    window: {gdGraphEditsReady: () => ready, gdWaitForGraphReady: () => refreshed},
    openStructuredInputPopover() { opened++; },
  });
  vm.runInContext(fs.readFileSync(path.join(__dirname,
    '../../resources/packages/app/editor/editor-type-expand-render.js'), 'utf8'), ctx);
  function mount(isCurrent) {
    const row = document.createElement('div');
    document.body.appendChild(row);
    ctx.appendStructuredInputAction(row, {isCurrent}, 'remove', 'Remove', {path: ['name']});
    return row.querySelector('button');
  }
  const current = mount(() => true);
  const stale = mount(() => !ready);
  assert.equal(current.disabled, true);
  current.click();
  assert.equal(opened, 0);
  ready = true;
  finish();
  await refreshed;
  assert.equal(stale.disabled, true);
  assert.equal(current.disabled, false);
  current.click();
  assert.equal(opened, 1);
  ready = false;
  current.click();
  assert.equal(opened, 1);
}

async function checkConstraintTypes() {
  const {createDocument} = require('./mini-dom');
  const document = createDocument();
  const previous = {required: true, 'type-override-fn-id': 'before'};
  const persisted = {required: true, 'type-override-fn-id': 'after'};
  const inputPath = ['nested', 'callback'];
  const commands = [];
  let selected, undo;
  const ctx = vm.createContext({
    document, installTabTrap() {},
    window: {addEventListener() {}, gdStructuredInputFor: () => ({policies: [{path: inputPath, policy: previous}]}),
      gdMountBindingBody(owner, text, surface, facts) {
        assert.equal(surface, 'seal-checkbox');
        assert.ok(['required', 'terminal'].includes(facts.key));
        assert.ok(owner.contains(text));
      },
      gdCanvasBindingsGraph: {disposeWithin(owner) { assert.equal(owner, host); }}},
    Option: function() { return document.createElement('option'); },
    loadCompatibleTypeOptions(select, expected) { selected = expected; },
    gdUndoRecord(spec) { undo = spec.undo; },
    loadGraphData() {},
  });
  for (const module of ['editor-edit-modes', 'editor-type-format', 'editor-overlay-type-expand', 'editor-type-expand-render']) {
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../../resources/packages/app/editor', module + '.js'), 'utf8'), ctx);
  }
  vm.runInContext(source, ctx);
  ctx.submitStructuredCommand = async command => {
    commands.push(JSON.parse(JSON.stringify(command)));
    return {ok: true, committed: true, policy: persisted};
  };
  let dialog, picker, host;
  ctx.openInlineEditPopover = config => {
    dialog = config;
    host = document.createElement('div');
    document.body.appendChild(host);
    picker = config.makeControl(host);
  };
  const open = (type, wire) => ctx.openInputPolicyPopover({}, {fnId: 'owner', isCurrent: () => true},
    {path: inputPath, type, 'candidate-type': wire});
  const variable = ['graphden.input/value-variable', 'item'];
  for (const [type, wire] of [['item', variable], [['list', 'item'], ['list', variable]], ['text', undefined]]) {
    open(type, wire);
    assert.deepEqual(selected, wire ?? type);
    assert.equal(host.querySelectorAll('.type-execution-select').length, 0);
  }
  const callback = ['fn', {item: variable}, 'int', [], ['execution-var', 'runtime']];
  const literal = ['refine', 'text', ['=', callback]];
  const wire = ['map', 'keyword', ['fn', {label: literal}, ['list', callback], ['io'], 'unknown']];
  const original = JSON.stringify(wire);
  for (const unsupported of [{callback}, ['tuple', callback], ['union', 'null', callback]]) {
    open(unsupported, unsupported);
    assert.equal(host.querySelectorAll('.type-execution-select').length, 0,
      'unsupported root keeps the named type picker only');
  }
  open(wire, wire);
  assert.deepEqual(host.querySelectorAll('input').map(box => [box.getAttribute('aria-label'), box.checked]),
    [['Seal against descendants', false], ['Require it here', true]]);
  const controls = host.querySelectorAll('.type-execution-select');
  assert.equal(controls.length, 2, 'never treat refinement data as a type');
  assert.equal(controls[0].getAttribute('aria-label'), 'Execution profile for Map value');
  assert.equal(controls[1].getAttribute('aria-label'), 'Execution profile for Map value → Return → Element');
  picker.value = ':reset';
  picker.dispatch('change');
  assert.ok(controls.every(row => row.disabled), 'a replacement type excludes a simultaneous profile edit');
  picker.value = '';
  picker.dispatch('change');
  controls[0].value = 'jvm';
  controls[1].value = 'browser';
  controls[1].dispatch('change');
  assert.equal(picker.disabled, true);
  await dialog.doSave(picker, host);
  const next = ['map', 'keyword', ['fn', {label: literal},
    ['list', ['fn', {item: variable}, 'int', [], ['browser-main']]], ['io'], ['jvm-server']]];
  const target = {action: 'configure', 'fn-id': 'owner', path: inputPath};
  assert.deepEqual(commands.shift(), {...target, previous, policy: {required: true, type: next}});
  assert.equal(JSON.stringify(wire), original);
  await undo();
  assert.deepEqual(commands.shift(), {...target, previous: persisted, policy: previous});
}

async function run() {
  await checkConstraintTypes();
  await checkRefreshFence();
  const requests = [];
  const buttons = new Map();
  let picker;
  let popover;
  let previewError = false;
  let undo;
  let currentVersion = 'version';
  let reloads = 0;
  const element = tag => ({
    tag,
    children: [],
    appendChild(child) { this.children.push(child); },
    setAttribute() {},
    addEventListener(event, callback) {
      if (event === 'click') buttons.set(this.textContent, callback);
    },
  });
  const ctx = vm.createContext({
    API: {api_structured_input_preview: '/preview', api_structured_input_apply: '/apply'},
    dereferenceType: type => type,
    document: {createElement: element, createTextNode: text => ({textContent: text})},
    closeInlineEdit() {},
    openFnPicker: config => { picker = config; },
    openInlineEditPopover: config => { popover = config; },
    gdUndoRecord(spec) { undo = spec.undo; },
    async loadGraphData() { reloads++; },
    authFetch: async (url, {body}) => {
      assert.equal(ctx.gdInputWritePending(), url === '/apply');
      requests.push([url, JSON.parse(body)]);
      if (url === '/preview' && previewError) {
        return {ok: false, json: async () => ({ok: false, error: 'Reference is incompatible'})};
      }
      if (url === '/apply') return {ok: true, json: async () => ({
        ok: true, committed: true, 'version-id': 'written', 'binding-id': 'binding',
      })};
      return {ok: true, json: async () => ({ok: true, 'expected-state': 'preview', 'expected-version': currentVersion})};
    },
  });
  for (const asset of ['web/runtime/graphden-forms.js', 'app/editor/editor-execute-inputs.js']) {
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../../resources/packages', asset), 'utf8'), ctx);
  }
  vm.runInContext(source, ctx);
  const target = {fnId: 'owner', isCurrent: () => true};
  const field = {path: ['profile', 'name'], type: 'text', bindingId: 'binding', versionId: 'version',
    editRef: {id: 'reference', name: 'current'}};

  ctx.openStructuredInputPopover({}, target, 'remove', field);
  await popover.doSave(null, {isConnected: true});
  const remove = {action: 'remove', 'fn-id': 'owner', 'binding-id': 'binding'};
  assert.deepEqual(requests.splice(0), [
    ['/preview', remove],
    ['/apply', {...remove, 'expected-state': 'preview', 'expected-version': 'version'}],
  ]);

  ctx.openStructuredInputPopover({}, target, 'edit', field);
  await popover.doSave(null, {isConnected: true});
  const edit = {action: 'edit', 'fn-id': 'owner', 'binding-id': 'binding', 'ref-fn-id': 'reference'};
  assert.deepEqual(requests.splice(0), [
    ['/preview', edit],
    ['/apply', {...edit, 'expected-state': 'preview', 'expected-version': 'version'}],
  ]);

  const host = {appendChild() {}, insertBefore() {}};
  const variable = ['graphden.input/value-variable', 'element'];
  for (const [type, wire] of [['element', variable], [['list', 'element'], ['list', variable]],
    [['fn', {item: 'element'}, 'text'], ['fn', {item: variable}, 'text']]]) {
    const input = ctx.structuredEditorField({path: field.path, type, 'candidate-type': wire, 'display-type': 'a'});
    ctx.openStructuredInputPopover({isConnected: true}, target, 'bind', input);
    popover.makeControl(host);
    buttons.get('Choose function')();
    assert.deepEqual(picker.expectedType, type);
    assert.deepEqual(picker.candidateType, wire);
    assert.equal(picker.displayType, 'a');
  }
  ctx.openStructuredInputPopover({isConnected: true}, target, 'bind',
    {path: field.path, type: ['fn', {}, 'int', [], ['browser-main']]});
  popover.makeControl(host);
  buttons.get('Choose function')();
  assert.equal(picker.waitForCompatibility, true, 'show the incompatible runtime before binding');
  const constrained = ['refine', 'text', ['matches', '^a']];
  for (const type of [constrained, ['union', 'null', constrained]]) {
    ctx.openStructuredInputPopover({isConnected: true}, target, 'bind', {path: field.path, type});
    popover.makeControl(host);
    buttons.get('Choose function')();
    assert.equal(picker.waitForCompatibility, true, 'explain incompatible refined values before binding');
  }
  ctx.openStructuredInputPopover({isConnected: true}, target, 'bind', {path: field.path, type: field.type});
  popover.makeControl(host);
  buttons.get('Choose function')();
  assert.equal(picker.expectedType, 'text');
  assert.equal(picker.waitForCompatibility, false);
  picker.onPick({id: 'picked', name: 'picked'});
  const control = popover.makeControl(host);
  const bind = {action: 'bind', 'fn-id': 'owner', path: ['profile', 'name'], 'ref-fn-id': 'picked'};
  previewError = true;
  await assert.rejects(() => popover.doSave(control, {isConnected: true}), /Reference is incompatible/);
  assert.deepEqual(requests.splice(0), [['/preview', bind]]);
  previewError = false;
  await popover.doSave(control, {isConnected: true});
  assert.equal(ctx.gdInputWritePending(), false);
  assert.deepEqual(requests, [['/preview', bind], ['/apply', {...bind, 'expected-state': 'preview'}]]);
  requests.length = 0;
  assert.equal((await undo()).ok, false);
  assert.deepEqual(requests.splice(0), [['/preview', remove]]);
  currentVersion = 'written';
  assert.equal((await undo()).ok, true);
  assert.deepEqual(requests.splice(0), [['/preview', remove],
    ['/apply', {...remove, 'expected-state': 'preview', 'expected-version': 'written'}]]);
  assert.equal(reloads, 1);
  currentVersion = 'version';
  const dialog = {isConnected: true};
  const {createDocument} = require('./mini-dom');
  const doc = createDocument();
  const original = ctx.document;
  ctx.document = doc;
  const scalar = (editValue) => {
    const row = doc.createElement('div');
    ctx.openStructuredInputPopover({isConnected: true}, target, 'edit', {...field, editValue, editRef: null,
      type: ['union', 'keyword', 'text', 'null'], scalarModes: ['text', 'keyword', 'null']});
    return popover.makeControl(row);
  };
  const literal = ['keyword', null, 'a/b'];
  const keyword = scalar(literal);
  assert.equal(keyword.value, ':a/b');
  keyword.parentNode.querySelector('button').click();
  picker.onCancel();
  const restored = popover.makeControl(doc.createElement('div'));
  await popover.doSave(restored, dialog);
  assert.deepEqual(requests.splice(0).map(([, body]) => body.value), [literal, literal]);
  restored.value = ':a/changed';
  await popover.doSave(restored, dialog);
  assert.deepEqual(requests.splice(0)[1][1].value, ['keyword', 'a', 'changed']);
  currentVersion = 'written';
  assert.equal((await undo()).ok, true);
  assert.deepEqual(requests.splice(0).map(([, body]) => body.value), [literal, literal]);
  currentVersion = 'version';
  const multiline = scalar('first\nsecond');
  assert.equal(multiline.tagName, 'TEXTAREA');
  await popover.doSave(multiline, dialog);
  assert.equal(requests.splice(0)[1][1].value, 'first\nsecond');
  for (const [type, value] of [['bool', false], ['int', 0], ['numeric', 1.5]]) {
    const row = doc.createElement('div');
    ctx.openStructuredInputPopover({}, target, 'edit', {...field, type: ['union', type, 'null'],
      editValue: null, editRef: null});
    const editor = popover.makeControl(row);
    const toggle = row.querySelectorAll('input').at(-1);
    assert.equal(toggle.checked, true);
    assert.equal(type === 'bool' ? editor.disabled : editor.readOnly, true);
    previewError = true;
    await assert.rejects(() => popover.doSave(editor, dialog), /incompatible/);
    previewError = false;
    assert.equal(requests.splice(0)[0][1].value, null);
    assert.equal(type === 'bool' ? editor.disabled : editor.readOnly, true);
    toggle.checked = false;
    toggle.dispatch('change');
    assert.equal(type === 'bool' ? editor.disabled : editor.readOnly, false);
    editor.value = String(value);
    await popover.doSave(editor, dialog);
    assert.deepEqual(requests.splice(0).map(([, body]) => body.value), [value, value]);
  }
  ctx.document = original;
  const editValue = (type, editValue) => {
    ctx.openStructuredInputPopover({}, target, 'edit', {...field, type, editValue, editRef: null});
    return popover.makeControl(host);
  };
  const id = '1c60852a-f25e-4e50-a599-078ede2f0de3';
  const uuid = editValue('uuid', ['uuid', id]);
  assert.equal(uuid.value, id);
  uuid.value = 'wrong';
  assert.match((await popover.doSave(uuid, dialog)).error, /UUID/);
  assert.equal(requests.length, 0);
  uuid.value = id.toUpperCase();
  await popover.doSave(uuid, dialog);
  assert.deepEqual(requests[0][1].value, ['uuid', id]);
  assert.equal(requests[1][1]['value-format'], 'tagged');
  requests.length = 0;
  const record = ['map', [
    [['keyword', null, 'name'], ['string', 'false']],
    [['keyword', null, 'details'], ['vector', [['int', 0], ['bool', false], ['nil']]]],
  ]];
  assert.deepEqual(JSON.parse(JSON.stringify(ctx.structuredJsonDraft(record))), {name: 'false', details: [0, false, null]});
  for (const key of [['string', 'name'], ['keyword', 'ns', 'name'], ['int', 0], ['keyword', null, 'ns/name']]) {
    assert.equal(ctx.structuredJsonDraft(['map', [[key, ['bool', true]]]]), undefined);
  }
  assert.equal(ctx.structuredJsonDraft(['map', [record[1][0], record[1][0]]]), undefined);
  assert.equal(ctx.structuredJsonDraft(['vector', [['set', []]]]), undefined);
  for (const type of ['sequence', ['union', 'null', 'sequence'], ['list', 'any']]) {
    assert.deepEqual(Array.from(ctx.structuredJsonType(type)), ['list', 'any']);
    assert.throws(() => ctx.structuredJsonCommand('not an array', type), /JSON array/);
    const draft = ctx.structuredJsonDraft(['vector', [['string', 'a'], ['bool', false]]], type);
    assert.deepEqual(Array.from(draft), ['a', false]);
  }
  const setType = {tags: ['union', 'null', ['set', 'keyword']]};
  const tags = {tags: [':a', ':ns/b']};
  const setWire = ctx.structuredJsonCommand(tags, setType);
  assert.equal(setWire['value-format'], 'tagged');
  assert.equal(setWire.value[1][0][1][0], 'set');
  assert.deepEqual(JSON.parse(JSON.stringify(ctx.structuredJsonDraft(setWire.value, setType))), tags);
  assert.throws(() => ctx.structuredJsonCommand({tags: [':a', 'a']}, setType), /Duplicate set member/);
  assert.throws(() => ctx.structuredJsonCommand({tags: {}}, setType), /JSON array/);
  assert.equal(ctx.structuredJsonDraft(['vector', []], ['set', 'text']), undefined);
  assert.equal(ctx.structuredJsonDraft(['set', []], ['list', 'text']), undefined);
  ctx.openStructuredInputPopover({}, target, 'edit', {...field, type: {name: 'text', details: ['list', 'any']},
    editValue: record, editValueFormat: 'tagged', editRef: null});
  let format;
  const recordInput = popover.makeControl({...host, insertBefore(child) { format = child; }});
  assert.equal(format.value, '');
  const plain = {name: 'false', details: [0, false, null]};
  assert.deepEqual(JSON.parse(recordInput.value), plain);
  await popover.doSave(recordInput, dialog);
  assert.deepEqual(requests[1][1].value, plain);
  assert.equal(Object.hasOwn(requests[1][1], 'value-format'), false);
  requests.length = 0;
  // Nested UUIDs and text-keyed headers stay ordinary JSON in the editor.
  // Preview and apply must both receive the same lossless typed value.
  const rowType = {rows: ['list', {id: ['union', 'null', 'uuid'], ratio: 'float'}], headers: ['map', 'text', 'text']};
  const json = {rows: [{id, ratio: 1.25}, {id: null}], headers: {'Content-Type': 'text/plain', 'x/y': 'a'}};
  const wire = ['map', [
    [['keyword', null, 'rows'], ['vector', [
      ['map', [[['keyword', null, 'id'], ['uuid', id]], [['keyword', null, 'ratio'], ['float', '1.25']]]],
      ['map', [[['keyword', null, 'id'], ['nil']]]],
    ]]],
    [['keyword', null, 'headers'], ['map', [
      [['string', 'Content-Type'], ['string', 'text/plain']],
      [['string', 'x/y'], ['string', 'a']],
    ]]],
  ]];
  const compoundHost = {...host, insertBefore(child) { format = child; }};
  ctx.openStructuredInputPopover({}, target, 'bind', {path: ['payload'], type: rowType});
  const payload = popover.makeControl(compoundHost);
  payload.value = JSON.stringify({...json, rows: [{id: 'bad'}]});
  assert.match((await popover.doSave(payload, dialog)).error, /Field "rows".*Item 1.*Field "id".*UUID/);
  assert.equal(requests.length, 0);
  payload.value = String.raw`{"rows":[{"id":null,"\u0069d":null}]}`;
  assert.match((await popover.doSave(payload, dialog)).error, /Duplicate JSON/);
  assert.equal(requests.length, 0);
  payload.value = JSON.stringify(json);
  await popover.doSave(payload, dialog);
  assert.deepEqual(requests[0][1].value, wire);
  assert.deepEqual(requests[1][1].value, wire);
  assert.equal(requests[0][1]['value-format'], 'tagged');
  requests.length = 0;
  ctx.openStructuredInputPopover({}, target, 'edit', {...field, type: rowType,
    editValue: wire, editValueFormat: 'tagged', editRef: null});
  const reopened = popover.makeControl(compoundHost);
  assert.equal(format.value, '');
  assert.deepEqual(JSON.parse(reopened.value), json);
  reopened.value = '{"headers":{"private":10}}';
  assert.equal((await popover.doSave(reopened, dialog)).error, 'Field "headers". Entry 1. Enter a string.');
  reopened.value = '{"headers":[]}';
  assert.match((await popover.doSave(reopened, dialog)).error, /Field "headers".*JSON object/);
  reopened.value = '{"headers":{"x":"first","x" : "second"}}';
  assert.match((await popover.doSave(reopened, dialog)).error, /Duplicate JSON/);
  assert.equal(requests.length, 0);
  reopened.value = JSON.stringify({...json, headers: {'Content-Type': 'application/json'}});
  await popover.doSave(reopened, dialog);
  assert.deepEqual(requests[1][1].value[1][1][1], ['map', [[['string', 'Content-Type'], ['string', 'application/json']]]]);
  assert.equal(requests[1][1]['value-format'], 'tagged');
  requests.length = 0;
  assert.equal(ctx.structuredJsonDraft(wire, {rows: 'any', headers: ['map', 'text', 'text']}), undefined);
  assert.equal(ctx.structuredJsonDraft(record, ['map', 'text', 'any']), undefined);
  for (const tag of [['float', '1.0'], ['float', '-0.0'], ['float32', '0.5'], ['float', 'Infinity']]) {
    assert.equal(ctx.structuredJsonDraft(tag, 'float'), undefined);
  }
  assert.equal(ctx.structuredJsonDraft(['float', '1.25'], 'any'), undefined);
  assert.equal(ctx.structuredJsonDraft(['float', '2.5E-5'], ['union', 'null', 'numeric']), 0.000025);
  assert.deepEqual(JSON.parse(JSON.stringify(ctx.structuredJsonCommand([0.75], ['list', 'float']))), {value: [0.75]});
  assert.throws(() => ctx.structuredJsonCommand({id, ratio: 1.25}, {id: 'uuid'}), /Tagged JSON/);
  assert.deepEqual(Object.keys(ctx.structuredJsonCommand({id}, {id: ['union', 'text', 'uuid']})), ['value']);
  const idMap = ['map', 'uuid', ['list', 'text']];
  const typedKeys = ctx.structuredJsonCommand({[id]: ['name']}, idMap);
  assert.deepEqual(JSON.parse(JSON.stringify(typedKeys.value)), ['map', [[['uuid', id], ['vector', [['string', 'name']]]]]]);
  assert.deepEqual(JSON.parse(JSON.stringify(ctx.structuredJsonDraft(typedKeys.value, idMap))), {[id]: ['name']});
  assert.throws(() => ctx.structuredJsonCommand({[id]: [], [id.toUpperCase()]: []}, idMap), /Duplicate UUID/);
  ctx.openStructuredInputPopover({}, target, 'bind', {path: ['steps'], type: 'sequence'});
  format = null;
  const sequence = popover.makeControl(compoundHost);
  assert.equal(format.children[0].textContent, 'List (JSON array)');
  sequence.value = '"single"';
  assert.match((await popover.doSave(sequence, dialog)).error, /JSON array/);
  const methods = ['list', 'keyword'];
  const verbs = ['vector', [['keyword', null, 'get'], ['keyword', 'custom', 'verb']]];
  const methodDraft = ctx.structuredJsonDraft(verbs, methods);
  assert.deepEqual(Array.from(methodDraft), [':get', ':custom/verb']);
  assert.deepEqual(JSON.parse(JSON.stringify(ctx.structuredJsonCommand(methodDraft, methods).value)), verbs);
  assert.equal(ctx.structuredJsonDraft(['vector', [['keyword', null, 'custom/verb']]], methods), undefined);
  assert.throws(() => ctx.structuredJsonCommand([':'], methods), /keyword/);
  ctx.openStructuredInputPopover({}, target, 'bind', {path: ['version-data-fields'], type: methods});
  const list = popover.makeControl(compoundHost);
  assert.equal(list.placeholder, '[":id", ":name"]');
  assert.equal(format.children[0].textContent, 'List (JSON array)');
  list.value = '{"name":true}';
  assert.match((await popover.doSave(list, dialog)).error, /JSON array/);
  list.value = '[":id",false]';
  assert.match((await popover.doSave(list, dialog)).error, /Item 2.*keyword/);
  assert.equal(requests.length, 0);
  list.value = JSON.stringify(methodDraft);
  await popover.doSave(list, dialog);
  assert.deepEqual(requests[0][1].value, verbs);
  assert.deepEqual(requests[1][1].value, verbs);
  requests.length = 0;
  for (const [type, invalid, message] of [
    ['int', 1.5, /Item 2.*integer/], ['numeric', false, /Item 2.*number/],
    ['float', '3', /Item 2.*number/], ['bool', 0, /Item 2.*true or false/], ['text', {}, /Item 2.*string/],
  ]) {
    ctx.openStructuredInputPopover({}, target, 'bind', {path: ['items'], type: ['list', ['union', 'null', type]]});
    const control = popover.makeControl(compoundHost);
    control.value = JSON.stringify([null, invalid]);
    assert.match((await popover.doSave(control, dialog)).error, message);
    assert.equal(requests.length, 0);
  }
  const flag = editValue('bool', false);
  assert.equal(flag.tag, 'select');
  assert.equal(flag.value, 'false');
  assert.deepEqual(flag.children.map(option => option.value), ['', 'true', 'false']);
  flag.value = '';
  assert.equal((await popover.doSave(flag, dialog)).ok, false);
  assert.equal(requests.length, 0);
  flag.value = 'false';
  await popover.doSave(flag, dialog);
  assert.equal(requests[0][1].value, false);
  assert.equal(requests[1][1].value, false);
  assert.equal(flag.disabled, false);
  requests.length = 0;

  const integer = editValue('int', 0);
  assert.equal(integer.type, 'number');
  assert.equal(integer.step, '1');
  for (const raw of ['9007199254740993', '0.5', '1e500', '1e-500', '1.0000000000000001', '9007199254740990.1']) {
    integer.value = raw;
    assert.equal((await popover.doSave(integer, dialog)).ok, false);
  }
  assert.equal(requests.length, 0);
  for (const [raw, value] of [['1.000', 1], ['-1.20e1', -12], ['.5E+1', 5], ['1200e-2', 12], ['0e-500', 0]]) {
    assert.equal(ctx.readStructuredValue({value: raw}, 'int').value, value);
  }
  integer.value = '0';
  await popover.doSave(integer, dialog);
  assert.equal(requests[1][1].value, 0);
  assert.match(ctx.readStructuredValue({value: '{"profile":[1e500]}'}, 'json').error, /finite/);
  assert.equal(ctx.readStructuredValue({value: '1.75'}, 'number').value, 1.75);
  for (const kind of ['json', 'any']) {
    for (const raw of ['1e-500', '1.0000000000000001', '9007199254740990.1']) {
      assert.match(ctx.readStructuredValue({value: '{"rows":[{"count":' + raw + '}]}'}, kind).error, /integer/);
    }
    const quoted = ['1e-500', 'quote "9007199254740993"', 'slash \\', {x: 0.125}];
    assert.equal(JSON.stringify(ctx.readStructuredValue({value: JSON.stringify(quoted)}, kind).value), JSON.stringify(quoted));
    assert.equal(ctx.readStructuredValue({value: '[0e-500,1200e-2]'}, kind).value[1], 12);
    assert.match(ctx.readStructuredValue({value: '{"count":[9007199254740993]}'}, kind).error, /integer/);
    assert.match(ctx.readStructuredValue({value: '["int",-9007199254740993]'}, kind).error, /integer/);
    assert.equal(ctx.readStructuredValue({value: '{"count":9007199254740991}'}, kind).value.count, Number.MAX_SAFE_INTEGER);
    assert.equal(ctx.readStructuredValue({value: '"9007199254740993"'}, kind).value, '9007199254740993');
  }
  const send = ctx.authFetch;
  ctx.authFetch = (url, options) => {
    if (url === '/apply') throw new Error('Write interrupted');
    return send(url, options);
  };
  await assert.rejects(() => popover.doSave(integer, dialog), /Write interrupted/);
  assert.equal(ctx.gdInputWritePending(), false);
}

run().catch(error => {
  console.error(error);
  process.exitCode = 1;
});

{
  const document = require('./mini-dom').createDocument();
  const context = vm.createContext({
    document,
    readStructuredValue: input => ({value: Number(input.value)}),
    validateLiteralAgainstType: value => ({ok: value >= 0, message: 'Expected a non-negative number'}),
  });
  vm.runInContext(source, context);
  const host = document.createElement('div');
  const input = document.createElement('input');
  input.value = '-1';
  const toggle = document.createElement('input');
  const validate = context.structuredRefinementStatus(host, input, 'number', 'number', toggle);
  const status = host.querySelector('span');
  assert.equal(input.getAttribute('aria-describedby'), status.id);
  assert.equal(input.getAttribute('aria-invalid'), 'true');
  assert.equal(validate(), 'Expected a non-negative number');
  toggle.checked = true;
  toggle.dispatchEvent({type: 'change'});
  assert.equal(status.hidden, true);
  assert.equal(input.getAttribute('aria-invalid'), null);
  assert.equal(validate(), null);
  toggle.checked = false;
  toggle.dispatchEvent({type: 'change'});
  assert.equal(status.hidden, false);
  assert.equal(input.getAttribute('aria-invalid'), 'true');
  input.value = '2';
  input.dispatchEvent({type: 'input'});
  assert.equal(input.getAttribute('aria-invalid'), null);
  assert.equal(status.textContent, '✓ Valid');
}
