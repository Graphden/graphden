'use strict';
const assert = require('node:assert/strict');

// Run only on a disposable installed graph with the lessons package.
// Import people.records/ada as a child of lessons.structured-input/lesson-profile
// with profile.id, profile.name and profile.email bound individually.
// Pass the loopback origin and imported function UUID as positional arguments.
const {chromium} = require('playwright');
const {observeRootServerCalls, recoveredStaleCalls, rootServerDiagnostic} = require('../root-server-call-test-helpers');
const [origin, owner] = process.argv.slice(2);
// The series fixture binds only width and height on app.reprs/svg-polyline-points.
const seriesOwner = '158d90fa-0474-54ad-b6cc-27cbb54e6501';
const token = process.env.GD_BROWSER_FIXTURE_TOKEN;
const expected = {id: '1', name: 'Second browser edit', email: 'second@example.org'};
const alias = {'display-name': 'Ada', 'contact-email': 'a@example.org', id: '1'};

// A save can invalidate an in-flight call. A new page with no edits must
// obtain a usable descriptor, run the account query and render the menu.
async function checkSettledMenu(page, rootId) {
  const calls = await observeRootServerCalls(page);
  await page.reload({waitUntil: 'domcontentloaded'});
  try {
    await calls.settle();
    recoveredStaleCalls(calls.events);
    assert(calls.events.some(event => event.kind === 'response' && event.owned && event.ok && event.status === 200));
  } catch (error) {
    console.error(JSON.stringify(rootServerDiagnostic(error, calls.events)));
    throw error;
  }
  assert.equal(await page.evaluate(() => window.gdEditorRoot.rootId()), rootId);
  const chip = page.locator('#auth-lock-btn');
  await chip.click();
  const menu = page.locator('#auth-popover [role="menu"]');
  const settings = menu.getByRole('menuitem', {name: 'Settings', exact: true});
  await settings.waitFor({state: 'visible'});
  await settings.press('Escape');
  await menu.waitFor({state: 'hidden'});
  assert(await chip.evaluate(element => element === document.activeElement));
}

async function change(page, dialog, button) {
  const postTo = path => item => new URL(item.url()).pathname === path && item.request().method() === 'POST';
  const applied = page.waitForResponse(postTo('/api/structured-input/apply')).catch(error => error);
  const [preview] = await Promise.all([
    Promise.race([
      page.waitForResponse(postTo('/api/structured-input/preview')),
      dialog.getByRole('alert').waitFor({state: 'visible'}).then(() => {
        throw new Error('The input dialog rejected ' + button + ' before preview');
      }),
    ]),
    dialog.getByRole('button', {name: button, exact: true}).click(),
  ]);
  assert.ok(preview.ok(), `Preview returned HTTP ${preview.status()}`);
  const previewResult = await preview.json();
  assert.ok(previewResult.ok, JSON.stringify(previewResult));
  const response = await applied;
  if (response instanceof Error) throw response;
  assert.equal(response.status(), 200, `Apply returned HTTP ${response.status()}`);
  const result = await response.json();
  assert.equal(result.committed, true, JSON.stringify(result));
  await dialog.waitFor({state: 'hidden'});
  // The committed response precedes the replacement of the selected subtree.
  await page.waitForFunction(id => window.gdGraphEditsReady()
    && window.gdStructuredInputFor(id)?.status === 'available', owner);
  return result;
}

async function selectOwner(page) {
  for (const namespace of ['people', 'people.records']) {
    const header = page.locator(`#entity-list .ns-header[data-ns-path="${namespace}"]`);
    await header.waitFor();
    if ((await header.getAttribute('aria-expanded')) !== 'true') await header.click();
  }
  const [response] = await Promise.all([
    page.waitForResponse(item => new URL(item.url()).pathname === '/api/graph/layout'
      && item.request().method() === 'POST' && item.request().postDataJSON()?.['root-id'] === owner),
    page.locator(`#entity-list .entity-item[data-fn-id="${owner}"]:visible`).first().click(),
  ]);
  assert.equal(response.status(), 200);
  const layout = await response.json();
  assert.ok(Array.isArray(layout?.nodes) && layout.nodes.length > 0,
    'Missing layout nodes for the selected function. Response keys ' + Object.keys(layout ?? {}).join(', '));
  await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available', owner);
}

async function revealInputs(page, name) {
  await page.waitForFunction(() => window.gdGraphEditsReady());
  const disclosure = page.getByRole('button', {name, exact: true});
  if ((await disclosure.getAttribute('aria-expanded')) !== 'true') await disclosure.press('Enter');
  const panelId = await disclosure.getAttribute('aria-controls');
  const panel = page.locator('[id="' + panelId + '"]');
  await panel.waitFor();
  assert.equal(await panel.evaluate(el => new DOMMatrixReadOnly(getComputedStyle(el).transform).a), 1);
}

async function checkSeries(page, bookmark) {
  const binding = () => page.evaluate(id => window.gdStructuredInputFor(id)?.occupied
    ?.find(field => field.path.join('.') === 'nums'), owner);
  const refresh = async () => {
    await page.evaluate(url => history.replaceState(null, '', url), bookmark);
    await page.reload({waitUntil: 'domcontentloaded'});
    await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available' && window.gdGraphEditsReady(), owner);
  };
  const runSeries = async (input, expected) => {
    await page.locator(`.node-overlay[data-original-fn-id="${owner}"] .ancestor-line[data-level="0"] .fn-run-trigger`).click();
    const run = page.getByRole('form', {name: 'Run function'});
    if (input) await run.getByRole('textbox', {name: 'nums', exact: true}).fill(JSON.stringify(input));
    const [response] = await Promise.all([
      page.waitForResponse(item => new URL(item.url()).pathname === '/api/execute' && item.request().method() === 'POST'),
      run.getByRole('button', {name: 'Run', exact: true}).press('Enter'),
    ]);
    assert.equal(response.status(), 200);
    assert.deepEqual(response.request().postDataJSON().args, input ? {nums: input} : {});
    assert.equal((await response.json()).result, expected);
  };
  await runSeries([0, 5, 10], '0.0,100.0 100.0,50.0 200.0,0.0');
  await refresh();
  await revealInputs(page, 'Structured inputs');
  await page.getByRole('button', {name: 'Bind nums', exact: true}).press('Enter');
  const bind = page.getByRole('dialog', {name: 'Bind nums', exact: true});
  await bind.getByRole('textbox').fill('[0, 10]');
  const created = await change(page, bind, 'Bind');
  await refresh();
  const before = await binding();
  assert.equal(before['binding-id'], created['binding-id']);
  await revealInputs(page, 'Structured inputs');
  await page.getByRole('button', {name: 'Edit nums', exact: true}).press('Enter');
  const edit = page.getByRole('dialog', {name: 'Edit nums', exact: true});
  const field = edit.getByRole('textbox');
  assert.deepEqual(JSON.parse(await field.inputValue()), [0, 10]);
  await field.fill('[10, 0, 10]');
  const temporary = await change(page, edit, 'Save');
  assert.equal(temporary['version-id'], (await binding())['version-id']);
  assert.ok(temporary['version-id']);
  assert.equal(await page.evaluate(() => window.gdUndoLast()), true);
  await refresh();
  const restored = await binding();
  assert.equal(restored['binding-id'], before['binding-id']);
  assert.notEqual(restored['version-id'], temporary['version-id']);
  await revealInputs(page, 'Structured inputs');
  await page.getByRole('button', {name: 'Edit nums', exact: true}).press('Enter');
  assert.deepEqual(JSON.parse(await field.inputValue()), [0, 10]);
  await field.fill('[10, 0]');
  const saved = await change(page, edit, 'Save');
  await refresh();
  const after = await binding();
  assert.equal(before['binding-id'], saved['binding-id']);
  assert.equal(before['binding-id'], after['binding-id']);
  assert.notEqual(before['version-id'], after['version-id']);
  await runSeries(null, '0.0,0.0 200.0,100.0');
  console.log(JSON.stringify({verifiedSeries: owner, binding: after['binding-id'], version: after['version-id']}));
}

async function main() {
  const preflight = origin === '--preflight' && process.argv.length === 3;
  if (!preflight) {
    assert.equal(new URL(origin).hostname, '127.0.0.1');
    assert.equal(new URL(origin).origin, origin);
    assert.ok(owner === '2b1cfe62-0271-5a29-9312-e1394ea7cc3c' || owner === seriesOwner);
    assert.ok(token);
  }
  const browser = await chromium.launch({executablePath: process.env.GD_LESSON_CHROMIUM || undefined, args: ['--no-sandbox']});
  if (preflight) return browser.close();
  const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
  const problems = [];
  const successful = new Set();
  const failedRequests = [];
  page.on('requestfailed', request => {
    const url = new URL(request.url());
    if (url.origin !== origin) return;
    const scope = url.searchParams.get('scope');
    failedRequests.push([url.pathname, scope, request.failure()?.errorText]);
  });
  const pageErrors = [];
  const consoleErrors = [];
  page.on('console', message => {
    if (message.type() === 'error' && !message.text().startsWith('Failed to load resource')) consoleErrors.push(message.text());
  });
  page.on('pageerror', error => pageErrors.push(error.message));
  page.on('response', r => {
    const url = new URL(r.url());
    if (process.env.GD_BROWSER_TRACE) console.log(new Date().toISOString(), r.status(), url.pathname);
    if (process.env.GD_BROWSER_TRACE && r.status() === 422) {
      // Only record the refusal category. Never log response bodies or tokens.
      r.json().then(result => {
        const code = /^[a-z-]{1,60}$/.test(result?.code || '') ? result.code : 'unclassified';
        console.log('refusal', url.pathname, code, result?.retryable === true);
      }).catch(() => console.log('refusal', url.pathname, 'body-unavailable'));
    }
    if (r.status() >= 400) problems.push([url.pathname, r.status()]);
    if (r.ok()) successful.add(url.pathname + (url.searchParams.has('scope') ? '/' + url.searchParams.get('scope') : ''));
  });
  page.setDefaultTimeout(180000);
  try {
    await page.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
    await page.addInitScript(({origin, token}) => {
      if (location.origin === origin) localStorage.setItem('graphden.auth.password', token);
    }, {origin, token});
    const bookmark = origin + '/#fn:' + owner;
    assert.equal((await page.goto(origin, {waitUntil: 'domcontentloaded'})).status(), 200);
    await selectOwner(page);
    if (owner === seriesOwner) {
      await checkSeries(page, bookmark);
      assert.deepEqual(pageErrors, []);
      assert.deepEqual(problems.filter(([,status]) => status >= 500), []);
      return;
    }
    // Each apply invalidates in-flight plans. Observe the installed root before
    // starting the next series of writes, including after a cold page reload.
    const installedRoot = () => page.waitForFunction(() => window.gdEditorRoot?.rootId())
      .then(handle => handle.jsonValue());
    const rootId = await installedRoot();
    assert.match(rootId, /^[0-9a-f-]{36}$/i);
    await revealInputs(page, 'Structured inputs');
    const binding = () => page.evaluate(id =>
      window.gdStructuredInputFor(id)?.occupied?.find(field => field.path.join('.') === 'profile'), owner);
    const edit = async (before, replacements, bindingId, panel = page) => {
      if (panel === page) await revealInputs(page, 'Structured inputs');
      await panel.getByRole('button', {name: 'Edit profile', exact: true}).press('Enter');
      const dialog = page.getByRole('dialog', {name: 'Edit profile', exact: true});
      const textarea = dialog.getByRole('textbox', {name: 'New value for profile'});
      const draft = JSON.parse(await textarea.inputValue());
      assert.deepEqual(draft, before);
      for (const key of Object.keys(replacements)) assert.ok(Object.hasOwn(draft, key), key);
      await textarea.fill(JSON.stringify({...draft, ...replacements}, null, 2));
      const saved = await change(page, dialog, 'Save');
      assert.equal(saved['binding-id'], bindingId);
    };
    for (const leaf of ['id', 'name', 'email']) {
      await revealInputs(page, 'Structured inputs');
      const field = 'profile.' + leaf;
      await page.getByRole('button', {name: 'Remove ' + field, exact: true}).press('Enter');
      await change(page, page.getByRole('dialog', {name: 'Remove ' + field, exact: true}), 'Remove');
      await page.waitForFunction(({id, field}) => window.gdStructuredInputFor(id)?.occupied?.every(row => row.path.join('.') !== field),
        {id: owner, field});
    }
    const showRecord = async () => {
      await revealInputs(page, 'Remaining inputs');
      const record = page.getByRole('button', {name: /^profile.* — Type:/});
      await record.waitFor();
      if ((await record.getAttribute('aria-expanded')) !== 'true') await record.press('Enter');
    };
    const profileFields = () => page.evaluate(id => window.gdStructuredInputFor(id).fields
      .find(field => field.name === 'profile').fields.map(({name, required, type}) => ({name, required, type})), owner);
    const checkProfile = async fields => {
      await showRecord();
      assert.deepEqual(await profileFields(), fields);
      const buttons = page.getByRole('button', {name: /^Bind profile\./});
      await buttons.first().waitFor();
      assert.deepEqual(await buttons.evaluateAll(nodes => nodes.map(node => node.getAttribute('aria-label'))),
        fields.map(field => 'Bind profile.' + field.name));
    };
    let fields = await profileFields();
    assert.deepEqual(fields.map(field => field.name).sort(), ['email', 'id', 'name']);
    for (const enabled of [true, false]) {
      await checkProfile(fields);
      await page.getByRole('button', {name: 'Constraints profile.name', exact: true}).press('Enter');
      const dialog = page.getByRole('dialog', {name: 'Constraints for profile.name', exact: true});
      const seal = dialog.getByRole('checkbox', {name: 'Seal against descendants'});
      assert.equal(await seal.isChecked(), !enabled);
      await seal.setChecked(enabled);
      await change(page, dialog, 'Save');
      await page.waitForFunction(({id, enabled}) => {
        const input = window.gdStructuredInputFor(id);
        const row = input?.policies?.find(field => JSON.stringify(field.path) === '["profile","name"]');
        return input?.status === 'available' && !!row?.policy?.terminal === enabled;
      }, {id: owner, enabled});
    }
    for (const [from, to] of [['name', 'display-name'], ['email', 'contact-email']]) {
      await checkProfile(fields);
      const path = 'profile.' + from;
      await page.getByRole('button', {name: 'Rename ' + path, exact: true}).press('Enter');
      const rename = page.getByRole('dialog', {name: 'Rename ' + path, exact: true});
      await rename.getByRole('textbox', {name: 'New name for ' + path}).fill(to);
      await change(page, rename, 'Rename');
      await page.waitForFunction(({id, name}) => window.gdStructuredInputFor(id)?.fields.find(field => field.name === 'profile')
        ?.fields.some(field => field.name === name), {id: owner, name: to});
      fields = fields.map(field => field.name === from ? {...field, name: to} : field);
    }
    await checkProfile(fields);
    await page.evaluate(url => history.replaceState(null, '', url), bookmark);
    await page.reload({waitUntil: 'domcontentloaded'});
    await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available', owner);
    await checkProfile(fields);
    await page.getByRole('button', {name: 'Bind profile', exact: true}).press('Enter');
    const bind = page.getByRole('dialog', {name: 'Bind profile', exact: true});
    await bind.getByRole('textbox', {name: 'Value for profile'}).fill(JSON.stringify(alias));
    const boundId = (await change(page, bind, 'Bind'))['binding-id'];
    assert.ok(boundId);
    await page.waitForFunction(id => window.gdStructuredInputFor(id)?.occupied?.some(field => field.path.join('.') === 'profile'), owner);
    const before = await binding();
    await edit(alias, {'display-name': 'First browser edit'}, boundId);
    await page.waitForFunction(({id, version}) => window.gdStructuredInputFor(id)?.occupied?.some(field =>
      field.path.join('.') === 'profile' && field['version-id'] !== version), {id: owner, version: before['version-id']});
    const first = await binding();
    await page.evaluate(url => history.replaceState(null, '', url), bookmark);
    await page.reload({waitUntil: 'domcontentloaded'});
    await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available', owner);
    assert.equal(await installedRoot(), rootId);
    assert.equal(page.url(), bookmark);
    assert.equal((await binding())['version-id'], first['version-id']);
    await page.waitForFunction(() => window.gdGraphEditsReady());
    await page.locator('#gd-insp-tab-bindings').click();
    const inspector = page.locator(`#gd-inspector [data-inspector-inputs="${owner}"]`);
    await edit({...alias, 'display-name': 'First browser edit'},
      {'display-name': expected.name, 'contact-email': expected.email}, boundId, inspector);
    await page.waitForFunction(({id, version}) => window.gdStructuredInputFor(id)?.occupied?.some(field =>
      field.path.join('.') === 'profile' && field['version-id'] !== version), {id: owner, version: first['version-id']});
    await page.waitForFunction(() => window.gdGraphEditsReady());
    await page.waitForFunction(id => document.activeElement?.closest('[data-inspector-inputs]')?.dataset.inspectorInputs === id
      && document.activeElement.getAttribute('aria-label') === 'Edit profile', owner, {timeout: 10000});
    const after = await binding();
    assert.equal(after['binding-id'], boundId);
    assert.notEqual(after['version-id'], before['version-id']);
    console.log(JSON.stringify({aliases: Object.keys(alias), binding: boundId,
      versions: [before['version-id'], first['version-id'], after['version-id']]}));
    assert.equal((await page.evaluate(id => window.gdStructuredInputFor(id), owner))['run-available'], true);
    // Saving a binding refreshes the canvas. Its old button can still be
    // visible while the inspector already displays the new version.
    await page.waitForFunction(id => window.gdGraphEditsReady()
      && document.getElementById('gd-inspector')?.dataset.fnId === id, owner);
    const selector = `.node-overlay[data-original-fn-id="${owner}"] .ancestor-line[data-level="0"] .fn-run-trigger`;
    const [popover] = await Promise.all([
      page.waitForResponse(item => new URL(item.url()).pathname === '/partials/execute-popover'),
      page.locator(selector).click(),
    ]);
    assert.equal(popover.status(), 200, await popover.text());
    const run = page.getByRole('form', {name: 'Run function'});
    // A failed execution has no inline partial. Keep page teardown from
    // masking the execution status with an unhandled waiter rejection.
    const inlineResponse = page.waitForResponse(item => new URL(item.url()).pathname === '/partials/execute-result-inline')
      .catch(error => error);
    const [response] = await Promise.all([
      page.waitForResponse(item => new URL(item.url()).pathname === '/api/execute' && item.request().method() === 'POST'),
      run.getByRole('button', {name: 'Run', exact: true}).press('Enter'),
    ]);
    const result = await response.json();
    assert.equal(response.status(), 200, JSON.stringify(result));
    assert.deepEqual(result.result, expected);
    assert.deepEqual(response.request().postDataJSON().args, {});
    assert.equal(response.request().postDataJSON()['persist?'], false);
    const partial = await inlineResponse;
    if (partial instanceof Error) throw partial;
    assert.equal(partial.status(), 200, await partial.text());
    await page.waitForFunction(value => document.querySelector('.execute-result-host .execute-result-pane')
      ?.textContent.includes(value), expected.name);
    await page.waitForFunction(value => document.querySelector('.execute-result-host .execute-result-pane')
      ?.textContent.includes(value), expected.email);
    console.log(JSON.stringify({editedBinding: after['binding-id'], reopenedVersion: after['version-id'], inlineResult: result.result}));
    await run.getByText('Run options', {exact: true}).click();
    await run.getByLabel('Save to history').check();
    const [persistedRun] = await Promise.all([
      page.waitForResponse(item => new URL(item.url()).pathname === '/api/execute' && item.request().method() === 'POST'),
      run.getByRole('button', {name: 'Run', exact: true}).press('Enter'),
    ]);
    const persisted = await persistedRun.json();
    assert.equal(persistedRun.status(), 200, JSON.stringify(persisted));
    assert.deepEqual(persistedRun.request().postDataJSON().args, {});
    assert.deepEqual(persisted.result, expected);
    assert.equal(persistedRun.request().postDataJSON()['persist?'], true);
    assert.match(persisted['execution-id'], /^[0-9a-f-]{36}$/);
    await page.waitForFunction(value => document.querySelector('.execute-result-host .execute-result-pane')
      ?.textContent.includes(value), expected.email);
    const savedResult = new URL('/partials/execute-result', origin);
    savedResult.searchParams.set('id', persisted['execution-id']);
    const savedHtml = await page.request.get(savedResult.href, {headers: {'Authorization': 'Bearer ' + token}});
    assert.equal(savedHtml.status(), 200, await savedHtml.text());
    assert.match(await savedHtml.text(), /Second browser edit/);
    const historyRow = page.locator('.execute-history-host-wrap .execute-history-row[data-execution-id="' + persisted['execution-id'] + '"]');
    await historyRow.waitFor({state: 'visible', timeout: 20000});
    assert(successful.has('/partials/execute-history'), JSON.stringify({problems}));
    console.log(JSON.stringify({historyPanelExecution: persisted['execution-id']}));
    console.log(JSON.stringify({persistedExecution: persisted['execution-id'], binding: after['binding-id'], version: after['version-id']}));
    for (const route of [
      '/assets/editor.js', '/assets/editor.css', '/api/lint', '/api/secrets', '/api/types', '/api/ui/root/plan', '/api/ui/configuration/plan',
      '/api/graph/entities/subtree', '/partials/execute-popover', '/api/execute',
      '/partials/execute-result-inline', '/partials/execute-result',
    ]) {
      assert(successful.has(route), JSON.stringify({route, problems}));
    }
    await checkSettledMenu(page, rootId);
    assert.deepEqual(pageErrors, []);
    assert.deepEqual(problems.filter(([,status]) => status >= 500), []);
    console.log(JSON.stringify({verifiedOwner: owner, reloadedValue: expected, executedValue: result.result, unexpectedResponses: problems}));
  } catch (error) {
    const selection = await page.evaluate(id => ({
      hash: location.hash, api: window.API?.api_graph_layout, selected: typeof selectedFnId === 'undefined' ? null : selectedFnId,
      input: window.gdStructuredInputFor?.(id)?.status, occupied: window.gdStructuredInputFor?.(id)?.occupied?.length,
      overlays: document.querySelectorAll('.node-overlay').length,
      graphReady: window.gdGraphEditsReady?.(),
      activeTag: document.activeElement?.tagName,
      focusedInput: !!document.activeElement?.closest('[data-inspector-inputs]'),
      editingProfile: document.activeElement?.getAttribute('aria-label') === 'Edit profile',
      inputControls: [...document.querySelectorAll('[data-inspector-inputs] button[data-input-action]')]
        .map(button => [button.dataset.inputAction, button.disabled, button.getClientRects().length]),
      dialogOpen: !!document.querySelector('.arg-value-edit-buttons'),
      refreshRequired: [...document.querySelectorAll('.arg-value-edit-error.visible')]
        .some(node => node.textContent.includes('Refresh the selected function')),
    }), owner);
    console.error(JSON.stringify({successful: [...successful], problems, failedRequests, pageErrors, consoleErrors, selection}));
    throw error;
  } finally { await browser.close(); }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
