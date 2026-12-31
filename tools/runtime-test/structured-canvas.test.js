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
  ], occupied: [{'display-id': 'nested', 'binding-id': 'input', 'version-id': 'v1', path: ['a.b', 'ref'],
    'edit-ref': {id: 'original'}}]};
  let undo;
  const ctx = vm.createContext({
    gdUndoRecord(entry) { undo = entry.undo; }, async loadGraphData() {},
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
  for (const asset of ['data', 'edit-validation', 'overlay-fn-rows', 'edit-structured-input', 'edit-modes', 'edit-modes-wrap']) {
    vm.runInContext(fs.readFileSync(path.join(__dirname,
      '../../resources/packages/app/editor/editor-' + asset + '.js'), 'utf8'), ctx);
  }
  const slots = await ctx.wrapSlotCandidates({id: 'parent'}, {});
  assert.deepEqual(Array.from(slots, slot => slot.name), ['amount', 'options', 'options.amount']);
  const free = {'fn-id': 'owner', name: 'amount'};
  assert.ok((await ctx.writeBindingFields(free, {value: '0'})).ok);
  assert.deepEqual(calls.splice(0)[1], ['/apply', {action: 'bind', 'fn-id': 'owner',
    path: ['amount'], value: 0, 'expected-state': 'basis'}]);
  assert.deepEqual([...ctx.visibleInputReferences('owner')], ['original']);
  assert.deepEqual([...ctx.visibleInputReferences('other')], []);
  assert.equal(ctx.wouldCycle('original', 'owner', {fnMap: new Map()}).ok, false);
  assert.equal(ctx.wouldCycle('original', 'other', {fnMap: new Map()}).ok, true);
  const arg = ctx.argRowFromNode({fnId: 'owner', sourceArgId: 'nested'});
  assert.deepEqual({...ctx.referenceVariationCommand(arg, 'original')}, {
    action: 'variation', kind: 'own-ref', 'owner-fn-id': 'owner', 'binding-id': 'input',
    'slot-id': 'nested', 'source-fn-id': 'original', 'expected-old-ref-id': 'original',
  });
  assert.equal(ctx.referenceVariationCommand(arg, 'other'), null);
  assert.equal(ctx.referenceVariationCommand({...arg, editable: false}, 'original'), null);
  assert.equal(ctx.referenceVariationCommand({...arg, 'binding-id': null}, 'original'), null);
  assert.equal(arg['binding-id'], 'input');
  assert.equal(arg['ref-id'], 'original');
  assert.equal(arg.name, 'ref');
  assert.equal(ctx.argRowFromNode({fnId: 'other', argId: 'nested'})['binding-id'], undefined);
  const configure = {action: 'configure', 'fn-id': 'owner', path: ['a.b', 'ref']};
  assert.ok((await ctx.writeBindingFields(arg, {terminal: 'true'})).ok);
  assert.deepEqual(calls.splice(0)[1], ['/apply', {...configure, previous: {}, policy: {terminal: true},
    'expected-state': 'basis'}]);
  assert.ok((await undo()).ok);
  assert.deepEqual(calls.splice(0)[1], ['/apply', {...configure, previous: {terminal: true}, policy: {},
    'expected-state': 'basis'}]);
  descriptor.policies = [{path: ['a.b', 'ref'], policy: {required: true}}];
  const current = ctx.argRowFromNode({fnId: 'owner', argId: 'nested'});
  assert.ok((await ctx.writeBindingFields(current, {'type-override-fn-id': 'type'})).ok);
  assert.deepEqual(calls.splice(0)[1], ['/apply', {...configure, previous: {required: true},
    policy: {required: true, 'type-override-fn-id': 'type'}, 'expected-state': 'basis'}]);
  assert.equal(current['ref-id'], 'original');
  const ref = {'ref-fn-id': 'next'};
  assert.ok((await ctx.writeBindingFields(arg, ref)).ok);
  assert.deepEqual(calls.splice(0)[1], ['/apply', {action: 'edit', 'fn-id': 'owner',
    'binding-id': 'input', ...ref, 'expected-state': 'basis', 'expected-version': 'v1'}]);
  version = 'v2';
  assert.equal((await ctx.writeBindingFields(arg, ref)).ok, false);
  assert.deepEqual(calls.splice(0).map(([url]) => url), ['/preview']);
  assert.equal((await ctx.writeBindingFields({...arg, 'ref-id': 'different'}, ref)).ok, false);
  descriptor.occupied[0]['version-id'] = 'v2';
  assert.equal((await ctx.writeBindingFields(arg, ref)).ok, false);
  assert.equal(calls.length, 0);
}

run().catch(error => { console.error(error); process.exitCode = 1; });
