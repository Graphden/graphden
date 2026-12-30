'use strict';

const assert = require('node:assert/strict');
const {api} = require('./edit-test-helpers');
const {readInput, writeInput, withInputProbe, withInputChild, submitInputDialog} = require('./structured-input-helpers');

withInputProbe('subs', 'end', async (page, owner, open) => {
  await open();
  const configure = page.getByRole('button', {name: 'Constraints end', exact: true});
  const dialog = page.getByRole('dialog', {name: 'Constraints for end', exact: true});
  const seal = dialog.getByLabel('Seal against descendants');
  const required = dialog.getByLabel('Require this input');
  const policy = async () => (await readInput(page, owner)).policies?.find(row => row.path.length === 1 && row.path[0] === 'end')?.policy || {};
  const sealed = {terminal: true, required: true};
  await configure.click();
  assert.equal(await seal.isChecked(), false);
  assert.equal(await required.isChecked(), false);
  await seal.check();
  await required.check();
  const saved = await submitInputDialog(page, dialog, 'Save', owner, 'configure');
  assert.deepEqual(saved.command.path, ['end']);
  assert.deepEqual(saved.command.policy, sealed);
  assert.deepEqual(await policy(), sealed);
  assert.equal((await readInput(page, owner)).occupied.length, 0, 'a constraint supplies no literal');

  await withInputChild(page, owner, async child => {
    const bind = {action: 'bind', 'fn-id': child, path: ['end'], value: 3};
    const rejected = await api(page, 'POST', '/api/structured-input/preview', bind);
    assert.equal(rejected.status, 422);
    const refusal = JSON.parse(rejected.body);
    assert.ok(!refusal.ok && !refusal.committed && !refusal['expected-state']);
    assert.equal((await readInput(page, child)).occupied.length, 0);
    const start = await writeInput(page, {...bind, path: ['start'], value: 0});
    assert.ok(start.committed, 'the seal does not affect a sibling input');

    await open();
    await configure.click();
    assert.ok(await seal.isChecked() && await required.isChecked());
    await seal.uncheck();
    await required.uncheck();
    const reset = await submitInputDialog(page, dialog, 'Save', owner, 'configure');
    assert.deepEqual(reset.command.previous, sealed);
    assert.deepEqual(reset.command.policy, {});
    assert.deepEqual(await policy(), {});
    const end = await writeInput(page, bind);
    const view = await readInput(page, child);
    for (const [receipt, literal] of [[start, 0], [end, 3]]) {
      const field = view.occupied.find(item => item['binding-id'] === receipt['binding-id']);
      assert.equal(field['edit-value'], literal);
      assert.equal(field['version-id'], receipt['version-id']);
    }
  });
}).catch(error => {
  console.error('edit-seals failed:', error);
  process.exitCode = 1;
});
