const {openInputs, readInput, submitInputDialog} = require('./structured-input-helpers');
// Edit a numeric list through the input dialog, then move its owner.
const { chromium } = require('playwright');
const { assert, newContext, api, getEntities, deleteFnByName } =
  require('./edit-test-helpers');

const TEST_NAME = 'sequence-' + require('node:crypto').randomUUID();

(async () => {
  const { browser, page } = await newContext(chromium, {boot: false});
  console.log('Phase 5 — sequence edits and namespace moves');
  let namespace;
  try {
    const name = 'move-' + TEST_NAME;
    await api(page, 'POST', '/api/entities/ns', new URLSearchParams({name}).toString());
    namespace = (await api(page, 'GET', '/api/graph/entities?scope=tree')).namespaces.find(row => row.name === name);
    assert(namespace, 'owned namespace created');

    const ents = await getEntities(page, 'add');
    const add = ents.fns.find(f => f.name === 'add');
    assert(add, 'add baseline resolved');
    await api(page, 'POST', '/api/entities/fn',
              'name=' + TEST_NAME + '&parent-ids=' + add.id);
    const created = (await getEntities(page, TEST_NAME)).fns.find(f => f.name === TEST_NAME);
    assert(created, 'test fn created');

    await page.goto(require('./edit-test-helpers').BASE + '/#fn:' + created.id);
    await openInputs(page, created.id);
    let binding;
    for (const values of [[1], [1, 2], [2]]) {
      const action = binding ? 'edit' : 'bind';
      const verb = binding ? 'Edit' : 'Bind';
      await page.getByRole('button', {name: verb + ' nums', exact: true}).click();
      const dialog = page.getByRole('dialog', {name: verb + ' nums', exact: true});
      const control = dialog.getByRole('textbox', {name: binding ? 'New value for nums' : 'Value for nums', exact: true});
      await control.fill(JSON.stringify(values));
      const {receipt} = await submitInputDialog(page, dialog, binding ? 'Save' : 'Bind', created.id, action);
      if (binding) assert(receipt['binding-id'] === binding, 'the edit retains its input identity');
      binding = receipt['binding-id'];
      const input = await readInput(page, created.id);
      const field = input.occupied.find(item => item['binding-id'] === binding);
      assert(field && field['version-id'] === receipt['version-id'], 'exact persisted list version');
      const actual = field['edit-value-format'] === 'tagged'
        ? await page.evaluate(value => GraphdenBrowser.decode(value), field['edit-value']) : field['edit-value'];
      assert(JSON.stringify(actual) === JSON.stringify(values), 'numeric list order and contents persist');
      await page.waitForFunction(({id, version}) => gdGraphEditsReady()
        && gdStructuredInputFor(id)?.occupied?.some(field => field['version-id'] === version),
      {id: created.id, version: receipt['version-id']});
    }

    await page.keyboard.press('Escape');
    for (const destination of [namespace, null]) {
      await page.waitForFunction(({id, old}) => gdGraphEditsReady()
        && lookups.fnMap.has(id) && (lookups.fnMap.get(id)['namespace-id'] || null) === old,
      {id: created.id, old: destination ? null : namespace.id});
      const card = page.locator('.node-overlay[data-original-fn-id="' + created.id + '"]');
      await card.locator('.ancestor-line[data-level="0"] button.more-actions-trigger').click();
      await page.locator('.row-actions-popover [data-action="namespace-move"]').click();
      await page.getByRole('button', {name: 'Move to another namespace…'}).click();
      if (destination) await page.getByRole('combobox', {name: 'Filter namespaces'}).fill(destination.name);
      const key = destination?.id || 'root';
      const choice = page.locator('#ns-picker-list [data-ns-key="' + key + '"]');
      await choice.waitFor({state: 'visible'});
      const [response] = await Promise.all([
        page.waitForResponse(r => r.request().method() === 'PUT'
          && new URL(r.url()).pathname === '/api/entities/fn/' + created.id),
        choice.click({timeout: 10000}),
      ]);
      assert(response.ok(), 'namespace change saved');
      const graph = await getEntities(page, created.id);
      const saved = graph.fns.find(row => row.id === created.id);
      assert((saved['namespace-id'] || null) === (destination?.id || null), 'exact namespace persisted');
      assert(saved['structured-input'].occupied.some(row => row['binding-id'] === binding),
        'namespace move keeps the list binding');
    }
  } finally {
    await page.goto('about:blank');
    await deleteFnByName(page, TEST_NAME);
    if (namespace) await api(page, 'DELETE', '/api/entities/ns/' + namespace.id);
    await browser.close();
  }
  console.log('Phase 5 — PASS');
})().catch(e => { console.error('Phase 5 — FAIL:', e.message); process.exit(1); });
