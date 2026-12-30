'use strict';

const assert = require('node:assert/strict');
const {api} = require('./edit-test-helpers');
const {readInput, writeInput, withInputProbe} = require('./structured-input-helpers');

// Invalid drafts are not persisted. Only committed diagnostics belong to the lens.
withInputProbe('http-server', 'port', async (page, owner, open) => {
  const bind = {action: 'bind', 'fn-id': owner, path: ['port']};
  const invalid = await api(page, 'POST', '/api/structured-input/preview', {...bind, value: 'wrong'});
  assert.equal(invalid.status, 422);
  const refusal = JSON.parse(invalid.body);
  assert.ok(!refusal.ok && !refusal.committed && !refusal['expected-state']);
  const before = await readInput(page, owner);
  assert.ok(!before.occupied.some(field => field.path[0] === 'port'));
  await open();
  const problems = () => page.evaluate(id => {
    const row = lookups.fnMap.get(id);
    if (!row) throw new Error('Missing selected function');
    return {
      count: row['type-error-count'] || 0,
      marked: fnProblemSet(row).has('type-errors'),
      badge: !!document.querySelector('.node-overlay[data-original-fn-id="' + id + '"] .type-error-badge'),
    };
  }, owner);
  const clean = {count: 0, marked: false, badge: false};
  assert.deepEqual(await problems(), clean);
  const lens = page.locator('#kind-filters .kind-toggle[data-kind="type-errors"]');
  await lens.click();
  // The selected row always remains visible. Exercise the same projection
  // on a non-selected row with and without a server diagnostic.
  const projected = await page.evaluate(id => {
    const row = {...lookups.fnMap.get(id), id: crypto.randomUUID()};
    const diagnostic = {...row, 'type-error-count': 1};
    return [fnKindVisible(row), fnKindVisible(diagnostic), fnProblemSet(diagnostic).has('type-errors')];
  }, owner);
  assert.deepEqual(projected, [false, true, true]);
  await lens.click();
  const receipt = await writeInput(page, {...bind, value: 8080});
  await open();
  assert.deepEqual(await problems(), clean);
  const saved = await readInput(page, owner);
  assert.equal(saved.occupied.find(field => field['binding-id'] === receipt['binding-id'])?.['edit-value'], 8080);
}).catch(error => {
  console.error('edit-type-errors-lens failed:', error);
  process.exitCode = 1;
});
