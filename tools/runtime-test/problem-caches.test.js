'use strict';

// editor-problems.js — the problem lenses' caches, with the two JSON
// reads written down as fixtures: per-fn / per-namespace / total counts
// for failed runs and lint findings, and the "not primed until the API
// cache exists" guard. Runs under node's vm; no browser, no stack.

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const EDITOR = path.join(__dirname, '..', '..', 'resources', 'packages', 'app', 'editor');

const NS_APP = 'ns-app';
const NS_LIB = 'ns-lib';
const failures = [
  { 'fn-id': 'f1', 'fn-name': 'a', 'namespace-id': NS_APP, count: 2 },
  { 'fn-id': 'f2', 'fn-name': 'b', 'namespace-id': NS_APP, count: 1 },
  { 'fn-id': 'f3', 'fn-name': 'root-fn', 'namespace-id': null, count: 1 },
];
const lint = [
  { rule: 'duplicate-definition', 'fn-ids': ['f1', 'f4'],
    fns: [{ id: 'f1', name: 'a', ns: 'app' }, { id: 'f4', name: 'd', ns: 'lib' }] },
  { rule: 'unreferenced-private', 'fn-ids': ['f4'],
    fns: [{ id: 'f4', name: 'd', ns: 'lib' }] },
];

let apiReady = true;
const fetched = [];
const ctx = vm.createContext({
  console,
  AbortController,
  window: {addEventListener(name, fn) { if (name === 'gd-auth-changed') this.invalidate = fn; }},
  graphData: { id: 1 },
  isAuthenticated: () => true,
  lookups: { nsPathMap: new Map([[NS_APP, 'app'], [NS_LIB, 'lib']]), nsTypeErrors: new Map([[NS_APP, 3]]) },
  authFetch: (url) => {
    fetched.push(url);
    const body = url.endsWith('/api/failures') ? failures : lint;
    return Promise.resolve({ ok: true, json: () => Promise.resolve(body) });
  },
});
ctx.window.API = { api_failures: '/api/failures', api_lint: '/api/lint' };
ctx.API = ctx.window.API;
vm.runInContext(fs.readFileSync(path.join(EDITOR, 'editor-problems.js'), 'utf8'), ctx, { filename: 'editor-problems.js' });

let fails = 0;
let passes = 0;
function assert(cond, msg) {
  if (cond) { passes += 1; return; }
  fails += 1;
  console.error('  ✗ ' + msg);
}

(async () => {
  console.log(' before priming, every getter reads "unknown", not zero');
  assert(ctx.getFailureTotal() === null, 'failure total null before prime');
  assert(ctx.getLintTotal() === null, 'lint total null before prime');
  assert(ctx.getFailureCountForFnId('f1') === 0, 'per-fn failure count 0 before prime');

  console.log(' loadProblemCaches primes both reads');
  await ctx.loadProblemCaches();
  assert(fetched.length === 2, 'two fetches: ' + fetched.join(','));
  assert(ctx.getFailureTotal() === 4, 'failure total counts RUNS (2+1+1): ' + ctx.getFailureTotal());
  assert(ctx.getFailureCountForFnId('f1') === 2, 'per-fn failure count');
  assert(ctx.nsFailureCount(NS_APP) === 3, 'per-namespace failed runs (2+1)');
  assert(ctx.nsFailureCount(null) === 1, 'root bucket keyed by null');
  assert(ctx.failedNsIds().has(NS_APP) && ctx.failedNsIds().has(null), 'namespaces with failures');

  assert(ctx.getLintTotal() === 2, 'lint total counts FINDINGS');
  assert(ctx.getLintCountForFnId('f4') === 2, 'a fn in two findings counts twice');
  assert(ctx.getLintCountForFnId('f1') === 1, 'a fn in one finding');
  assert(ctx.nsLintCount(NS_LIB) === 1 && ctx.nsLintCount(NS_APP) === 1, 'per-namespace: fns with findings');
  assert(ctx.lintNsIds().has(NS_LIB) && ctx.lintNsIds().has(NS_APP), 'namespaces resolved from dotted paths');
  assert(ctx.getLintRowsForFnId('f4').length === 2, 'rows naming a fn');
  assert(ctx.getTypeErrorTotal() === 3, 'type-error total sums the tree payload');

  console.log(' primeProblemCachesOnce waits for the API cache, then primes once per graph');
  fetched.length = 0;
  ctx.window.API = null;
  ctx.API = null;
  ctx._problemsPrimedGraph = null;
  ctx.primeProblemCachesOnce();
  assert(fetched.length === 0, 'no API cache yet → no fetch, not marked primed');
  ctx.window.API = { api_failures: '/api/failures', api_lint: '/api/lint' };
  ctx.API = ctx.window.API;
  ctx.primeProblemCachesOnce();
  await new Promise((r) => setTimeout(r, 10));
  assert(fetched.length === 2, 'primes once the API cache exists');
  ctx.primeProblemCachesOnce();
  await new Promise((r) => setTimeout(r, 10));
  assert(fetched.length === 2, 'same graph → no second prime');

  fetched.length = 0;
  await ctx.refreshProblemCaches('failures');
  assert(fetched.length === 1 && fetched[0] === '/api/failures', 'a saved run does not reload lint');
  let release;
  const fetch = ctx.authFetch;
  ctx.authFetch = () => new Promise(resolve => { release = resolve; });
  const slow = ctx.loadFailureCounts();
  ctx.authFetch = fetch;
  await ctx.refreshProblemCaches('failures');
  release({ok: true, json: async () => []});
  await slow;
  assert(ctx.getFailureCountForFnId('f1') === 2, 'late startup data cannot erase a newer failure');

  const pending = [];
  ctx.authFetch = (url, opts) => new Promise(resolve => pending.push({url, resolve, signal: opts?.signal}));
  const oldLint = ctx.loadLintRows();
  const newLint = ctx.loadLintRows();
  assert(pending[0].signal.aborted && !pending[1].signal.aborted, 'a new lint read cancels the outdated request');
  pending[1].resolve({ok: true, json: async () => lint});
  await newLint;
  pending[0].resolve({ok: true, json: async () => []});
  await oldLint;
  assert(ctx.getLintTotal() === 2, 'late replies cannot clear fresh lint findings');
  const leaving = ctx.loadProblemCaches();
  ctx.window.invalidate();
  for (const {url, resolve} of pending.slice(2)) {
    resolve({ok: true, json: async () => url.endsWith('lint') ? lint : failures});
  }
  await leaving;
  assert(ctx.getLintTotal() === null && ctx.getFailureTotal() === null, 'old account diagnostics stay cleared');
  assert(!ctx.failedNsIds().size && !ctx.lintNsIds().size, 'old namespace totals stay cleared');

  console.log(fails === 0 ? 'PASS (' + passes + ' assertions)' : 'FAIL (' + fails + ' failed)');
  process.exitCode = fails === 0 ? 0 : 1;
})();
