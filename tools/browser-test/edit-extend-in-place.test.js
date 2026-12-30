'use strict';

const {assert, getEntities, nodeApi} = require('./edit-test-helpers');
const {extendInPlace} = require('./tutorial-tour-helpers');
const {withInputProbe, writeInput, readInput} = require('./structured-input-helpers');

withInputProbe('str-join', 'coll', async (page, owner, open) => {
  const name = 'extended-map-' + require('node:crypto').randomUUID();
  const mapFn = (await getEntities(page, 'map')).fns.find(row => row.name === 'map' && !row['parent-ids']?.length);
  assert(mapFn, 'map is available');
  const seed = await writeInput(page, {action: 'bind', 'fn-id': owner, path: ['coll'], 'ref-fn-id': mapFn.id});
  const reference = async () => (await readInput(page, owner)).occupied
    .find(row => row['binding-id'] === seed['binding-id'])?.['edit-ref']?.id;
  await open();
  const hash = await page.evaluate(() => location.hash);
  let child;
  try {
    await page.waitForFunction(() => gdGraphEditsReady()
      && !!document.querySelector('.node-overlay[data-fn-name="map"] .ancestor-line[data-level="0"] button.more-actions-trigger'));
    const tenantMenu = await page.evaluate(async () => {
      const orig = window.graphdenIsFnOwned;
      window.graphdenIsFnOwned = (fn) => !!fn && !(typeof isPackageOwnedFn === 'function' && isPackageOwnedFn(fn.id));
      try {
        if (typeof invalidateRowActionsCache === 'function') invalidateRowActionsCache();
        const trigger = document.querySelector('.node-overlay[data-fn-name="map"] .ancestor-line[data-level="0"] button.more-actions-trigger');
        trigger.dispatchEvent(new MouseEvent('mousedown', {bubbles: true}));
        for (let i = 0; i < 60; i++) {
          await new Promise((r) => setTimeout(r, 100));
          const pop = document.querySelector('.row-actions-popover');
          if (pop && pop.querySelector('[data-action]')) {
            const actions = [...pop.querySelectorAll('[data-action]')].map((b) => b.dataset.action);
            document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true}));
            return actions;
          }
        }
        return null;
      } finally {
        window.graphdenIsFnOwned = orig;
        if (typeof invalidateRowActionsCache === 'function') invalidateRowActionsCache();
      }
    });
    assert(Array.isArray(tenantMenu), 'the use-site ⋯ opened under a tenant-shaped ownership');
    for (const a of ['extend-fn', 'change-use-site-value', 'remove-use-site-binding']) {
      assert(tenantMenu.includes(a), 'tenant: the package fn\'s use-site ⋯ offers ' + a + ' (got: ' + tenantMenu.join(',') + ')');
    }

    await extendInPlace(page, 'map', name);
    assert(await page.evaluate(() => location.hash) === hash, 'still on the owner canvas');
    const matches = (await getEntities(page, name)).fns.filter(row => row.name === name && row['parent-ids']?.includes(mapFn.id));
    assert(matches.length === 1, 'one child extends the chosen function');
    child = matches[0].id;
    assert(await reference() === child, 'the same input now references the new child');
    const input = await readInput(page, child);
    for (const key of ['func', 'coll']) assert(input.fields.some(field => field.name === key), 'inherits ' + key);
    await page.waitForFunction(() => gdGraphEditsReady());
    assert(await page.evaluate(() => gdUndoLast()) === true, 'undo succeeds');
    assert(await reference() === mapFn.id, 'undo restores the prior reference');
    assert(!(await getEntities(page, name)).fns.some(row => row.id === child), 'undo removes the extension');
    child = null;
  } finally {
    if (child) {
      if (await reference() === child) await writeInput(page, {
        action: 'edit', 'fn-id': owner, 'binding-id': seed['binding-id'], 'ref-fn-id': mapFn.id,
      });
      const deleted = await nodeApi('DELETE', '/api/entities/fn/' + child);
      await deleted.text();
      assert(deleted.ok || deleted.status === 404, 'clean up the exact extension');
    }
  }
}).catch(error => {
  console.error('edit-extend-in-place failed:', error);
  process.exitCode = 1;
});
