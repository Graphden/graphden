'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(require('node:path').join(__dirname, '../../resources/packages/app/editor/editor-tour-cleanup.js'), 'utf8');
function fixture(overrides = {}) {
  const ctx = vm.createContext({...overrides});
  vm.runInContext(source, ctx);
  return ctx;
}
test('owned dependents precede parent and input type dependencies; outside IDs never enter cleanup', () => {
  const ctx = fixture();
  const entries = ['leaf', 'middle', 'root'].map(id => ({id}));
  const graph = {fns: [{id: 'root', 'parent-ids': ['middle', 'outside']},
    {id: 'middle', 'input-type-fn-id': 'leaf'}]};
  const ordered = ctx._tourOrderFnDeletes(entries, graph);
  assert.deepEqual(Array.from(ordered, x => x.id), ['root', 'middle', 'leaf']);
  assert(ordered.every(x => entries.includes(x)), 'the hint cannot manufacture deletion authority');
});
test('cycles and missing data retain exact entries for ordinary retry/refusal', () => {
  const ctx = fixture();
  const entries = [{id: 'a'}, {id: 'b'}];
  assert.equal(ctx._tourOrderFnDeletes(entries, {}), entries);
  const ordered = ctx._tourOrderFnDeletes(entries, {fns: [{id: 'a', 'parent-ids': ['b']},
    {id: 'b', 'parent-ids': ['a']}]});
  assert.deepEqual(Array.from(ordered, x => x.id), ['a', 'b']);
});
test('a single receipt needs no ordering read', async () => {
  const entries = [{id: 'root', creation: 'create-only-manifest', 'cleanup-order-root-id': 'root'}];
  let reads = 0;
  const ctx = fixture({API: {api_graph_entities: '/graph'}, authFetch: async () => { reads++; }});
  assert.equal(await ctx._tourFnDeleteOrder(entries), entries);
  assert.equal(reads, 0);
});
test('private references are retried after their callers have been removed', async () => {
  const entries = ['caller', 'target'].map(id => ({type: 'fn', id, name: id, 'namespace-id': 'ns'}));
  const attempts = [];
  const ctx = fixture({API: {api_entities_type_id: (_type, id) => id},
    authFetch: async id => ({ok: true, json: async () => entries.find(row => row.id === id)}),
    authMutate: async (_method, id) => {
      attempts.push(id);
      return {ok: id === 'caller' || attempts.includes('caller')};
    }});
  assert.equal((await ctx._tourDeleteFns(entries)).length, 0);
  assert.deepEqual(attempts, ['target', 'caller', 'target']);
});
test('one owned scoped read changes order but every DELETE retains fresh receipt identity guards', async () => {
  const reads = [], deletes = [];
  const entries = [{type: 'fn', id: 'dependency', name: 'dependency', 'namespace-id': 'ns',
    creation: 'create-only-manifest', 'cleanup-order-root-id': 'root'},
  {type: 'fn', id: 'root', name: 'root', 'namespace-id': 'ns',
    creation: 'create-only-manifest', 'cleanup-order-root-id': 'root'}];
  const ctx = fixture({API: {api_graph_entities: '/graph', api_entities_type_id: (_type, id) => '/fn/' + id},
    authFetch: async (url, options) => {
      reads.push(url);
      if (url.startsWith('/fn/')) assert.equal(options.cache, 'no-store');
      if (url.startsWith('/fn/')) return {ok: true, json: async () => entries.find(x => x.id === url.slice(4))};
      return {ok: true, json: async () => ({fns: entries.map(x => ({...x, 'parent-ids': x.id === 'root' ? ['dependency'] : []}))})};
    }, authMutate: async (_method, url) => { deletes.push(url); return {ok: true}; }});
  assert.equal((await ctx._tourDeleteFns(entries.reverse())).length, 0);
  assert.deepEqual(deletes, ['/fn/root', '/fn/dependency']);
  assert.equal(reads.length, 3, 'one ordering read plus each ordinary identity read');
  assert.deepEqual(reads, ['/graph?scope=subtree&root-id=root', '/fn/root', '/fn/dependency']);
});

test('identity read fails closed on denied, mismatched and malformed responses; only 404 means absent', async () => {
  const entry = {id: 'owned', name: 'same-name', 'namespace-id': null};
  for (const response of [
    {ok: false, status: 403},
    {ok: false, status: 404, json: async () => ({error: 'branch-not-found'})},
    {ok: true, json: async () => ({...entry, id: 'replacement'})},
    {ok: true, json: async () => ({...entry, name: 'renamed'})},
    {ok: true, json: async () => ({...entry, 'namespace-id': 'moved'})},
    {ok: true, json: async () => null},
  ]) {
    const ctx = fixture({API: {api_entities_type_id: () => '/identity'}, authFetch: async () => response});
    await assert.rejects(ctx._tourFnIdForCreation(entry));
  }
  const ctx = fixture({API: {api_entities_type_id: () => '/identity'}, authFetch: async () => ({ok: false, status: 404, json: async () => ({error: 'function-not-found'})})});
  assert.equal(await ctx._tourFnIdForCreation(entry), null);
});
