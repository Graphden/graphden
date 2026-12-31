'use strict';

// The collection is one versioned input. Draft edits must not publish
// intermediate lists, even when removing the first of several items.
const assert = require('node:assert/strict');
const {readInput, withInputProbe, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('do', 'steps', async (page, owner, open) => {
  await open();
  const writes = [];
  page.on('request', request => {
    if (new URL(request.url()).pathname === '/api/structured-input/apply'
      && request.postDataJSON()['fn-id'] === owner) writes.push(request.postDataJSON());
  });
  const button = name => page.getByRole('button', {name, exact: true});
  await button('Bind steps').click();
  const dialog = page.getByRole('dialog', {name: 'Bind steps', exact: true});
  const item = dialog.getByLabel('New item for steps');
  const raw = dialog.getByLabel('Value for steps', {exact: true});
  await item.fill('"a"');
  await item.press('Enter');
  await item.fill('"b"');
  await button('Add item').click();
  assert.deepEqual(JSON.parse(await raw.inputValue()), ['a', 'b']);
  assert.equal(writes.length, 0);
  const {receipt} = await submitInputDialog(page, dialog, 'Bind', owner, 'bind');
  const edit = page.getByRole('dialog', {name: 'Edit steps', exact: true});
  await button('Edit steps').click();
  const draft = edit.getByLabel('New value for steps', {exact: true});
  assert.deepEqual(JSON.parse(await draft.inputValue()), ['a', 'b']);
  const add = edit.getByLabel('New item for steps');
  await add.fill('{"a":1,"a":2}');
  await add.press('Enter');
  assert.match(await edit.getByRole('status').textContent(), /Duplicate/);
  await add.fill('"c"');
  await add.press('Enter');
  assert.deepEqual(JSON.parse(await draft.inputValue()), ['a', 'b', 'c']);
  const remove = edit.getByLabel('Item number (starting at 1)');
  await remove.fill('0');
  await button('Remove item').click();
  assert.deepEqual(JSON.parse(await draft.inputValue()), ['a', 'b', 'c']);
  await remove.fill('3');
  await button('Move up').click();
  assert.equal(await remove.inputValue(), '2');
  assert.deepEqual(JSON.parse(await draft.inputValue()), ['a', 'c', 'b']);
  await button('Move down').click();
  await button('Move down').click();
  assert.match(await edit.getByRole('status').textContent(), /end/);
  await remove.fill('2');
  await add.fill('"inserted"');
  await button('Insert before').click();
  assert.deepEqual(JSON.parse(await draft.inputValue()), ['a', 'inserted', 'b', 'c']);
  await button('Remove item').click();
  await remove.fill('1');
  await button('Remove item').click();
  assert.deepEqual(JSON.parse(await draft.inputValue()), ['b', 'c']);
  assert.equal(writes.length, 1);
  const {command, receipt: saved} = await submitInputDialog(page, edit, 'Save', owner, 'edit');
  assert.equal(command['binding-id'], receipt['binding-id']);
  assert.equal(command['expected-version'], receipt['version-id']);
  assert.notEqual(saved['version-id'], receipt['version-id']);
  assert.equal(writes.length, 2);
  const field = (await readInput(page, owner)).occupied.find(row => row['binding-id'] === receipt['binding-id']);
  assert.equal(field['version-id'], saved['version-id']);
  await button('Edit steps').click();
  assert.deepEqual(JSON.parse(await draft.inputValue()), ['b', 'c']);
  await page.keyboard.press('Escape');
  console.log('PASS sequence item editing and versioned save');
}).catch(error => {
  console.error('edit-sequence-items failed:', error);
  process.exitCode = 1;
});
