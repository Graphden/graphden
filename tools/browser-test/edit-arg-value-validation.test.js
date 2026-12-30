'use strict';

// Port refinements are enforced before apply. A rejected edit must preserve
// both the stored literal and the version that a subsequent valid edit uses.
const assert = require('node:assert/strict');
const {api} = require('./edit-test-helpers');
const {readInput, writeInput, withInputProbe, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('http-server', 'port', async (page, owner, open) => {
  const seed = await writeInput(page, {action: 'bind', 'fn-id': owner, path: ['port'], value: 8080});
  const edit = {action: 'edit', 'fn-id': owner, 'binding-id': seed['binding-id']};
  const current = async () => {
    const input = await readInput(page, owner);
    const binding = input.occupied.find(item => item['binding-id'] === seed['binding-id']);
    assert.deepEqual(binding.path, ['port']);
    return binding;
  };
  assert.equal((await current())['edit-value'], 8080);
  const changed = await writeInput(page, {...edit, value: 443});
  assert.notEqual(changed['version-id'], seed['version-id']);
  for (const value of [-1, 65536, 'not-a-number']) {
    const response = await api(page, 'POST', '/api/structured-input/preview', {...edit, value});
    assert.equal(response.status, 422, 'invalid port must fail type checking');
    const refusal = JSON.parse(response.body);
    assert.equal(refusal.ok, false);
    assert.ok(refusal.error && !refusal['expected-state'] && !refusal.committed);
    const stored = await current();
    assert.equal(stored['edit-value'], 443);
    assert.equal(stored['version-id'], changed['version-id']);
  }
  await open();
  const button = page.getByRole('button', {name: 'Edit port', exact: true});
  const row = page.locator('.structured-bound-row').filter({has: button});
  assert.equal(await row.locator('.structured-bound-value').textContent(), '443');
  assert.match(await row.innerText(), /\bport\b/i);
  await button.click();
  const dialog = page.getByRole('dialog', {name: 'Edit port', exact: true});
  const input = dialog.getByLabel('New value for port', {exact: true});
  assert.equal(await input.inputValue(), '443');
  const applies = [];
  page.on('request', request => {
    if (new URL(request.url()).pathname === '/api/structured-input/apply') applies.push(request);
  });
  await input.fill('80');
  await dialog.locator('.arg-value-edit-status.ok:not(.err)').waitFor();
  await input.fill('-1');
  const error = dialog.locator('.arg-value-edit-status.err:not(.ok)');
  await error.waitFor();
  assert.match(await error.innerText(), /refine|port|range|>=|<=|satisfies|fails|65535/i);
  assert.equal(applies.length, 0);
  assert.equal((await current())['version-id'], changed['version-id']);
  await input.fill('22');
  await dialog.locator('.arg-value-edit-status.ok:not(.err)').waitFor();
  const {command, receipt} = await submitInputDialog(page, dialog, 'Save', owner, 'edit');
  assert.equal(applies.length, 1);
  assert.equal(command.value, 22);
  assert.equal(command['expected-version'], changed['version-id']);
  const saved = await current();
  assert.equal(saved['edit-value'], 22);
  assert.equal(saved['version-id'], receipt['version-id']);
  await row.locator('.structured-bound-value').filter({hasText: /^22$/}).waitFor();
}).catch(error => {
  console.error('edit-arg-value-validation failed:', error);
  process.exitCode = 1;
});
