const {readInput} = require('./structured-input-helpers');
// Phase 3 — re-parent cascade. Verifies the orphan-delete +
// parent-ids replace + new-arg-create sequence end-to-end.
//
// Drives the new UI flow: per-row `⋯` popover for parent removal,
// then `.reparent-strip` ("set parent…") for picking the replacement.
//
// Run from this directory:  node edit-phase3-reparent.test.js
// Exit code 0 = PASS, 1 = FAIL.

const { chromium } = require('playwright');
const { assert, newContext, api, getEntities, waitFor,
        deleteFnByName } = require('./edit-test-helpers');

const TEST_NAME = 'test-edit-phase3';

(async () => {
  const { browser, page } = await newContext(chromium, {boot: false});
  console.log('Phase 3 — re-parent cascade');
  try {
    await deleteFnByName(page, TEST_NAME);

    const add = (await getEntities(page, 'add')).fns.find(row => row.name === 'add');
    const mul = (await getEntities(page, 'mul')).fns.find(row => row.name === 'mul');
    assert(add && mul && add.id !== mul.id, 'distinct numeric operations');
    async function checkInput(owner, parent) {
      const current = await readInput(page, owner);
      const inherited = await readInput(page, parent);
      assert(current.fields.length === 1 && current.fields[0].name === 'nums', 'one inherited numeric field');
      assert(JSON.stringify(current.fields[0].type) === JSON.stringify(inherited.fields[0].type),
        'field type matches the selected parent');
    }

    // 1. Create test fn (parent=[add]). The :nums slot is inherited
    //    automatically — no explicit "POST inheriting arg" step.
    await api(page, 'POST', '/api/entities/fn',
              'name=' + TEST_NAME + '&parent-ids=' + add.id);
    const created = (await getEntities(page, TEST_NAME)).fns.find(f => f.name === TEST_NAME);
    assert(created, 'test fn created');
    await checkInput(created.id, add.id);

    // 2. Open editor and drive the new UI flow. Confirm dialogs from
    //    `removeParentInline` are auto-accepted.
    page.on('dialog', d => d.accept());
    await page.goto((process.env.GRAPHDEN_URL || 'http://localhost:9002')+'/#' + TEST_NAME);
    await page.waitForFunction(
      () => graphReady()
            && !!document.querySelector('button.more-actions-trigger')
            && !graph.animating,
      null,
      {timeout: 20000, polling: 100});
    // The editor's initial /api/graph/entities load may race against
    // the just-POSTed fn. Force a refresh so `lookups.fnMap` sees it.
    await page.evaluate(() => initGraph());
    await page.waitForFunction(
      () => graphReady()
            && !!document.querySelector('button.more-actions-trigger')
            && !graph.animating,
      null,
      {timeout: 20000, polling: 100});
    // The fn loads lazily now — wait until its subtree is actually in
    // lookups.fnMap before driving removeParentInline against it (which
    // no-ops on an undefined fn / one whose parent-ids aren't loaded).
    await page.waitForFunction(
      (id) => typeof lookups !== 'undefined'
              && (lookups?.fnMap?.get(id)?.['parent-ids'] || []).length > 0,
      created.id,
      {timeout: 20000, polling: 100});

    // 3. Remove parent `add` via the depth-1 row's row-actions popover.
    //    The editor exposes `removeParentInline(fn, parentId)` as the
    //    same entry point the `×` button in the popover calls; driving
    //    it directly is more reliable than synthesising hover/click on
    //    the floating popover that re-anchors with cy.pan / cy.zoom.
    await page.evaluate(({ fnId, parentId }) => {
      const fn = lookups.fnMap.get(fnId);
      return removeParentInline(fn, parentId);
    }, { fnId: created.id, parentId: add.id });

    const droppedParents = await waitFor(async () => {
      const e = await getEntities(page, created.id);
      const f = e.fns.find(x => x.id === created.id);
      return f && (!f['parent-ids'] || f['parent-ids'].length === 0);
    }, 5000);
    assert(droppedParents, 'parent-ids cleared after × click');

    // 4. Set new parent via the "set parent…" strip flow. We drive
    //    `setInitialParentInline` directly (same code path the strip's
    //    onClick uses) so we don't fight the fn-picker popover anchor.
    //    The picker's `onPick` callback runs the cascade — invoke it.
    await page.evaluate(({ fnId, newParentId }) => {
      const fn = lookups.fnMap.get(fnId);
      return _runCascadeWithBusy(fn, [newParentId], 'Setting parent of');
    }, { fnId: created.id, newParentId: mul.id });

    const reparented = await waitFor(async () => {
      const e = await getEntities(page, created.id);
      const f = e.fns.find(x => x.id === created.id);
      return f && JSON.stringify(f['parent-ids']) === JSON.stringify([mul.id]);
    }, 5000);
    assert(reparented, 'parent-ids replaced with [mul]');

    await checkInput(created.id, mul.id);
  } finally {
    await deleteFnByName(page, TEST_NAME).catch(() => {});
    await browser.close();
  }
  console.log('Phase 3 — PASS');
})().catch(e => { console.error('Phase 3 — FAIL:', e.message); process.exit(1); });
