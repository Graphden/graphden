'use strict';

// Narrow an occupied text input without replacing its binding or its value.
const assert = require('node:assert/strict');
const {getEntities} = require('./edit-test-helpers');
const {readInput, writeInput, withInputProbe, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('str-len', 'string', async (page, owner, open) => {
  const refinement = (await getEntities(page, 'non-blank-text')).fns.find(row => row.name === 'non-blank-text');
  assert.ok(refinement?.id);
  const seed = await writeInput(page, {action: 'bind', 'fn-id': owner, path: ['string'], value: 'hello'});
  await open();
  const configure = page.getByRole('button', {name: 'Constraints string', exact: true});
  const row = page.locator('.structured-bound-row').filter({has: configure});
  assert.equal(await row.locator('.structured-bound-value').textContent(), '"hello"');
  assert.match(await row.innerText(), /\btext\b/i);
  assert.ok(await configure.isEnabled(), 'type editing has a separate actionable control');
  await configure.press('Enter');
  const dialog = page.getByRole('dialog', {name: 'Constraints for string', exact: true});
  const select = dialog.getByRole('combobox', {name: 'Input type constraint'});
  assert.equal(await select.inputValue(), '');
  await select.locator('option[value="non-blank-text"]').waitFor({state: 'attached'});
  const options = await select.locator('option').evaluateAll(nodes => nodes.map(node => node.value));
  assert.ok(options.includes('text') && !options.includes('int') && !options.includes('any'));
  await select.selectOption('non-blank-text');
  assert.ok(await dialog.getByRole('button', {name: 'Save', exact: true}).isEnabled());
  const {command} = await submitInputDialog(page, dialog, 'Save', owner, 'configure');
  assert.deepEqual(command.path, ['string']);
  assert.equal(command.policy['type-override-fn-id'], refinement.id);
  const saved = await readInput(page, owner);
  const policy = saved.policies.find(entry => entry.path.length === 1 && entry.path[0] === 'string');
  assert.equal(policy?.policy['type-override-fn-id'], refinement.id);
  const binding = saved.occupied.find(item => item['binding-id'] === seed['binding-id']);
  assert.equal(binding?.['edit-value'], 'hello');
}).catch(error => {
  console.error('edit-arg-type failed:', error);
  process.exitCode = 1;
});
