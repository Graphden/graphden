// Sanctioned personal selection + persisted user HOF binding -> real root
// checker/source exporter -> real editor UI. Package-owned bindings are read
// only. No response interception; exact receipts clean up the throwaway branch.
'use strict';
const assert = require('node:assert/strict');
const {readInput, writeInput} = require('./structured-input-helpers');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');
const {newContext, api, nodeApi, BASE, waitFor, waitForServerHealthy} = require('./edit-test-helpers');
const {undoConfiguration} = require('./configuration-undo-test-helpers');
const {storedRootPlan} = require('./root-plan-test-helpers');
const branchName = 'root-binding-' + randomUUID();
const branchApi = (method, path, body) => api(null, method, path, body, {'X-Graphden-Branch': branchName});
const mainHeaders = {'X-Graphden-Branch': 'main'};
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
async function rootPlan(fetchPlan) {
  // Fail closed on checker/source/ACL denials. Only pending recheck 409 or
  // the exact retryable policy envelope permits a fresh no-store GET; a
  // refused plan is never used and the original 60-second bound stays fixed.
  let plan;
  const deadline = Date.now() + 60000;
  const ready = await waitFor(async () => {
    const checked = storedRootPlan(await fetchPlan());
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
  return plan;
}
async function shippedMenu() {
  const plan = await rootPlan(async () => {
    const response = await nodeApi('GET', '/api/ui/root/plan', undefined, {...mainHeaders, 'Cache-Control': 'no-store'});
    return {status: response.status, ok: response.ok, body: await response.json()};
  });
  const menu = menuView(plan);
  const input = await readInput(null, menu.owner, mainHeaders);
  assert.equal(input.occupied, undefined, 'package fields expose no edit receipts');
  const fields = input['bound-fields'].filter(row => row.path.length === 1 && row.path[0] === 'value');
  assert.equal(fields.length, 1, 'one read-only value field');
  return {menu, fields, source: plan.functions.find(fn => fn.id === menu.owner)};
}
async function checkedRoot(page) {
  const plan = await rootPlan(() => page.evaluate(async () => {
      const response = await authFetch(API.api_ui_root_plan, {cache: 'no-store'});
      const body = await response.json().catch(() => null);
      return {status: response.status, ok: response.ok, body};
    }));
  await page.evaluate(() => gdEditorRoot.reload());
  await page.waitForFunction(() => gdShellMenuGraph.ready && !!gdEditorRoot.componentNow('account-menu'));
  return plan;
}
(async () => {
  await waitForServerHealthy();
  const {browser, page} = await newContext(chromium, {boot: false});
  const errors = [], custom = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  let branch, copy, activation, setup, mainBinding;
  const createFn = async (parent, namespace, suffix, extra = {}) => {
    const name = 'root-' + suffix + '-' + randomUUID();
    const response = await nodeApi('POST', '/api/entities/fn', new URLSearchParams({name,
      'parent-ids': parent, 'namespace-id': namespace}).toString(), {'X-Graphden-Branch': branchName});
    await response.text();
    assert(response.ok, 'create user graph HTTP ' + response.status);
    const id = response.headers.get('X-Graphden-Created-Id');
    assert(id, 'user graph creation confirms the identity');
    custom.push({id, name, 'namespace-id': namespace});
    if (Object.keys(extra).length) {
      successful(await branchApi('PUT', '/api/entities/fn/' + id, new URLSearchParams(extra).toString()),
        'configure user callback');
    }
    const row = (await subtree(branchApi, id)).fns.find(fn => fn.id === id);
    assert.equal(row?.name, name);
    assert.equal(row['namespace-id'], namespace);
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
    mainBinding = await shippedMenu();
    assert.deepEqual(mainBinding.menu, shipped, 'branch starts with the shipped main closure');
    await page.locator('#auth-lock-btn').click();
    const originalLabel = await page.locator('[role="menuitem"][data-action="settings"]').innerText();
    await page.keyboard.press('Escape');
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
    const pass = originalPlan.primitives.find(primitive => primitive.op === 'const');
    assert(pass, 'generic pass-through is available');
    const settings = copy.manifest.functions.find(row => row.name === 'settings-row');
    assert(settings && graph.fns.some(row => row.id === settings.id), 'the personal menu owns its settings row');
    const input = await readInput(page, settings.id, headers);
    const children = input.occupied.filter(field => field.path.length === 1 && field.path[0] === 'children');
    assert.equal(children.length, 1, 'one settings child list');
    const [label] = children;
    assert(label['binding-id'] && label['version-id'], 'the child list has a precise version');
    const callbackA = await createFn(pass.id, parent['namespace-id'], 'original-label', {'lambda-params': '[]'});
    const callbackB = await createFn(pass.id, parent['namespace-id'], 'changed-label', {'lambda-params': '[]'});
    const labelList = text => ({'value-format': 'tagged', value: ['vector', [['string', text]]]});
    await bind(callbackA.id, 'value', labelList(originalLabel));
    await bind(callbackB.id, 'value', labelList('Persisted root settings'));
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
    await writeInput(page, {
      action: 'edit', 'fn-id': settings.id, 'binding-id': label['binding-id'], 'ref-fn-id': wrapper.id,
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
    assert(rootGraph.fns.some(fn => fn.id === wrapper.id), 'selected root reaches the user graph');
    const exported = before.functions.find(fn => fn.id === wrapper.id);
    assert(exported, 'exporter includes the selected wrapper');
    assert.equal(argument(exported, 'func').fn, callbackA.id);

    await writeInput(page, {
      action: 'edit', 'fn-id': wrapper.id, 'binding-id': hof['binding-id'], 'ref-fn-id': callbackB.id,
    }, headers);
    const stored = await readInput(page, wrapper.id, headers);
    assert.equal(stored.occupied.find(row => row['binding-id'] === hof['binding-id'])?.['edit-ref']?.id, callbackB.id);
    const changed = await checkedRoot(page);
    assert.equal(argument(changed.functions.find(fn => fn.id === wrapper.id), 'func').fn, callbackB.id,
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
  } catch (error) {
    console.error('Root binding check failed:', error.message);
    throw error;
  } finally {
    try {
      if (activation) assert.equal((await undoConfiguration(page, activation)).ok, true, 'exact activation receipt restores prior selection');
      await page.close();
      if (mainBinding) {
        assert.deepEqual(await shippedMenu(), mainBinding,
          'shipped main closure, declaration and source stayed unchanged');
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
