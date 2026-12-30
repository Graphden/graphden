'use strict';

const assert = require('node:assert/strict');
const {writeInput, withInputProbe} = require('./structured-input-helpers');

// A rejected draft stays editable and its explanation belongs to the field.
withInputProbe('http-server', 'port', async (page, owner, open) => {
  await writeInput(page, {action: 'bind', 'fn-id': owner, path: ['port'], value: 8080});
  await open();
  const edit = page.getByRole('button', {name: 'Edit port', exact: true});
  await edit.click();
  const dialog = page.getByRole('dialog', {name: 'Edit port', exact: true});
  const input = dialog.getByLabel('New value for port', {exact: true});
  const status = dialog.locator('.arg-value-edit-status');
  const requests = [];
  page.on('request', request => {
    if (/\/structured-input\/(preview|apply)$/.test(new URL(request.url()).pathname)) requests.push(request.method());
  });
  await input.fill('65536');
  assert.equal(await input.getAttribute('aria-invalid'), 'true');
  assert.ok(await input.evaluate(el => document.getElementById(el.getAttribute('aria-describedby'))
    === el.closest('[role=dialog]').querySelector('.arg-value-edit-status')));
  const message = await status.innerText();
  assert.match(message, /refine|port|range|>=|<=|satisfies|fails|65535/i);
  await dialog.getByRole('button', {name: 'Save', exact: true}).click();
  const error = dialog.locator('.arg-value-edit-error.visible');
  await error.waitFor();
  assert.equal(await error.innerText(), message);
  assert.equal(await input.inputValue(), '65536');
  await input.fill('443');
  assert.equal(await input.getAttribute('aria-invalid'), null);
  assert.match(await status.innerText(), /valid/i);
  await error.waitFor({state: 'hidden'});
  await page.keyboard.press('Escape');
  await dialog.waitFor({state: 'hidden'});
  assert.deepEqual(requests, [], 'invalid drafts never reach preview or apply');
  await edit.click();
  assert.equal(await input.inputValue(), '8080');
}).catch(error => {
  console.error('edit-mismatch-explainer failed:', error);
  process.exitCode = 1;
});
