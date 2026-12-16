'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname,
  '../../resources/packages/app/editor/editor-edit-structured-input.js'), 'utf8');

async function run() {
  const requests = [];
  const buttons = new Map();
  let picker;
  let popover;
  let previewError = false;
  const element = () => ({
    setAttribute() {},
    addEventListener(event, callback) {
      if (event === 'click') buttons.set(this.textContent, callback);
    },
  });
  const ctx = vm.createContext({
    API: {api_structured_input_preview: '/preview', api_structured_input_apply: '/apply'},
    dereferenceType: type => type,
    structuredRunValueKind: type => type,
    document: {createElement: element},
    closeInlineEdit() {},
    openFnPicker: config => { picker = config; },
    openInlineEditPopover: config => { popover = config; },
    authFetch: async (url, {body}) => {
      assert.equal(ctx.gdInputWritePending(), url === '/apply');
      requests.push([url, JSON.parse(body)]);
      if (url === '/preview' && previewError) {
        return {ok: false, json: async () => ({ok: false, error: 'Reference is incompatible'})};
      }
      return {ok: true, json: async () => ({ok: true, 'expected-state': 'preview', 'expected-version': 'version'})};
    },
  });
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

  ctx.openStructuredInputPopover({isConnected: true}, target, 'bind', {path: field.path, type: field.type});
  const host = {appendChild() {}};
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
  const send = ctx.authFetch;
  ctx.authFetch = (url, options) => {
    if (url === '/apply') throw new Error('Write interrupted');
    return send(url, options);
  };
  await assert.rejects(() => popover.doSave(control, {isConnected: true}), /Write interrupted/);
  assert.equal(ctx.gdInputWritePending(), false);
}

run().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
