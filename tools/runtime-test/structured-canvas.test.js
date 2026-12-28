'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

async function run() {
  const calls = [];
  let version = 'v1';
  const descriptor = {status: 'available', fields: [
    {name: 'amount', type: 'int', 'bind-path': ['amount']},
    {name: 'options', fields: [{name: 'amount', type: 'int'}]},
    {name: 'callback', kind: 'reference-inputs', fields: [{name: 'hidden'}]},
  ], occupied: [{'binding-id': 'input', 'version-id': 'v1', path: ['a.b', 'ref'],
    'edit-ref': {id: 'original'}}]};
  const ctx = vm.createContext({
    window: {gdStructuredInputFor: id => id === 'owner' ? descriptor : null},
    installTabTrap() {}, document: {addEventListener() {}}, dereferenceType: t => t,
    API: {api_graph_entities: '/entities', api_structured_input_preview: '/preview', api_structured_input_apply: '/apply'},
    async authFetch(url, options) {
      if (url === '/entities?scope=subtree&root-id=parent') {
        return {ok: true, json: async () => ({fns: [{id: 'parent', 'structured-input': descriptor}]})};
      }
      calls.push([url, JSON.parse(options.body)]);
      return {ok: true, json: async () => url === '/preview'
        ? {ok: true, 'expected-version': version, 'expected-state': 'basis'}
        : {ok: true, committed: true, 'version-id': 'v2', 'binding-id': 'input'}};
    },
  });
  for (const asset of ['edit-structured-input', 'edit-modes', 'edit-modes-wrap']) {
    vm.runInContext(fs.readFileSync(path.join(__dirname,
      '../../resources/packages/app/editor/editor-' + asset + '.js'), 'utf8'), ctx);
  }
  const slots = await ctx.wrapSlotCandidates({id: 'parent'}, {});
  assert.deepEqual(Array.from(slots, slot => slot.name), ['amount', 'options', 'options.amount']);
  const free = {'fn-id': 'owner', name: 'amount'};
  assert.ok((await ctx.writeBindingFields(free, {value: '0'})).ok);
  assert.deepEqual(calls.splice(0)[1], ['/apply', {action: 'bind', 'fn-id': 'owner',
    path: ['amount'], value: 0, 'expected-state': 'basis'}]);
  const arg = {'fn-id': 'owner', 'binding-id': 'input', 'ref-id': 'original'};
  const ref = {'ref-fn-id': 'next'};
  assert.ok((await ctx.writeBindingFields(arg, ref)).ok);
  assert.deepEqual(calls.splice(0)[1], ['/apply', {action: 'edit', 'fn-id': 'owner',
    'binding-id': 'input', ...ref, 'expected-state': 'basis', 'expected-version': 'v1'}]);
  version = 'v2';
  assert.equal((await ctx.writeBindingFields(arg, ref)).ok, false);
  assert.deepEqual(calls.splice(0).map(([url]) => url), ['/preview']);
  assert.equal((await ctx.writeBindingFields({...arg, 'ref-id': 'different'}, ref)).ok, false);
  assert.equal(calls.length, 0);
}

run().catch(error => { console.error(error); process.exitCode = 1; });
