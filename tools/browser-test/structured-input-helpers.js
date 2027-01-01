'use strict';

const assert = require('node:assert/strict');
const {api, BASE, newContext, nodeApi} = require('./edit-test-helpers');

// Use the editor's public contract, including the branch and the exact
// preview receipt. Never retry a failed write with a different version.
async function writeInput(page, command, headers = {}) {
  const owner = command['fn-id'];
  assert.ok(owner, 'expected an input owner');
  const preview = await api(page, 'POST', '/api/structured-input/preview', command, headers);
  assert.equal(preview.ok, true, 'input preview failed (HTTP ' + preview.status + ')');
  assert.equal(preview['fn-id'], owner);
  assert.ok(preview['expected-state'], 'missing input preview state');
  const proposal = {...command, 'expected-state': preview['expected-state']};
  if (command['binding-id']) {
    assert.equal(preview['binding-id'], command['binding-id']);
    assert.ok(preview['expected-version'], 'missing binding version');
    proposal['expected-version'] = preview['expected-version'];
  }
  const receipt = await api(page, 'POST', '/api/structured-input/apply', proposal, headers);
  assert.equal(receipt.ok, true, 'input apply failed (HTTP ' + receipt.status + ')');
  assert.equal(receipt.committed, true);
  assert.equal(receipt['fn-id'], owner);
  if (command['binding-id']) assert.equal(receipt['binding-id'], command['binding-id']);
  if (command.action === 'bind' || command.action === 'edit') {
    assert.ok(receipt['binding-id'] && receipt['version-id'], 'missing committed input identity');
  }
  return receipt;
}

async function readInput(page, fnId, headers = {}) {
  const graph = await api(page, 'GET', '/api/graph/entities?scope=subtree&root-id='
    + encodeURIComponent(fnId), undefined, headers);
  const input = graph.fns?.find(row => row.id === fnId)?.['structured-input'];
  assert.equal(input?.status, 'available', 'structured input unavailable');
  return input;
}

// These probes live in the root namespace. Resolve the created identity
// there so the search result cap cannot hide a new child.
async function withInputChild(page, parent, run) {
  const parents = Array.isArray(parent) ? parent : [parent];
  const name = 'input-probe-' + require('node:crypto').randomUUID();
  const created = await nodeApi('POST', '/api/entities/fn', new URLSearchParams({'parent-ids': parents.join(','), name}).toString());
  await created.text();
  assert.ok(created.ok, 'create input probe');
  const root = await api(page, 'GET', '/api/graph/entities?scope=namespace');
  const matches = root.fns.filter(row => row.name === name && !row['namespace-id']);
  assert.equal(matches.length, 1, 'unique probe identity');
  const owner = matches[0].id;
  try {
    assert.deepEqual(matches[0]['parent-ids'], parents);
    return await run(owner, matches[0]);
  } finally {
    const deleted = await nodeApi('DELETE', '/api/entities/fn/' + owner);
    await deleted.text();
    assert.ok(deleted.ok, 'delete the exact input probe');
  }
}

async function withInputProbe(parent, field, run) {
  const {chromium} = require('playwright');
  const {browser, page} = await newContext(chromium, {boot: false});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(120000);
  try {
    const data = await api(page, 'GET', '/api/graph/entities?scope=search&q=' + encodeURIComponent(parent));
    const sources = data.fns.filter(row => row.name === parent && !row['parent-ids']?.length);
    assert.equal(sources.length, 1, 'unique base function ' + parent);
    await withInputChild(page, sources[0].id, async owner => {
      const input = await readInput(page, owner);
      assert.ok(input.fields.some(item => item.name === field), 'missing inherited input ' + field);
      const open = async () => {
        await page.goto(BASE + '/#fn:' + owner, {waitUntil: 'domcontentloaded'});
        await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available'
          && selectedFnId === id, owner);
        await openInputs(page, owner);
      };
      await run(page, owner, open);
      assert.deepEqual(errors, [], 'editor exceptions');
    });
  } finally {
    await browser.close();
  }
}

async function openInputs(page, owner) {
  const card = page.locator('.node-overlay[data-original-fn-id="' + owner + '"]');
  const disclosure = card.getByRole('button', {name: /^(Remaining|Structured) inputs$/});
  await disclosure.waitFor();
  if (await disclosure.getAttribute('aria-expanded') !== 'true') await disclosure.press('Enter');
  await page.locator('.type-inline-host[data-structured-inputs]:visible').first().waitFor();
}

async function submitInputDialog(page, dialog, verb, fnId, action) {
  const matches = phase => response => {
    const request = response.request();
    if (new URL(response.url()).pathname !== '/api/structured-input/' + phase || request.method() !== 'POST') return false;
    const body = request.postDataJSON();
    return body['fn-id'] === fnId && body.action === action;
  };
  // A rejected preview never issues apply. Report it immediately while
  // still registering both listeners before a fast successful submission.
  const [proposal, applied] = await Promise.all([
    page.waitForResponse(matches('preview')).then(async response => {
      assert.equal(response.status(), 200, 'input preview HTTP ' + response.status());
      const result = await response.json();
      assert.ok(result.ok && result['expected-state'], 'input preview missing approval');
      return result;
    }),
    page.waitForResponse(matches('apply')),
    dialog.getByRole('button', {name: verb, exact: true}).click(),
  ]);
  assert.equal(applied.status(), 200);
  const command = applied.request().postDataJSON();
  assert.equal(command['expected-state'], proposal['expected-state']);
  if (command['binding-id']) {
    assert.ok(proposal['expected-version']);
    assert.equal(command['expected-version'], proposal['expected-version']);
  }
  const receipt = await applied.json();
  assert.ok(receipt.ok && receipt.committed);
  assert.equal(receipt['fn-id'], fnId);
  if (command['binding-id']) assert.equal(receipt['binding-id'], command['binding-id']);
  if (action === 'bind' || action === 'edit') assert.ok(receipt['binding-id'] && receipt['version-id']);
  await dialog.waitFor({state: 'detached'});
  return {command, receipt};
}

// A duplicate finding requires at least three bound values. Keep the
// fixtures pure and independent of optional marketplace packages.
async function createLintPair(page, names) {
  const find = async name => {
    const data = await api(page, 'GET', '/api/graph/entities?scope=search&q=' + encodeURIComponent(name));
    const matches = data.fns.filter(row => row.name === name);
    assert.equal(matches.length, 1, 'unique fixture function ' + name);
    return matches[0];
  };
  const parent = await find('str-replace');
  const pair = [];
  for (const name of names) {
    await api(page, 'POST', '/api/entities/fn', new URLSearchParams({name, 'parent-ids': parent.id}).toString());
    const fn = await find(name);
    assert.deepEqual(fn['parent-ids'], [parent.id]);
    for (const [field, value] of Object.entries({string: names.join(' '), match: ' ', replacement: '_'})) {
      await writeInput(page, {action: 'bind', 'fn-id': fn.id, path: [field], value});
    }
    pair.push(fn);
  }
  return pair;
}

// A copied list is a reference to a constructor with its own inputs.
// Read the exact versioned field at each step before writing the literal.
async function editCopiedLiteral(page, copy, name, slot, value, position) {
  const matches = copy.manifest.functions.filter(row => row.name === name);
  assert.equal(matches.length, 1, 'unique helper in the copy receipt: ' + name);
  assert.ok(copy.request['branch-id'], 'the copy receipt identifies its branch');
  const headers = {'X-Graphden-Branch': copy.request['branch-id']};
  const field = async (id, key) => {
    const input = await readInput(page, id, headers);
    const rows = input.occupied.filter(row => row.path.length === 1 && row.path[0] === key);
    assert.equal(rows.length, 1, 'single occupied input ' + key);
    return rows[0];
  };
  let owner = matches[0].id;
  let row = await field(owner, slot);
  if (position !== undefined) {
    owner = row['edit-ref']?.id;
    assert.ok(owner, 'list constructor reference is visible');
    row = await field(owner, 'item-' + position);
  }
  assert.ok(Object.hasOwn(row, 'edit-value'), 'target is a readable literal');
  const literal = row['edit-value-format'] === 'tagged'
    ? {'value-format': 'tagged', value: await page.evaluate(record => {
      const api = window.GraphdenBrowser;
      return api.encode(new Map(Object.entries(record).map(([k, v]) => [api.keyword(k), v])));
    }, value)} : {value};
  const saved = await writeInput(page, {action: 'edit', 'fn-id': owner,
    'binding-id': row['binding-id'], ...literal}, headers);
  assert.notEqual(saved['version-id'], row['version-id']);
  return {...row, owner};
}

async function setValueConstraint(page, owner, spelling, expectedId) {
  const button = page.getByRole('button', {name: 'Constraints value', exact: true});
  await button.press('Enter');
  const dialog = page.getByRole('dialog', {name: 'Constraints for value', exact: true});
  const picker = dialog.getByRole('combobox', {name: 'Input type constraint'});
  await picker.selectOption({value: spelling});
  const {command} = await submitInputDialog(page, dialog, 'Save', owner, 'configure');
  assert.deepEqual(command.path, ['value']);
  assert.equal(command.policy['type-override-fn-id'], expectedId);
  const saved = await readInput(page, owner);
  const policy = saved.policies?.find(row => row.path.length === 1 && row.path[0] === 'value');
  assert.equal(policy?.policy['type-override-fn-id'], expectedId);
  await page.waitForFunction(({id, expected}) => {
    const view = window.gdStructuredInputFor(id);
    const field = view?.policies?.find(row => row.path.length === 1 && row.path[0] === 'value');
    return window.gdGraphEditsReady() && view?.status === 'available'
      && field?.policy['type-override-fn-id'] === expected;
  }, {id: owner, expected: expectedId});
  return saved;
}

async function deleteCopiedNamespaces(copy) {
  const branch = copy.request['branch-id'];
  assert.ok(branch, 'clean up on the branch that owns the copy');
  for (const {id} of [...copy.manifest.namespaces].reverse()) {
    const response = await nodeApi('DELETE', '/api/entities/ns/' + id, undefined, {'X-Graphden-Branch': branch});
    await response.text();
    assert.ok(response.ok || response.status === 404, 'receipt namespace cleanup HTTP ' + response.status);
  }
}

module.exports = {deleteCopiedNamespaces, editCopiedLiteral, setValueConstraint, createLintPair, withInputChild, readInput, writeInput, withInputProbe, openInputs, submitInputDialog};
