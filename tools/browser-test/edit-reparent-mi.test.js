'use strict';

// Removing a parent must reopen a field supplied only by that parent.
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');
const {BASE, newContext, getEntities, nodeApi} = require('./edit-test-helpers');
const {readInput, withInputChild, writeInput} = require('./structured-input-helpers');

async function removeParent(page, owner, target, kept, removed) {
  const before = await readInput(page, owner);
  assert.ok(!before.fields.some(field => field.name === 'value'), 'the second parent supplies value');
  await page.goto(BASE + '/#fn:' + owner);
  const row = page.locator('.node-overlay[data-fn-name="' + target.name + '"] .ancestor-line[data-level="1"]');
  await row.waitFor();
  for (const parent of [kept, removed]) assert.ok((await row.innerText()).includes(parent.name));
  const cell = row.locator(':scope > span').filter({hasText: removed.name});
  await cell.locator('button.more-actions-trigger').click();
  const action = page.locator('.row-actions-popover [data-action="remove-mi-parent"]');
  const [applied] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/api/inheritance/apply'),
    action.click(),
  ]);
  assert.equal(applied.status(), 200);
  const after = await getEntities(page, owner);
  assert.deepEqual(after.fns.find(fn => fn.id === owner)['parent-ids'], [kept.id]);
  const input = await readInput(page, owner);
  assert.deepEqual(input.fields.map(field => field.name), ['value']);
  assert.deepEqual(input.occupied, []);
  assert.equal((await readInput(page, removed.id)).occupied.length, 1, 'the donor was not edited');
  await page.goto('about:blank');
}

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', dialog => dialog.accept());
  try {
    const base = async name => (await getEntities(page, name)).fns
      .find(row => row.name === name && !row['parent-ids']?.length);
    const constant = await base('const');
    const add = await base('add');
    assert.ok(constant && add);
    const rejected = await nodeApi('POST', '/api/entities/fn', new URLSearchParams({
      name: 'reparent-disjoint-' + randomUUID(), 'parent-ids': [constant.id, add.id].join(','),
    }).toString());
    await rejected.text();
    assert.equal(rejected.status, 403, 'unrelated implementation roots cannot be combined');
    await withInputChild(page, constant.id, async (left, kept) => {
      await withInputChild(page, constant.id, async (right, removed) => {
        await writeInput(page, {action: 'bind', 'fn-id': right, path: ['value'], value: 42});
        await withInputChild(page, [left, right], (owner, target) =>
          removeParent(page, owner, target, kept, removed));
      });
    });
    console.log('PASS removing one parent reopens its inherited input and preserves both donors');
  } finally {
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
