// Two ordinary wrapper descendants specialize shared E through map values.
// The real editor saves a local override and ranks callbacks from checker facts.
const fs = require('node:fs');
const path = require('node:path');
const {chromium} = require('playwright');
const {assert, newContext, BASE, AUTH, waitForServerHealthy} = require('./edit-test-helpers');
const {captureFixtureNamespaces, cleanupGraphFixture} = require('./ui-graph-fixture-cleanup');
const {openInputs, submitInputDialog} = require('./structured-input-helpers');
const run = process.pid + '-' + Date.now().toString(36);
const branch = 'execution-editor-' + run;
const namespace = 'user.execution_contract_' + run.replaceAll('-', '_');
const names = Object.fromEntries(['wrapper', 'browser-child', 'server-child', 'pure-callback', 'server-callback']
  .map(name => [name, name + '-' + run]));

async function goto(page, name) {
  await page.goto(BASE + '/?branch=' + branch + '#' + namespace + '.' + names[name]);
  await page.waitForFunction(expected => graphReady() && !graph.animating && window.gdGraphEditsReady()
    && lookups.fnMap.get(selectedFnId)?.name === expected
    && window.gdStructuredInputFor(selectedFnId)?.status === 'available', names[name], {timeout: 60000});
  const owner = await page.evaluate(() => selectedFnId);
  await openInputs(page, owner);
  return owner;
}

const inputs = page => page.locator('.type-inline-host[data-structured-inputs]:visible');
const action = (page, label) => inputs(page).getByRole('button', {name: label, exact: true});
const dialog = (page, label) => page.getByRole('dialog', {name: label, exact: true});
const profile = panel => panel.getByRole('combobox', {name: 'Execution profile for Map value', exact: true});

async function constraints(page, name) {
  await action(page, 'Constraints ' + name).press('Enter');
  const panel = dialog(page, 'Constraints for ' + name);
  await profile(panel).waitFor();
  return panel;
}

async function entry(page) {
  return page.evaluate(() => richTypeEntryOf(lookups.fnMap.get(selectedFnId)));
}

async function rename(page, owner) {
  await action(page, 'Rename handlers').press('Enter');
  const panel = dialog(page, 'Rename handlers');
  await panel.getByRole('textbox', {name: 'New name for handlers'}).fill('events');
  const {command} = await submitInputDialog(page, panel, 'Rename', owner, 'rename');
  assert(command.path.join('.') === 'handlers' && command['new-name'] === 'events', 'renamed the public input');
  await page.waitForFunction(id => window.gdGraphEditsReady()
    && window.gdStructuredInputFor(id)?.fields.some(field => field.name === 'events'), owner);
  await openInputs(page, owner);
}

async function saveBrowserProfile(page, owner) {
  const panel = await constraints(page, 'events');
  await profile(panel).selectOption('browser');
  const stale = await action(page, 'Constraints events').elementHandle();
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  await page.route('**/api/types', async route => { await gate; await route.continue(); }, {times: 1});
  try {
    const {command, receipt} = await submitInputDialog(page, panel, 'Save', owner, 'configure');
    assert(command.path.join('.') === 'events', 'saved the renamed input');
    const callback = command.policy.type[2];
    assert(JSON.stringify(callback[4]) === JSON.stringify(['browser-main']), 'map values require Browser');
    assert(Array.isArray(callback[3]) && !callback[3].length, 'pure effect ceiling survived execution edit');
    assert(receipt.policy?.['type-override-fn-id'], 'apply returns a persisted type identity for undo');

    // The old action lives outside the canvas. A held type refresh must
    // retire it, even after the structured subtree itself has arrived.
    await page.waitForFunction(id => !window.gdGraphEditsReady()
      && window.gdStructuredInputFor(id)?.status === 'available', owner);
    assert(await stale.evaluate(el => !el.isConnected || !!el.closest('[inert]') || el.disabled),
      'refresh removes stale constraint action from keyboard focus');
    await stale.evaluate(el => el.dispatchEvent(new MouseEvent('click', {bubbles: true})));
    assert(await panel.count() === 0, 'retired control cannot reopen an editable panel');
    await page.evaluate(() => renderGraph(true));
    const disclosure = page.locator('.structured-input-strip button');
    await disclosure.waitFor();
    assert(await disclosure.evaluate(el => !!el.closest('[inert]')), 'repaint remains fenced during the held type refresh');
    await disclosure.dispatchEvent('click');
    const repainted = inputs(page).locator('button[aria-label="Constraints events"]');
    if (await repainted.count()) {
      assert(await repainted.isDisabled(), 'intermediate constraint is disabled');
      await repainted.dispatchEvent('click');
    }
    assert(await panel.count() === 0, 'repaint cannot make stale types editable');
  } finally {
    release();
    await stale.dispose();
  }
  await page.waitForFunction(id => {
    if (!window.gdGraphEditsReady()) return false;
    const e = richTypeEntryOf(lookups.fnMap.get(id));
    return e?.args?.handler?.[4]?.includes('browser-main') && e?.args?.events?.[0] === 'map';
  }, owner, {timeout: 60000});
  await openInputs(page, owner);
  const fresh = action(page, 'Constraints events');
  await fresh.focus();
  assert(await fresh.evaluate(el => document.activeElement === el), 'fresh constraint is keyboard accessible');
  const reopened = await constraints(page, 'events');
  assert(await profile(reopened).inputValue() === 'browser', 'saved local constraint reopens with its Browser profile');
  await page.keyboard.press('Escape');
  await reopened.waitFor({state: 'detached'});
}

async function openPicker(page, runtime) {
  await page.waitForFunction(() => window.gdFnPickerGraph?.ready
    && window.gdEditorRoot?.componentNow('fn-picker'), null, {timeout: 60000});
  await action(page, 'Bind handler').press('Enter');
  const ranked = page.waitForResponse(response => new URL(response.url()).pathname === '/api/types/candidates'
    && response.request().method() === 'POST');
  await dialog(page, 'Bind handler').getByRole('button', {name: 'Choose function'}).click();
  const response = await ranked;
  assert(response.ok() && response.request().postDataJSON().expected[4].includes(runtime),
    'picker checks candidates against the specialized callback type');
  await page.locator('.fn-picker-list[data-loaded="true"]').waitFor();
}

async function bindCallback(page, owner) {
  const choice = await candidate(page, 'pure-callback', true);
  await choice.click();
  await page.locator('.fn-picker-popover').waitFor({state: 'hidden'});
  const {command} = await submitInputDialog(page, dialog(page, 'Bind handler'), 'Bind', owner, 'bind');
  assert(command.path.join('.') === 'handler' && command['ref-fn-id'], 'bound the selected compatible callback');
  await page.waitForFunction(id => window.gdGraphEditsReady()
    && window.gdStructuredInputFor(id)?.occupied?.some(field => field.path.join('.') === 'handler'), owner);
}

async function candidate(page, name, compatible) {
  await page.locator('.fn-picker-popover input').fill(names[name]);
  const row = page.locator('.fn-picker-popover .fn-picker-row-' + (compatible ? 'compat' : 'incompat')
    + '[data-fn-name$="' + names[name] + '"]');
  await row.waitFor({timeout: 30000});
  return row;
}

(async () => {
  await waitForServerHealthy();
  const {browser, page} = await newContext(chromium, {boot: false});
  await page.addInitScript(() => {
    window.__executionRootEvents = [];
    for (const name of ['gd-editor-root-changing', 'gd-editor-root-ready', 'gd-editor-root-error',
      'gd-auth-changed', 'gd-graph-changed']) {
      window.addEventListener(name, event => window.__executionRootEvents.push([name, Math.round(performance.now()), event.detail?.message]));
    }
  });
  const errors = [];
  page.on('pageerror', error => { errors.push(error.message); console.log('execution pageerror', error.message.slice(0, 400)); });
  let consoleErrors = 0;
  page.on('console', message => { if (message.type() === 'error' && consoleErrors++ < 3) console.log('execution console.error', message.text().slice(0, 600)); });
  page.on('response', async response => {
    if (new URL(response.url()).pathname === '/api/types/candidates' && !response.ok()) {
      console.log('execution candidates HTTP' + response.status(), (await response.text().catch(() => 'unavailable')).slice(0, 600));
    }
    if (response.status() !== 422) return;
    const url = new URL(response.url());
    const body = await response.text().catch(() => 'unavailable');
    console.log('execution HTTP422', url.pathname + url.search, body.slice(0, 1200));
  });
  page.on('dialog', dialog => dialog.accept());
  let prepared, baseline;
  try {
    baseline = await captureFixtureNamespaces(page);
    let source = fs.readFileSync(path.join(__dirname, '../../test/fixtures/platform/execution_editor.edn'), 'utf8')
      .replaceAll('user.execution-contract', namespace);
    for (const [name, unique] of Object.entries(names)) {
      source = source.replaceAll(':name :' + name + ' ', ':name :' + unique + ' ')
        .replaceAll(':' + namespace + '/' + name + '\n', ':' + namespace + '/' + unique + '\n');
    }
    const imported = await page.request.post(BASE + '/api/import/graph?target=' + branch + '&create=true', {
      headers: {Authorization: 'Bearer ' + AUTH, 'Content-Type': 'application/edn'}, data: source, timeout: 120000,
    });
    assert(imported.ok(), 'ordinary graph source imported into isolated branch');
    const receipt = await imported.json();
    assert(receipt.ok !== false && receipt.status !== 'failed', 'fixture import accepted');
    prepared = {branch, namespace};
    const browserChild = await goto(page, 'browser-child');
    const inherited = await constraints(page, 'handlers');
    assert(await profile(inherited).inputValue() === 'current', 'inherited variable is still generic');
    assert((await inherited.innerText()).includes('Parent functions stay unchanged'),
      'the editor explains that specializing an inherited constraint is local');
    await page.keyboard.press('Escape');
    await inherited.waitFor({state: 'detached'});
    await rename(page, browserChild);
    await saveBrowserProfile(page, browserChild);
    const browserEntry = await entry(page);
    assert(browserEntry.args.handler[4].includes('browser-main'), 'map pin specializes sibling callback expectation');
    await openPicker(page, 'browser-main');
    const rejected = await candidate(page, 'server-callback', false);
    await rejected.click();
    const mismatch = page.locator('.mismatch-explainer.visible');
    await mismatch.waitFor();
    const reason = await mismatch.innerText();
    assert(/Browser/.test(reason) && /JVM/.test(reason), 'server-only callback rejection explains the two execution profiles');
    await page.screenshot({path: '/tmp/graphden-a3-execution-refusal.png', fullPage: true});
    await mismatch.locator('[data-explainer-close]').click();
    await bindCallback(page, browserChild);
    const serverChild = await goto(page, 'server-child');
    const serverEntry = await entry(page);
    assert(serverEntry.args.handler[4].includes('jvm-server') && !serverEntry.args.handler[4].includes('browser-main'),
      'neighboring descendant retains JVM requirement');
    await openPicker(page, 'jvm-server');
    await candidate(page, 'server-callback', true);
    await bindCallback(page, serverChild);
    await goto(page, 'wrapper');
    const root = await entry(page);
    assert(root.args.handlers[2][4][0] === 'execution-var', 'shared root retains generic execution variable');
    assert(root.args.handler[4][0] === 'execution-var', 'shared callback slot remains generic');
    assert(errors.length === 0, 'execution editing produces no browser exceptions');
    console.log('✓ execution contracts: rename, local map pin, sibling isolation and callback filtering');
  } catch (error) {
    const snapshot = await page.evaluate(() => {
      const row = lookups.fnMap.get(selectedFnId);
      const input = window.gdStructuredInputFor(selectedFnId);
      return {url: location.href, rootEvents: window.__executionRootEvents,
        selected: {id: row?.id, name: row?.name},
        rich: richTypeEntryOf(row), status: input?.status, fields: input?.fields, policies: input?.policies,
        panels: [...document.querySelectorAll('.type-inline-host')].map(panel => ({display: panel.style.display,
          text: panel.textContent.slice(0, 800)})),
        picker: [...document.querySelectorAll('.fn-picker-row')].map(row => ({className: row.className, name: row.dataset.fnName})),
        pickerExpected: document.querySelector('.fn-picker-expected')?.textContent,
        pickerReady: window.gdFnPickerGraph?.ready === true,
        pickerRootAvailable: !!window.gdEditorRoot?.componentNow('fn-picker'),
        popovers: [...document.querySelectorAll('.arg-value-edit-popover')].map(panel => panel.getAttribute('aria-label'))};
    }).catch(() => ({snapshotUnavailable: true}));
    console.log('execution finite DOM/type snapshot', JSON.stringify(snapshot));
    await page.screenshot({path: '/tmp/graphden-a3-execution-panel-failure.png', fullPage: true}).catch(() => {});
    throw error;
  } finally {
    try { if (prepared) await cleanupGraphFixture(page, prepared, baseline); }
    finally { await browser.close(); }
  }
})().catch(error => {console.error(error); process.exitCode = 1;});
