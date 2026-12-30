'use strict';

const assert = require('node:assert/strict');
const {readInput, writeInput, withInputProbe, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('str-len', 'string', async (page, owner, open) => {
  const seed = await writeInput(page, {action: 'bind', 'fn-id': owner, path: ['string'], value: ' '});
  await open();
  const edit = page.getByRole('button', {name: 'Edit string', exact: true});
  const summary = page.locator('.structured-bound-row').filter({has: edit}).locator('.structured-bound-value');
  assert.equal(await summary.textContent(), '"␣"');
  assert.match(await summary.getAttribute('title'), /single space/);

  await edit.click();
  const dialog = page.getByRole('dialog', {name: 'Edit string', exact: true});
  const control = dialog.getByLabel('New value for string', {exact: true});
  assert.equal(await control.inputValue(), ' ', 'only the read-only label substitutes glyphs');
  const long = 'a fairly long text value that wraps on a narrow card 🐈';
  await control.fill(long);
  const {command} = await submitInputDialog(page, dialog, 'Save', owner, 'edit');
  assert.equal(command['binding-id'], seed['binding-id']);
  assert.equal(command.value, long);
  await summary.filter({hasText: /…"$/}).waitFor();
  assert.equal(await summary.textContent(), JSON.stringify(Array.from(long).slice(0, 47).join('') + '…'));
  assert.equal(await summary.getAttribute('title'), null);
  assert.ok(await summary.evaluate(el => el.scrollWidth <= el.clientWidth + 1), 'no horizontal clipping');
  const view = await readInput(page, owner);
  assert.equal(view.occupied.find(row => row['binding-id'] === seed['binding-id'])['edit-value'], long);
  await edit.click();
  assert.equal(await control.inputValue(), long, 'reopening restores the entire input');
}).catch(error => {
  console.error('edit-value-card-display failed:', error);
  process.exitCode = 1;
});
