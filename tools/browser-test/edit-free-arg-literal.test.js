'use strict';

// Bind text from the canvas and verify the typed literal after the graph refresh.
const assert = require('node:assert/strict');
const {readInput, withInputProbe, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('str-len', 'string', async (page, owner, open) => {
  await open();
  const bind = page.getByRole('button', {name: 'Bind string', exact: true});
  const fields = page.locator('.type-inline-host[data-structured-inputs]:visible').filter({has: bind});
  assert.match(await fields.innerText(), /\btext\b/i);
  await bind.press('Enter');
  const dialog = page.getByRole('dialog', {name: 'Bind string', exact: true});
  const control = dialog.getByRole('textbox', {name: 'Value for string', exact: true});
  assert.equal(await control.inputValue(), '');
  await control.fill('hello');
  const {command, receipt} = await submitInputDialog(page, dialog, 'Bind', owner, 'bind');
  assert.deepEqual(command.path, ['string']);
  assert.equal(command.value, 'hello');
  assert.ok(!Object.hasOwn(command, 'ref-fn-id'));
  const edit = page.getByRole('button', {name: 'Edit string', exact: true});
  const summary = page.locator('.structured-bound-row').filter({has: edit}).locator('.structured-bound-value');
  assert.equal(await summary.textContent(), '"hello"');
  assert.equal(await bind.count(), 0);
  const saved = await readInput(page, owner);
  assert.equal(saved.occupied.length, 1);
  const [binding] = saved.occupied;
  assert.equal(binding['binding-id'], receipt['binding-id']);
  assert.equal(binding['version-id'], receipt['version-id']);
  assert.deepEqual(binding.path, ['string']);
  assert.equal(binding['edit-value'], 'hello');
  assert.ok(!binding['edit-ref']);
}).catch(error => {
  console.error('edit-free-arg-literal failed:', error);
  process.exitCode = 1;
});
