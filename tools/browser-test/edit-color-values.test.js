// Typed color edits through the actual graph, including manual text, native
// picker, alpha, invalid-value diagnostics and the compact canvas preview.
// Run with GRAPHDEN_URL/AUTH_TOKEN; all imported fixture graphs are cleaned up.
const {decode: decodeComponentPlanReplies} = require('./component-plan-replies');
const {chromium} = require('playwright');
const {execFileSync} = require('node:child_process');
const path = require('node:path');
const {assert, newContext, api, waitForServerHealthy, AUTH, BASE} = require('./edit-test-helpers');
const {readInput, openInputs, submitInputDialog} = require('./structured-input-helpers');
const {captureFixtureNamespaces, cleanupGraphFixture} = require('./ui-graph-fixture-cleanup');
const {components} = require('./selective-copy-errors');
const branch = 'color-values-' + process.pid + '-' + Date.now().toString(36);

(async () => {
  await waitForServerHealthy();
  const {browser, page} = await newContext(chromium, {boot: false});
  page.setDefaultTimeout(120000);
  const errors = [];
  let prepared;
  let baseline;
  let phase = 'initial-boot';
  const checkpoint = next => { phase = next; console.log('color phase', JSON.stringify({phase, time: Date.now()})); };
  const receipts = [], pendingReceipts = [];
  const reasons = new Set(['policy-refresh-required', 'type-source-mismatch', 'type-check-failed',
    'type-unresolved', 'structural-operation-source-mismatch', 'source-unavailable']);
  const uuid = value => typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value) ? value : null;
  page.on('response', response => {
    const url = new URL(response.url());
    if (!['/ui-preview/plan', '/api/ui/configuration/plan'].includes(url.pathname)) return;
    const started = phase;
    pendingReceipts.push((async () => {
      let body; try { body = await response.json(); } catch (_) {}
      const items = url.pathname === '/api/ui/configuration/plan'
        ? decodeComponentPlanReplies(response.request().postDataJSON(), response.status(), body)
        : [{component: null, status: response.status(), body}];
      for (const item of items) {
        const body = item.body, component = item.component;
        if (component && !components.has(component)) throw Error('Unknown observed UI component');
        const row = {phase: started, kind: component ? 'component' : 'review', component, status: item.status,
          parsed: !!body, ok: body?.ok === true || body?.format === 1,
          code: body?.code == null ? null : ['policy-refresh-required', 'component-missing'].includes(body.code) ? body.code : 'other',
          retryable: body?.retryable === true,
          reason: body?.reason == null ? null : reasons.has(body.reason) ? body.reason : 'other',
          target: uuid(body?.['fn-id']), selection: uuid(body?.['selection-id'])};
        if (receipts.length < 128) receipts.push(row);
      }
    })());
  });
  page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  try {
    baseline = await captureFixtureNamespaces(page);
    prepared = JSON.parse(execFileSync('bb', ['-cp', 'src', 'tools/ui_preview/prepare.clj',
      '--account-menu', '--picker', BASE, branch, 'user.color-check'], {
      encoding: 'utf8', timeout: 120000, cwd: path.resolve(__dirname, '../..'), env: {...process.env, AUTH_TOKEN: AUTH}
    }));
    console.log('color fixture', JSON.stringify({branch, namespace: prepared.namespace}));
    checkpoint('initial-boot');
    await page.goto(prepared.url);
    await page.waitForFunction(() => window.gdShellMenuGraph?.ready);
    await page.waitForFunction(() => typeof selectedFnId !== 'undefined' && selectedFnId
      && window.gdStructuredInputFor?.(selectedFnId)?.status === 'available'
      && lookups.fnMap.get(selectedFnId)?.name === 'theme-canvas-background');
    const root = await page.evaluate(() => selectedFnId);
    const headers = {'X-Graphden-Branch': branch};
    const valueField = async () => (await readInput(page, root, headers)).occupied
      .find(row => row.path.length === 1 && row.path[0] === 'value');
    const button = name => page.getByRole('button', {name: name + ' value', exact: true});
    const dialog = name => page.getByRole('dialog', {name: name + ' value', exact: true});
    const remove = async binding => {
      await button('Remove').press('Enter');
      const {command} = await submitInputDialog(page, dialog('Remove'), 'Remove', root, 'remove');
      assert(command['binding-id'] === binding['binding-id']
        && command['expected-version'] === binding['version-id'], 'only the current color binding is removed');
      await button('Bind').waitFor();
      assert(!await valueField(), 'the input is free after removal');
    };
    const source = await valueField();
    assert(source?.['edit-ref']?.name === '_theme-base-canvas-background', 'the imported color source is selected');
    await openInputs(page, root);
    await remove(source);
    const free = page.locator('.type-inline-host[data-structured-inputs]:visible').filter({has: button('Bind')});
    const typeLabel = await free.innerText();
    assert(/\bcolor\b/i.test(typeLabel) && !typeLabel.includes('matches'),
      'the input shows its color type without a regex covering the bind button');
    await button('Bind').press('Enter');
    const bind = dialog('Bind');
    await bind.getByRole('textbox', {name: 'Value for value', exact: true}).fill('#1234');
    await bind.locator('.arg-value-edit-status.ok:not(.err)').waitFor();
    const seeded = await submitInputDialog(page, bind, 'Bind', root, 'bind');
    assert(seeded.command.value === '#1234', 'short HEX with alpha is saved as text');
    const occupied = page.locator('.structured-bound-row').filter({has: button('Edit')});
    const preview = occupied.locator('.arg-literal-preview svg rect');
    await preview.waitFor();
    assert(await preview.getAttribute('fill') === '#1234', 'canvas preview uses the actual value');
    const formResponse = page.waitForResponse(response => new URL(response.url()).pathname === '/api/value-form');
    await button('Edit').click();
    assert((await formResponse).ok(), 'the color value form loads on the edited branch');
    const popover = dialog('Edit');
    const widget = popover.locator('[data-form-widget="color"]');
    const text = widget.getByRole('textbox', {name: 'HEX color'});
    const alpha = widget.getByRole('spinbutton', {name: 'Alpha (0–255)'});
    await text.waitFor();
    assert(await page.locator('.value-form-raw-toggle').count() === 0,
      'a manual text widget has no redundant raw mode that bypasses validation');
    assert(await text.inputValue() === '#1234', 'manual notation and alpha are preserved on open');
    assert(await alpha.inputValue() === '68', 'short HEX alpha expands correctly');
    checkpoint('ui-invalid-not-sent');
    const attempts = [];
    const capture = request => {
      if (new URL(request.url()).pathname.startsWith('/api/structured-input/')) attempts.push(request);
    };
    page.on('request', capture);
    await text.fill('wrong');
    assert(await text.evaluate(el => el.validity.customError), 'invalid manual text has a form error');
    const save = popover.getByRole('button', {name: 'Save', exact: true});
    if (await save.isEnabled()) await save.click();
    await popover.locator('.arg-value-edit-status.err:not(.ok)').waitFor();
    assert(await widget.count() === 1 && attempts.length === 0, 'invalid color never reaches preview or apply');
    page.off('request', capture);
    await text.fill('#11223380');
    const saveError = popover.locator('.arg-value-edit-error');
    assert(await saveError.getAttribute('role') === 'alert' && await saveError.getAttribute('aria-live') === 'polite',
      'save feedback retains its live alert semantics');
    assert(await saveError.innerText() === '' && !await saveError.evaluate(el => el.classList.contains('visible')),
      'corrected input clears the previous failed-save announcement');
    assert(!await text.evaluate(el => el.validity.customError), 'corrected Color has no native invalid state');
    assert(await alpha.inputValue() === '128', 'manual alpha reaches its control');
    await widget.locator('input[type=color]').evaluate(el => {
      el.value = '#aabbcc';
      el.dispatchEvent(new Event('input', {bubbles: true}));
    });
    assert(await text.inputValue() === '#aabbcc80', 'RGB picker preserves alpha');
    await alpha.fill('64');
    assert(await text.inputValue() === '#aabbcc40', 'alpha input updates the shared field');
    await page.screenshot({path: '/tmp/graphden-a3-color-editor.png', fullPage: true});
    checkpoint('valid-save');
    const {command, receipt} = await submitInputDialog(page, popover, 'Save', root, 'edit');
    assert(command['binding-id'] === seeded.receipt['binding-id']
      && command['expected-version'] === seeded.receipt['version-id'], 'the edited color matches the chosen binding');
    checkpoint('valid-save-ack');
    const saved = await valueField();
    assert(saved?.['binding-id'] === receipt['binding-id'] && saved['version-id'] === receipt['version-id']
      && saved['edit-value'] === '#aabbcc40', 'valid color is persisted before reload');
    await widget.waitFor({state: 'detached'});
    checkpoint('valid-reload');
    await page.reload();
    await page.waitForFunction(() => window.gdShellMenuGraph?.ready);
    assert(await page.evaluate(() => getComputedStyle(document.body).getPropertyValue('--bg').trim()) === '#aabbcc40',
      'saved color feeds the actual UI graph');
    await page.waitForFunction(id => window.gdStructuredInputFor?.(id)?.status === 'available'
      && selectedFnId === id, root);
    await openInputs(page, root);
    await preview.waitFor();
    assert(await preview.getAttribute('fill') === '#aabbcc40', 'saved preview preserves alpha');
    checkpoint('intentional-api-invalid');
    const invalid = await api(page, 'POST', '/api/structured-input/preview',
      {action: 'edit', 'fn-id': root, 'binding-id': saved['binding-id'], value: 'wrong'}, headers);
    assert(invalid.status === 422, 'invalid color is rejected during preview');
    const refusal = JSON.parse(invalid.body);
    assert(refusal.ok === false && refusal.error && !refusal['expected-state'], 'invalid color cannot be applied');
    const retained = await valueField();
    assert(retained['version-id'] === saved['version-id'] && retained['edit-value'] === '#aabbcc40',
      'failed preview preserves the version used by the UI');
    const planQuery = new URLSearchParams({branch, initial: prepared.entries.initial,
      update: prepared.entries.update, view: prepared.entries.view});
    const plan = await page.request.get(BASE + '/ui-preview/plan?' + planQuery,
      {headers: {Authorization: 'Bearer ' + AUTH}});
    assert(plan.ok(), 'the validated UI plan still exports after the rejected change');
    checkpoint('view-is-not-a-color-value');
    await remove(retained);
    await button('Bind').press('Enter');
    await bind.getByRole('button', {name: 'Choose function', exact: true}).click();
    const picker = page.locator('.fn-picker-popover');
    await picker.getByPlaceholder('Filter fns…').fill('as-ui-view');
    await picker.locator('.fn-picker-row-incompat[data-fn-name$=".as-ui-view"]:visible').click();
    const mismatch = await page.locator('.mismatch-explainer.visible').innerText();
    assert(/ui-view|UiView/i.test(mismatch), 'a view is rejected by the precise Color sink before execution');
    await page.screenshot({path: '/tmp/graphden-a3-color-view-refusal.png', fullPage: true});
    assert(!await valueField(), 'the refused view does not become a saved color binding');
    assert(errors.length === 0, 'color editing has no browser exceptions');
  } catch (error) {
    await Promise.all(pendingReceipts);
    const context = await page.evaluate(() => {
      const state = window.gdUIConfigurationState?.();
      return {selection: state?.selection?.['fn-id'] || null, revision: state?.revision || null,
        shellReady: window.gdShellMenuGraph?.ready === true};
    }).catch(() => null);
    console.log('finite plan diagnostics', JSON.stringify({phase, context, receipts, count: pendingReceipts.length}));
    throw error;
  } finally {
    try { if (prepared) await cleanupGraphFixture(page, prepared, baseline); }
    finally { await browser.close(); }
  }
})().catch(error => {console.error(error); process.exitCode = 1;});
