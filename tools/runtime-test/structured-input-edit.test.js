'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname,
  '../../resources/packages/app/editor/editor-edit-structured-input.js'), 'utf8');

async function run() {
  const requests = [];
  let popover;
  const ctx = vm.createContext({
    API: {api_structured_input_preview: '/preview', api_structured_input_apply: '/apply'},
    dereferenceType: type => type,
    structuredRunValueKind: type => type,
    openInlineEditPopover: config => { popover = config; },
    authFetch: async (url, {body}) => {
      requests.push([url, JSON.parse(body)]);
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
  assert.deepEqual(requests, [
    ['/preview', edit],
    ['/apply', {...edit, 'expected-state': 'preview', 'expected-version': 'version'}],
  ]);
}

run().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
