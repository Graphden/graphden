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

// Create a private child. The caller can seed it before the first editor load.
async function withInputProbe(parent, field, run) {
  const {chromium} = require('playwright');
  const {browser, page} = await newContext(chromium, {boot: false});
  const name = 'input-probe-' + process.pid + '-' + Date.now().toString(36);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(120000);
  let owner;
  try {
    const search = async query => {
      const result = await api(page, 'GET', '/api/graph/entities?scope=search&q=' + encodeURIComponent(query));
      return result.fns.filter(row => row.name === query);
    };
    const [source] = await search(parent);
    assert.ok(source, 'missing parent ' + parent);
    const created = await nodeApi('POST', '/api/entities/fn', new URLSearchParams({'parent-ids': source.id, name}).toString());
    assert.ok(created.ok, 'create input probe');
    await created.text();
    const matches = await search(name);
    assert.equal(matches.length, 1, 'unique probe identity');
    assert.deepEqual(matches[0]['parent-ids'], [source.id]);
    owner = matches[0].id;
    const input = await readInput(page, owner);
    assert.ok(input.fields.some(item => item.name === field), 'missing inherited input ' + field);
    const open = async () => {
      await page.goto(BASE + '/#' + name, {waitUntil: 'domcontentloaded'});
      await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available'
        && selectedFnId === id, owner);
      await openInputs(page, owner);
    };
    await run(page, owner, open);
    assert.deepEqual(errors, [], 'editor exceptions');
  } finally {
    try {
      if (owner) {
        const deleted = await nodeApi('DELETE', '/api/entities/fn/' + owner);
        await deleted.text();
        assert.ok(deleted.ok, 'delete the exact input probe');
      }
    }
    finally { await browser.close(); }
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
  const [preview, applied] = await Promise.all([
    page.waitForResponse(matches('preview')),
    page.waitForResponse(matches('apply')),
    dialog.getByRole('button', {name: verb, exact: true}).click(),
  ]);
  assert.equal(preview.status(), 200);
  assert.equal(applied.status(), 200);
  const proposal = await preview.json();
  const command = applied.request().postDataJSON();
  assert.ok(proposal.ok && proposal['expected-state']);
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

module.exports = {createLintPair, readInput, writeInput, withInputProbe, openInputs, submitInputDialog};
