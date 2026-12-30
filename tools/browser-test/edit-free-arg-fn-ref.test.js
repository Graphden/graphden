'use strict';

// Pick a function through the input editor. Selection stays a draft until Bind.
const assert = require('node:assert/strict');
const {getEntities} = require('./edit-test-helpers');
const {readInput, withInputProbe, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('const', 'value', async (page, owner, open) => {
  const name = 'current-time-ms';
  const clock = (await getEntities(page, name)).fns.find(row => row.name === name);
  assert.ok(clock?.id);
  await open();
  await page.getByRole('button', {name: 'Bind value', exact: true}).press('Enter');
  const dialog = page.getByRole('dialog', {name: 'Bind value', exact: true});
  await dialog.getByRole('button', {name: 'Choose function', exact: true}).click();
  const picker = page.locator('.fn-picker-popover');
  await picker.waitFor();
  await picker.locator('.fn-picker-list .fn-picker-ns-toggle').nth(5).waitFor({state: 'attached'});
  await picker.getByPlaceholder('Filter fns…').fill(name);
  const match = picker.locator('.fn-picker-row[data-fn-name$=".current-time-ms"]:visible');
  await match.waitFor();
  assert.ok((await picker.locator('.fn-picker-row:visible').allTextContents()).every(text => text.includes(name)));
  await match.click();
  await picker.waitFor({state: 'detached'});
  const chosen = dialog.getByRole('textbox', {name: 'Function for value', exact: true});
  assert.ok((await chosen.inputValue()).endsWith(name));
  assert.equal(await chosen.getAttribute('readonly'), '');
  assert.equal((await readInput(page, owner)).occupied.length, 0);
  const {command, receipt} = await submitInputDialog(page, dialog, 'Bind', owner, 'bind');
  assert.deepEqual(command.path, ['value']);
  assert.equal(command['ref-fn-id'], clock.id);
  assert.ok(!Object.hasOwn(command, 'value'));
  const edit = page.getByRole('button', {name: 'Edit value', exact: true});
  const summary = page.locator('.structured-bound-row').filter({has: edit}).locator('.structured-bound-value');
  assert.equal(await summary.textContent(), 'Function · ' + name);
  const saved = await readInput(page, owner);
  assert.equal(saved.occupied.length, 1);
  const [row] = saved.occupied;
  assert.equal(row['binding-id'], receipt['binding-id']);
  assert.equal(row['version-id'], receipt['version-id']);
  assert.deepEqual(row.path, ['value']);
  assert.equal(row['edit-ref'].id, clock.id);
  assert.ok(!Object.hasOwn(row, 'edit-value'));
}).catch(error => {
  console.error('edit-free-arg-fn-ref failed:', error);
  process.exitCode = 1;
});
