// Sanctioned personal selection + persisted user HOF binding -> real root
// checker/source exporter -> real editor UI. Package-owned bindings are read
// only. No response interception; exact receipts clean up the throwaway branch.
'use strict';
const assert = require('node:assert/strict');
const {readInput, writeInput} = require('./structured-input-helpers');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');
const {newContext, api, BASE, waitFor, waitForServerHealthy} = require('./edit-test-helpers');
const {undoConfiguration} = require('./configuration-undo-test-helpers');
const {storedRootPlan} = require('./root-plan-test-helpers');
const branchName = 'root-binding-' + randomUUID();
const branchApi = (method, path, body) => api(null, method, path, body, {'X-Graphden-Branch': branchName});
const mainHeaders = {'X-Graphden-Branch': 'main'};
async function valueReference(page, owner, headers) {
  const {occupied} = await readInput(page, owner, headers);
  const fields = occupied.filter(row => row.path.length === 1 && row.path[0] === 'value');
  assert.equal(fields.length, 1, 'one exact value field');
  const [field] = fields;
  assert(field['binding-id'] && field['version-id'] && field['edit-ref']?.id, 'versioned reference is readable');
  return {id: field['binding-id'], version: field['version-id'], target: field['edit-ref'].id};
}
const subtree = (call, id) => call('GET', '/api/graph/entities?scope=subtree&root-id=' + encodeURIComponent(id));
const argument = (fn, name) => fn.args.find(arg => arg.name === name)?.expr;
const keyOf = fn => argument(fn, 'key')?.value?.[2];
function menuView(plan) {
  const byId = new Map(plan.functions.map(fn => [fn.id, fn]));
  const field = plan.functions.find(fn => keyOf(fn) === 'account-menu');
  assert(field, 'real root exposes an account-menu record field');
  let component = byId.get(argument(field, 'value').fn);
  while (component && keyOf(component) !== 'view') component = byId.get(argument(component, 'map')?.fn);
  assert(component, 'account-menu has an ordinary retained view field');
  const value = component.args.find(arg => arg.name === 'value');
  assert.equal(value.expr.kind, 'closure');
  return {owner: component.id, target: value.expr.fn};
}
function successful(result, action) {
  assert(result.ok !== false && (!result.status || result.status < 400), action + ': ' + JSON.stringify(result));
  return result;
}
async function checkedRoot(page) {
  // Fail closed on checker/source/ACL denials. Only pending recheck 409 or
  // the exact retryable policy envelope permits a fresh no-store GET; a
  // refused plan is never used and the original 60-second bound stays fixed.
  let plan;
  const deadline = Date.now() + 60000;
  const ready = await waitFor(async () => {
    const checked = storedRootPlan(await page.evaluate(async () => {
      const response = await authFetch(API.api_ui_root_plan, {cache: 'no-store'});
      const body = await response.json().catch(() => null);
      return {status: response.status, ok: response.ok, body};
    }));
    if (checked.pending) {
      const delay = Math.min(checked.delayMs, Math.max(0, deadline - Date.now()));
      if (delay) await new Promise(resolve => setTimeout(resolve, delay));
      return false;
    }
    if (!checked.plan) return false;
    plan = checked.plan;
    return true;
  }, 60000);
  assert(ready, 'stored root type recheck completed within 60 seconds');
  await page.evaluate(() => gdEditorRoot.reload());
  await page.waitForFunction(() => gdShellMenuGraph.ready && !!gdEditorRoot.componentNow('account-menu'));
  return plan;
}
async function viewTree(page, label) {
  return page.evaluate(label => {
    const g = GraphdenBrowser;
    const runtime = gdEditorRoot.componentNow('account-menu');
    const m = object => new Map(Object.entries(object).map(([key, value]) => [g.keyword(key), value]));
    const output = runtime.run('view', {state: runtime.run('initial', {}),
      theme: m({accent: '#336699', 'canvas-background': '#ffffff'}), server: m({phase: 'idle', label: '', 'branch-name': ''})});
    const tree = g.encode(output.get(g.keyword('common-tree')));
    let matches = 0;
    function replaceLabel(item) {
      if (item[0] === 'vector') return ['vector', item[1].map(replaceLabel)];
      if (item[0] === 'string' && item[1] === label) {
        matches++;
        return ['string', 'Persisted root settings'];
      }
      return item;
    }
    const updated = replaceLabel(tree);
    if (matches !== 1) throw new Error('Expected one settings label in the actual menu');
    return updated;
  }, label);
}
(async () => {
  await waitForServerHealthy();
  const {browser, page} = await newContext(chromium, {boot: false});
  const errors = [], custom = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  let branch, copy, activation, setup, mainBinding, shippedOwner;
  const createFn = async (parent, namespace, suffix, extra = {}) => {
    const name = 'root-' + suffix + '-' + randomUUID();
    successful(await branchApi('POST', '/api/entities/fn', new URLSearchParams({name,
      'parent-ids': parent, 'namespace-id': namespace, ...extra}).toString()), 'create user graph');
    const found = await branchApi('GET', '/api/graph/entities?scope=search&q=' + encodeURIComponent(name));
    const row = found.fns.find(row => row.name === name && row['namespace-id'] === namespace);
    assert(row?.id, 'exact user graph identity is readable');
    custom.push({id: row.id, name: row.name, 'namespace-id': namespace});
    return row;
  };
  const headers = {'X-Graphden-Branch': branchName};
  const bind = async (fn, name, fields) => {
    const receipt = await writeInput(page, {action: 'bind', 'fn-id': fn, path: [name], ...fields}, headers);
    const input = await readInput(page, fn, headers);
    const row = input.occupied.find(field => field['binding-id'] === receipt['binding-id']);
    assert(row, 'exact created binding is readable');
    assert.deepEqual(row.path, [name]);
    assert.equal(row['version-id'], receipt['version-id']);
    return row;
  };
  try {
    branch = successful(await api(null, 'POST', '/api/branches', {name: branchName, 'base-branch-id': 'main'}), 'create isolated branch');
    await page.goto(BASE + '/?branch=' + encodeURIComponent(branchName) + '#core.logic.const');
    await page.waitForFunction(() => window.gdPrefsReady && window.gdPrefOwner && window.gdEditorRoot?.componentNow('account-menu'), null, {timeout: 120000});
    const originalPlan = await checkedRoot(page);
    const shipped = menuView(originalPlan);
    shippedOwner = shipped.owner;
    mainBinding = await valueReference(page, shippedOwner, mainHeaders);
    assert.equal(mainBinding.target, shipped.target, 'shipped reference agrees with the exported closure');
    await page.locator('#auth-lock-btn').click();
    const originalLabel = await page.locator('[role="menuitem"][data-action="settings"]').innerText();
    await page.keyboard.press('Escape');
    const replacementTree = await viewTree(page, originalLabel);

    setup = successful(await branchApi('POST', '/api/ui/configuration/prepare', {home: true}), 'prepare explicit personal home');
    const owner = await page.evaluate(() => gdPrefOwner);
    copy = successful(await branchApi('POST', '/api/ui/components/create/preview',
      {owner, 'namespace-id': null, component: 'account-menu'}), 'preview personal account menu');
    const applied = successful(await branchApi('POST', '/api/ui/components/create/apply', copy.request), 'apply exact copy receipt');
    assert.equal(applied.committed, true);
    assert.deepEqual(applied.manifest, copy.manifest, 'apply confirms the exact personal-copy receipt');
    const view = copy.manifest.roots['menu-id'];
    const graph = await subtree(branchApi, view);
    const parent = graph.fns.find(row => row.id === view);
    assert(copy.manifest.functions.some(row => row.id === view), 'view is owned by the exact personal-copy receipt');
    const callbackA = await createFn(view, parent['namespace-id'], 'original-view', {'lambda-params': '[]'});
    // Derive the new view from the live output, retaining the rest of the record
    // and its dynamic dependencies. The literal keeps keyword and map identities.
    const assoc = originalPlan.primitives.find(primitive => primitive.op === 'assoc');
    assert(assoc, 'generic map update is available');
    const callbackB = await createFn(assoc.id, parent['namespace-id'], 'changed-view', {'lambda-params': '[]'});
    const source = await bind(callbackB.id, 'map', {'ref-fn-id': view});
    assert.equal(source['edit-ref']?.id, view);
    await bind(callbackB.id, 'key', {'value-format': 'tagged', value: ['keyword', null, 'common-tree']});
    await bind(callbackB.id, 'value', {'value-format': 'tagged', value: replacementTree});
    const call = originalPlan.primitives.find(primitive => primitive.op === 'call');
    assert(call, 'generic call ABI is present');
    const wrapper = await createFn(call.id, parent['namespace-id'], 'view-call');
    const hof = await bind(wrapper.id, 'func', {'ref-fn-id': callbackA.id});
    const arg = await bind(wrapper.id, 'arg', {value: null});
    assert.equal(Object.hasOwn(arg, 'edit-value'), true, 'the stored call argument is a pinned literal, including null');
    assert.equal(arg['edit-value'], null);
    assert.equal(arg['edit-ref'] ?? null, null);
    const callbacks = [];
    for (const callback of [callbackA, callbackB]) {
      const stored = (await subtree(branchApi, callback.id)).fns.find(row => row.id === callback.id);
      assert.deepEqual(stored['lambda-params'], [], 'the stored user callback explicitly captures all free inputs');
      callbacks.push({id: callback.id, 'lambda-params': stored['lambda-params']});
    }
    console.log('Stored user HOF fixture: ' + JSON.stringify({wrapper: wrapper.id, callbacks,
      arg: {path: arg.path, 'value-present': Object.hasOwn(arg, 'edit-value'),
        'ref-fn-id': arg['edit-ref']?.id ?? null, 'value-is-null': arg['edit-value'] === null}}));
    const usages = successful(await branchApi('POST', '/api/fns/usages', {'fn-id': view}), 'read view callers');
    assert.equal(usages['truncated?'], false);
    const owned = new Set(copy.manifest.functions.map(row => row.id));
    const callers = [...new Set(usages.usages.map(row => row['fn-id']).filter(id => owned.has(id)))];
    assert.equal(callers.length, 1, 'one view identity owned by the personal copy');
    const terminal = await valueReference(page, callers[0], headers);
    assert.equal(terminal.target, view);
    await writeInput(page, {
      action: 'edit', 'fn-id': callers[0], 'binding-id': terminal.id, 'ref-fn-id': wrapper.id,
    }, headers);
    await page.evaluate(() => gdCaptureUIConfiguration(new AbortController().signal));
    const state = await page.evaluate(() => gdUIConfigurationState());
    const proposal = successful(await branchApi('POST', '/api/ui/configuration/preview', {operation: 'activate', command: {
      'selection-id': copy.manifest.roots['configuration-id'], 'expected-preference': state.preference,
      'expected-configuration-revision': state.revision}}), 'preview sanctioned personal selection');
    const activated = successful(await branchApi('POST', '/api/ui/configuration/apply', proposal.request), 'activate personal graph');
    assert.equal(activated.committed, true);
    activation = proposal;
    await page.evaluate(async () => { await loadGraphData(); gdRefreshUIConfiguration(); });
    const before = await checkedRoot(page);
    const rootGraph = await subtree(branchApi, before.entries.root);
    const [derivedView] = rootGraph.fns.filter(fn => fn['parent-ids']?.includes(wrapper.id));
    assert(derivedView && rootGraph.fns.some(fn => fn.id === wrapper.id),
      'selected ordinary user graph is an ancestor of the migrated view');
    const effectiveView = before.functions.find(fn => fn.id === derivedView.id);
    assert(effectiveView, 'exporter includes the migrated view derived from the selected wrapper');
    assert.equal(argument(effectiveView, 'func').fn, callbackA.id);

    await writeInput(page, {
      action: 'edit', 'fn-id': wrapper.id, 'binding-id': hof['binding-id'], 'ref-fn-id': callbackB.id,
    }, headers);
    const stored = await readInput(page, wrapper.id, headers);
    assert.equal(stored.occupied.find(row => row['binding-id'] === hof['binding-id'])?.['edit-ref']?.id, callbackB.id);
    const changed = await checkedRoot(page);
    assert.equal(argument(changed.functions.find(fn => fn.id === derivedView.id), 'func').fn, callbackB.id,
      'actual checker/export returns the persisted HOF replacement');
    await page.locator('#auth-lock-btn').click();
    await page.getByRole('menuitem', {name: 'Persisted root settings', exact: true}).waitFor();
    await page.keyboard.press('Escape');
    await writeInput(page, {
      action: 'edit', 'fn-id': wrapper.id, 'binding-id': hof['binding-id'], 'ref-fn-id': callbackA.id,
    }, headers);
    await checkedRoot(page);
    await page.locator('#auth-lock-btn').click();
    await page.getByRole('menuitem', {name: originalLabel, exact: true}).waitFor();
    await page.keyboard.press('Escape');
    assert.deepEqual(errors, []);
  } finally {
    try {
      if (activation) assert.equal((await undoConfiguration(page, activation)).ok, true, 'exact activation receipt restores prior selection');
      await page.close();
      if (mainBinding) {
        assert.deepEqual(await valueReference(null, shippedOwner, mainHeaders), mainBinding,
          'shipped main reference and version were never changed');
      }
      const functions = [...(copy?.manifest.functions || []), ...custom];
      if (functions.length) {
        const removed = successful(await branchApi('POST', '/api/functions/delete-batch', {functions}), 'delete exact created graph cohort');
        const acknowledged = new Set([...(removed.deleted || []), ...(removed['already-absent'] || [])]);
        const expected = new Set(functions.map(row => row.id));
        assert.equal(acknowledged.size, expected.size);
        assert([...acknowledged].every(id => expected.has(id)), 'cleanup acknowledges only exact created identities');
      }
      for (const namespace of [...(copy?.manifest.namespaces || [])].reverse()) {
        const removed = await branchApi('DELETE', '/api/entities/ns/' + namespace.id);
        if (removed.status !== 404) successful(removed, 'delete exact copy namespace');
      }
      for (const id of setup?.['changed-namespaces'] || []) {
        assert.equal(id, setup.home.id, 'home cleanup uses only its explicit setup receipt');
        successful(await branchApi('DELETE', '/api/entities/ns/' + id), 'delete explicitly created empty home');
      }
      if (branch) {
        const exact = (await api(null, 'GET', '/api/branches')).branches.find(row => row.name === branchName);
        if (exact) successful(await api(null, 'DELETE', '/api/branches/' + exact.id), 'delete exact test branch');
        const remaining = (await api(null, 'GET', '/api/branches')).branches.find(row => row.name === branchName);
        assert.equal(remaining, undefined, 'the exact test branch is absent after cleanup');
      }
      console.log('Root fixture cleanup PASS: ' + JSON.stringify({branch: branchName,
        functions: functions.length, namespaces: copy?.manifest.namespaces.length || 0,
        activationRestored: !!activation, shippedBindingUnchanged: !!mainBinding}));
    } catch (error) {
      console.error('Root binding fixture cleanup requires review on branch ' + branchName);
      throw error;
    } finally { await browser.close(); }
  }
  console.log('PASS user-owned persisted HOF binding changes real root UI without package writes');
})().catch(error => { console.error(error); process.exitCode = 1; });
