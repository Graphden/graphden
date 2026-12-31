'use strict';

// Build a component list with the ordinary list constructor and function
// picker. Extending its head must keep the list and its caller connected.
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {api, getEntities, nodeApi} = require('./edit-test-helpers');
const {extendInPlace} = require('./tutorial-tour-helpers');
const {withInputChild, withInputProbe, readInput, writeInput, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('cons', 'item', async (page, list, open) => {
  const component = async name => {
    const matches = (await api(page, 'GET', '/api/graph/entities?scope=search&q=web.components/' + name)).fns.filter(row => row.name === name);
    assert.equal(matches.length, 1, 'unique component ' + name);
    return matches[0].id;
  };
  const button = await component('button');
  const stack = await component('stack');
  await writeInput(page, {action: 'bind', 'fn-id': list, path: ['coll'], value: []});
  await open();
  await page.getByRole('button', {name: 'Bind item', exact: true}).click();
  const dialog = page.getByRole('dialog', {name: 'Bind item', exact: true});
  await dialog.getByRole('button', {name: 'Choose function', exact: true}).click();
  const picker = page.locator('.fn-picker-popover');
  await picker.getByPlaceholder('Filter fns…').fill('button');
  // Exercise selection after the global verdict, before scoped preview.
  await picker.locator('.fn-picker-list[data-loaded="true"]').waitFor();
  await picker.locator('.fn-picker-row[data-fn-name="web.components.button"]:visible').click();
  await picker.waitFor({state: 'detached'});
  const {command, receipt} = await submitInputDialog(page, dialog, 'Bind', list, 'bind');
  assert.equal(command['ref-fn-id'], button);
  const slot = async () => (await readInput(page, list)).occupied
    .find(row => row['binding-id'] === receipt['binding-id']);
  assert.equal((await slot())['edit-ref'].id, button);

  const name = 'component-' + randomUUID();
  try {
    await page.waitForFunction(() => gdGraphEditsReady());
    await extendInPlace(page, 'button', name);
    const child = (await slot())['edit-ref'].id;
    const created = (await getEntities(page, name)).fns.find(row => row.id === child);
    assert.equal(created.name, name);
    assert.deepEqual(created['parent-ids'], [button]);
    await withInputChild(page, stack, async owner => {
      await writeInput(page, {action: 'bind', 'fn-id': owner, path: ['children'], 'ref-fn-id': list});
      const run = await api(page, 'POST', '/api/execute', {'fn-id': owner, args: {}, 'persist?': false});
      assert.equal(run.status, 'succeeded');
      assert.match(JSON.stringify(run.result), /"button"/);
    });
  } finally {
    const children = (await getEntities(page, name)).fns.filter(row =>
      row.name === name && row['parent-ids']?.includes(button));
    for (const child of children) {
      if ((await slot())['edit-ref'].id === child.id) {
        await writeInput(page, {action: 'edit', 'fn-id': list,
          'binding-id': receipt['binding-id'], 'ref-fn-id': button});
      }
      const deleted = await nodeApi('DELETE', '/api/entities/fn/' + child.id);
      await deleted.text();
      assert.ok(deleted.ok, 'removed the exact component extension');
    }
  }
  console.log('PASS component list picker, extension and rendering');
}).catch(error => {
  console.error('edit-append-fnref-palette failed:', error);
  process.exitCode = 1;
});
