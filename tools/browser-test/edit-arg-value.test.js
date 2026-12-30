'use strict';

// Edit the bound value on the selected child and verify the same binding's new version.
const assert = require('node:assert/strict');
const {readInput, writeInput, withInputProbe, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('const', 'value', async (page, owner, open) => {
  const seed = await writeInput(page, {action: 'bind', 'fn-id': owner, path: ['value'], value: 42});
  await open();
  const edit = page.getByRole('button', {name: 'Edit value', exact: true});
  const summary = page.locator('.structured-bound-row').filter({has: edit}).locator('.structured-bound-value');
  assert.equal(await summary.textContent(), '42');
  await edit.click();
  const dialog = page.getByRole('dialog', {name: 'Edit value', exact: true});
  const control = dialog.getByLabel('New value for value', {exact: true});
  assert.equal(await control.inputValue(), '42');
  assert.ok(await dialog.getByRole('button', {name: 'Save', exact: true}).isEnabled());
  await control.fill('99');
  const {command, receipt} = await submitInputDialog(page, dialog, 'Save', owner, 'edit');
  assert.equal(command['binding-id'], seed['binding-id']);
  assert.equal(command['expected-version'], seed['version-id']);
  assert.notEqual(receipt['version-id'], seed['version-id']);
  assert.equal(command.value, 99);
  await summary.filter({hasText: /^99$/}).waitFor();
  const saved = await readInput(page, owner);
  const binding = saved.occupied.find(item => item['binding-id'] === seed['binding-id']);
  assert.deepEqual(binding.path, ['value']);
  assert.equal(binding['edit-value'], 99);
  assert.equal(binding['version-id'], receipt['version-id']);
}).catch(error => {
  console.error('edit-arg-value failed:', error);
  process.exitCode = 1;
});
