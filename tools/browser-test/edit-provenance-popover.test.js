'use strict';

const assert = require('node:assert/strict');
const {getEntities} = require('./edit-test-helpers');
const {readInput, writeInput, withInputProbe} = require('./structured-input-helpers');

// A free input can expose where its type was narrowed before any value is bound.
withInputProbe('str-len', 'string', async (page, owner, open) => {
  const refinement = (await getEntities(page, 'non-blank-text')).fns.find(row => row.name === 'non-blank-text');
  assert.ok(refinement?.id);
  await writeInput(page, {action: 'configure', 'fn-id': owner, path: ['string'], previous: {},
    policy: {'type-override-fn-id': refinement.id}});
  const view = await readInput(page, owner);
  const field = view.fields.find(item => item.name === 'string');
  const parent = field['type-origin']?.['parent-id'];
  assert.ok(parent && parent !== owner, 'the inherited declaration has an identifiable source');
  await open();
  const panel = page.locator('.type-inline-host[data-structured-inputs]:visible');
  const badge = panel.locator('.arg-type-provenance');
  await badge.waitFor();
  assert.equal(await badge.getAttribute('aria-expanded'), 'false');
  assert.equal(await badge.getAttribute('aria-haspopup'), 'dialog');
  assert.match(await badge.getAttribute('aria-label'), /narrowed/i);
  await badge.click();
  const popover = page.locator('.provenance-popover.visible');
  await popover.waitFor();
  assert.match(await popover.getAttribute('aria-label'), /narrowing/i);
  assert.equal(await badge.getAttribute('aria-expanded'), 'true');
  assert.match(await popover.locator('[aria-current=true]').innerText(), /non-blank-text/);
  const link = popover.getByRole('link', {name: 'str-len', exact: true});
  assert.equal(await link.getAttribute('data-fn-id'), parent);
  assert.match(await link.locator('..').innerText(), /\btext\b/);
  await page.keyboard.press('Escape');
  await popover.waitFor({state: 'hidden'});
  assert.ok(await panel.isVisible(), 'first Escape keeps the input panel open');
  assert.equal(await badge.getAttribute('aria-expanded'), 'false');
  assert.ok(await badge.evaluate(el => el === document.activeElement));
  await page.keyboard.press('Escape');
  await panel.waitFor({state: 'hidden'});
}).catch(error => {
  console.error('edit-provenance-popover failed:', error);
  process.exitCode = 1;
});
