'use strict';

const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const {openInputs, submitInputDialog} = require('../structured-input-helpers');

const [origin, owner, ownerName, target, label, targetName] = process.argv.slice(2);
const token = process.env.GD_BROWSER_FIXTURE_TOKEN;
assert.equal(new URL(origin).hostname, '127.0.0.1');
assert.ok(owner && ownerName && token
  && (label === 'label' || (target && targetName && ['profile', 'profile.name', 'payload.callback'].includes(label))));

async function applyChange(page, dialog, label) {
  const action = {Bind: 'bind', Save: 'edit', Remove: 'remove'}[label];
  const {command, receipt} = await submitInputDialog(page, dialog, label, owner, action);
  return {body: command, result: receipt};
}

async function exerciseOptionalText(page) {
  const run = async expected => {
    const response = await page.request.post(origin + '/api/execute', {
      headers: {authorization: 'Bearer ' + token},
      data: {'fn-id': owner, args: {}, 'timeout-ms': 20000},
    });
    const result = await response.json();
    assert.equal(response.status(), 200, JSON.stringify(result));
    assert.equal(result.result, expected);
  };
  const bind = page.getByRole('button', {name: 'Bind label', exact: true});
  await bind.press('Enter');
  const bindDialog = page.getByRole('dialog', {name: 'Bind label', exact: true});
  await bindDialog.getByRole('textbox').fill('false');
  const text = await applyChange(page, bindDialog, 'Bind');
  assert.equal(text.body.value, 'false');
  await run('text: false');
  const bindingId = text.result['binding-id'];
  const waitForVersion = previous => page.waitForFunction(({owner, bindingId, previous}) =>
    window.gdStructuredInputFor?.(owner)?.occupied?.some(field =>
      field['binding-id'] === bindingId && field['version-id'] !== previous), {owner, bindingId, previous});

  const edit = page.getByRole('button', {name: 'Edit label', exact: true});
  const summary = page.locator('.structured-bound-row').filter({has: edit}).locator('.structured-bound-value');
  await waitForVersion(null);
  assert.equal(await summary.textContent(), '"false"');
  await edit.press('Enter');
  const editDialog = page.getByRole('dialog', {name: 'Edit label', exact: true});
  const nullOption = editDialog.getByRole('checkbox', {name: 'Use null'});
  await nullOption.focus();
  await nullOption.press('Space');
  assert.equal(await nullOption.isChecked(), true);
  assert.equal(await editDialog.getByRole('textbox').getAttribute('readonly'), '');
  if (process.env.GD_STRUCTURED_REF_SCREENSHOT) {
    await editDialog.screenshot({path: process.env.GD_STRUCTURED_REF_SCREENSHOT});
  }
  const nil = await applyChange(page, editDialog, 'Save');
  assert.equal(nil.body.value, null);
  assert.equal(nil.body['binding-id'], bindingId);
  await run('explicit nil');

  await waitForVersion(nil.body['expected-version']);
  assert.equal(await summary.textContent(), 'null');
  await edit.press('Enter');
  assert.equal(await nullOption.isChecked(), true);
  await nullOption.uncheck();
  await editDialog.getByRole('textbox').fill('');
  const empty = await applyChange(page, editDialog, 'Save');
  assert.equal(empty.body.value, '');
  assert.equal(empty.body['binding-id'], bindingId);
  await run('text: ');
  await waitForVersion(empty.body['expected-version']);
  assert.equal(await summary.textContent(), '""');
  await page.getByRole('button', {name: 'Remove label', exact: true}).press('Enter');
  await applyChange(page, page.getByRole('dialog', {name: 'Remove label', exact: true}), 'Remove');
  await bind.waitFor();
}

async function exerciseRunReference(page) {
  const card = page.locator(`.node-overlay[data-fn-name="${ownerName}"]`);
  await card.locator('.ancestor-line[data-level="0"] .fn-run-trigger').click();
  const form = page.getByRole('form', {name: 'Run function'});
  const choose = form.getByRole('button', {name: 'Choose function for payload.callback', exact: true});
  await form.getByRole('textbox', {name: 'item', exact: true}).fill('Ada');
  await form.getByRole('button', {name: 'Run', exact: true}).press('Enter');
  await form.getByRole('status').getByText('payload.callback: Choose a function.', {exact: true}).waitFor();
  assert.equal(await choose.getAttribute('aria-invalid'), 'true');
  await choose.press('Enter');
  await page.getByPlaceholder('Filter fns…').fill(targetName);
  await page.locator('.fn-picker-row', {hasText: targetName}).click({timeout: 30000});
  await form.getByRole('button', {name: 'Change function for payload.callback', exact: true}).waitFor();
  if (process.env.GD_STRUCTURED_RUN_REF_SCREENSHOT) {
    await page.screenshot({path: process.env.GD_STRUCTURED_RUN_REF_SCREENSHOT, animations: 'disabled'});
  }
  const [response] = await Promise.all([
    page.waitForResponse(result => new URL(result.url()).pathname === '/api/execute'
      && result.request().method() === 'POST'),
    form.getByRole('button', {name: 'Run', exact: true}).press('Enter'),
  ]);
  const result = await response.json();
  assert.equal(response.status(), 200, JSON.stringify(result));
  assert.deepEqual(response.request().postDataJSON().args, {payload: {item: 'Ada', callback: {ref: target}}});
  assert.equal(result.result, 'ADA');
  await form.getByText('ADA', {exact: true}).waitFor();
  await form.getByRole('button', {name: 'Clear function for payload.callback', exact: true}).press('Enter');
  await choose.waitFor();
  console.log('Run passed with a temporary reference selected in Chromium');
}

async function exercise() {
  const browser = await chromium.launch({
    executablePath: process.env.GD_LESSON_CHROMIUM || undefined, args: ['--no-sandbox'],
  });
  const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
  const requests = [];
  const refreshErrors = [];
  try {
    const errors = [];
    page.on('response', response => {
      const url = new URL(response.url());
      if (url.pathname === '/api/graph/entities' || url.pathname === '/api/types' || response.status() >= 400) {
        requests.push([url.pathname, url.searchParams.get('scope'), response.status()]);
      }
    });
    page.on('console', event => {
      if (event.type() === 'error') refreshErrors.push(event.text().slice(0, 220));
    });
    page.on('pageerror', error => errors.push(error.message));
    await page.route('**/*', route => new URL(route.request().url()).origin === origin
      ? route.continue() : route.abort());
    await page.addInitScript(({origin, token}) => {
      if (location.origin === origin) localStorage.setItem('graphden.auth.password', token);
    }, {origin, token});
    page.setDefaultTimeout(30000);
    const documentResponse = await page.goto(origin, {waitUntil: 'domcontentloaded'});
    assert.equal(documentResponse.status(), 200);

    await page.waitForFunction(() => typeof graphData !== 'undefined' && Array.isArray(graphData?.fns),
      undefined, {timeout: 30000});
    await page.getByPlaceholder('Filter...', {exact: true}).fill(ownerName);
    await page.locator(`#entity-list .entity-item[data-fn-id="${owner}"]:visible`).first().click({timeout: 30000});
    if (label === 'payload.callback') {
      await exerciseRunReference(page);
      assert.deepEqual(errors, []);
      return;
    }
    await page.getByRole('button', {name: 'Remaining inputs', exact: true}).press('Enter');
    if (label === 'label') {
      await exerciseOptionalText(page);
      assert.deepEqual(errors, []);
      return;
    }
    if (label === 'profile.name') await page.getByRole('button', {name: /^profile — Type:/}).press('Space');
    await page.getByRole('button', {name: 'Bind ' + label, exact: true}).press('Enter');

    const dialog = page.getByRole('dialog', {name: 'Bind ' + label, exact: true});
    const value = dialog.getByRole('textbox', {name: 'Value for ' + label});
    await value.fill('Keep this draft');
    const choose = dialog.getByRole('button', {name: 'Choose function'});
    await choose.press('Enter');
    const filter = page.getByPlaceholder('Filter fns…');
    await filter.waitFor();
    await filter.press('Escape');
    assert.equal(await value.inputValue(), 'Keep this draft');

    await choose.press('Enter');
    await filter.fill(targetName);
    await page.locator('.fn-picker-row', {hasText: targetName}).click({timeout: 30000});
    const picked = dialog.getByRole('textbox', {name: 'Function for ' + label});
    assert.ok((await picked.inputValue()).endsWith(targetName));
    assert.equal(await picked.getAttribute('readonly'), '');
    if (process.env.GD_STRUCTURED_REF_SCREENSHOT) {
      await page.screenshot({path: process.env.GD_STRUCTURED_REF_SCREENSHOT});
    }

    const bound = await applyChange(page, dialog, 'Bind');
    assert.deepEqual(bound.body.path, label.split('.'));
    assert.equal(bound.body['fn-id'], owner);
    assert.equal(bound.body['ref-fn-id'], target);
    assert.equal(Object.hasOwn(bound.body, 'value'), false);
    const binding = bound.result['binding-id'];
    assert.ok(binding);

    const waitForVersion = previous => page.waitForFunction(({owner, binding, previous}) => {
      const descriptor = window.gdStructuredInputFor?.(owner);
      return window.gdGraphEditsReady() && descriptor?.occupied?.some(field => field['binding-id'] === binding
        && field['version-id'] !== previous);
    }, {owner, binding, previous});

    await waitForVersion(null);
    const edit = page.getByRole('button', {name: 'Edit ' + label});
    const change = page.getByRole('dialog', {name: 'Edit ' + label});
    const summary = page.locator('.structured-bound-row').filter({has: edit}).locator('.structured-bound-value');
    assert.equal(await summary.textContent(), 'Function · ' + targetName);
    const wire = page.locator('.edge-label-overlay[data-arg-name="' + label + '"]');
    await wire.waitFor();
    // An owned input can be renamed while bound. The editor targets the
    // leaf, even when the canvas label includes its enclosing record.
    const rename = wire.getByRole('button', {name: 'Rename slot ' + label, exact: true});
    assert.equal(await rename.count(), 1);
    await rename.press('Enter');
    const nameInput = page.locator('.arg-value-edit-popover .arg-value-edit-input');
    assert.equal(await nameInput.inputValue(), label.split('.').at(-1));
    await nameInput.press('Escape');
    await nameInput.waitFor({state: 'detached'});
    assert.equal(await summary.textContent(), 'Function · ' + targetName);
    if (label === 'profile.name') {
      await page.locator('[data-insp-tab="bindings"]').click();
      const inspector = page.locator('#gd-insp-tabbody [data-inspector-inputs]');
      await inspector.getByRole('button', {name: 'Edit ' + label, exact: true}).waitFor();
      assert.equal(await inspector.getByRole('button', {name: 'Bind ' + label, exact: true}).count(), 0);
      assert.equal(await inspector.locator('.structured-bound-value').textContent(), 'Function · ' + targetName);
      if (process.env.GD_STRUCTURED_INSPECTOR_SCREENSHOT) {
        await page.screenshot({path: process.env.GD_STRUCTURED_INSPECTOR_SCREENSHOT});
      }
      await inspector.getByRole('button', {name: 'Edit ' + label, exact: true}).press('Enter');
    } else await edit.press('Enter');
    const current = change.getByRole('textbox', {name: 'Function for ' + label});
    assert.ok((await current.inputValue()).endsWith(targetName));
    assert.equal(await current.getAttribute('readonly'), '');
    await change.getByRole('button', {name: 'Use a value'}).press('Enter');
    const editedValue = label === 'profile' ? {id: '23', name: 'Bea', email: 'bea@example.test'} : 'Bea';
    await change.getByRole('textbox', {name: 'New value for ' + label})
      .fill(typeof editedValue === 'string' ? editedValue : JSON.stringify(editedValue));
    const literal = await applyChange(page, change, 'Save');
    assert.equal(literal.body['binding-id'], binding);
    assert.deepEqual(literal.body.value, editedValue);
    assert.ok(literal.body['expected-version']);
    assert.equal(Object.hasOwn(literal.body, 'ref-fn-id'), false);

    await waitForVersion(literal.body['expected-version']);
    if (label === 'profile.name') {
      await page.locator('[data-insp-tab="overview"]').click();
      await page.locator('[data-inspector-inputs]').waitFor({state: 'detached'});
      await openInputs(page, owner);
    }
    await edit.press('Enter');
    const saved = await change.getByRole('textbox', {name: 'New value for ' + label}).inputValue();
    if (label === 'profile') {
      assert.equal(await change.getByRole('combobox', {name: 'Value format for ' + label}).inputValue(), '');
      assert.deepEqual(JSON.parse(saved), editedValue);
    } else assert.equal(saved, editedValue);
    await change.getByRole('button', {name: 'Choose function'}).press('Enter');
    await filter.fill(targetName);
    await page.locator('.fn-picker-row', {hasText: targetName}).click({timeout: 30000});
    const rewritten = await applyChange(page, change, 'Save');
    assert.equal(rewritten.body['binding-id'], binding);
    assert.equal(rewritten.body['ref-fn-id'], target);
    assert.notEqual(rewritten.body['expected-version'], literal.body['expected-version']);

    await waitForVersion(rewritten.body['expected-version']);
    await page.getByRole('button', {name: 'Remove ' + label}).press('Enter');
    const remove = page.getByRole('dialog', {name: 'Remove ' + label});
    const removed = await applyChange(page, remove, 'Remove');
    assert.equal(removed.body['binding-id'], binding);
    assert.equal(Object.hasOwn(removed.body, 'ref-fn-id'), false);
    assert.equal(Object.hasOwn(removed.body, 'value'), false);
    await page.waitForFunction(({owner, binding}) => {
      const current = window.gdStructuredInputFor?.(owner);
      return window.gdGraphEditsReady() && current?.fields?.length
        && !current.occupied?.some(field => field['binding-id'] === binding);
    }, {owner, binding});
    await openInputs(page, owner);
    // A formerly occupied leaf is back under its free record.
    if (label === 'profile.name') {
      const record = page.getByRole('button', {name: /^profile — Type:/});
      if (await record.getAttribute('aria-expanded') !== 'true') await record.press('Space');
    }
    await page.getByRole('button', {name: 'Bind ' + label, exact: true}).waitFor();
    assert.deepEqual(errors, []);
  } catch (error) {
    const picker = await page.locator('.fn-picker-search').evaluateAll(inputs => inputs.map(input => ({
      filter: input.value,
      rows: document.querySelectorAll('.fn-picker-row').length,
      matches: Array.from(document.querySelectorAll('.fn-picker-row')).filter(row => row.textContent.includes(input.value)).length,
    }))).catch(() => null);
    const disclosure = await page.locator('.structured-input-strip button, .structured-bound-row button')
      .evaluateAll(rows => rows.map(row => [row.getAttribute('aria-label') || row.textContent,
        row.getAttribute('aria-expanded'), row.disabled, row.getClientRects().length > 0])).catch(() => null);
    const rejected = await page.locator('.arg-value-edit-error.visible').count();
    console.error('Editor refresh evidence', {rejected, disclosure, picker, requests: requests.slice(-16), refreshErrors: refreshErrors.slice(-10)});
    throw error;
  } finally {
    await browser.close();
  }
}

exercise().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
