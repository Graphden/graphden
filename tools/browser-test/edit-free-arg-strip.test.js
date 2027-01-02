'use strict';

// A single open numeric list offers both literal and reference binding.
// Cancelling either draft must leave the same inherited field available.
const assert = require('node:assert/strict');
const {withInputProbe, readInput} = require('./structured-input-helpers');

withInputProbe('add', 'nums', async (page, owner, open) => {
  await open();
  const bind = page.getByRole('button', {name: 'Bind nums', exact: true});
  await bind.waitFor();
  assert.equal(await bind.count(), 1);
  await bind.click();
  const dialog = page.getByRole('dialog', {name: 'Bind nums', exact: true});
  const literal = dialog.getByLabel('Value for nums', {exact: true});
  await literal.fill('[1, 2]');
  assert.equal(await literal.inputValue(), '[1, 2]');
  await dialog.getByRole('button', {name: 'Choose function', exact: true}).click();
  const picker = page.locator('.fn-picker-popover');
  await picker.waitFor();
  // The document-level picker handler owns Escape outside the search field.
  await picker.getByRole('button', {name: 'Cancel', exact: true}).press('Escape');
  await picker.waitFor({state: 'hidden'});
  assert.equal(await literal.inputValue(), '[1, 2]', 'dismissal preserves the unfinished literal');
  await literal.press('Escape');
  await dialog.waitFor({state: 'detached'});
  assert.ok(await bind.isEnabled());
  const current = await readInput(page, owner);
  assert.deepEqual(current.fields.map(field => field.name), ['nums']);
  assert.deepEqual(current.occupied, []);
}).catch(error => {
  console.error('edit-free-arg-strip failed:', error);
  process.exitCode = 1;
});
