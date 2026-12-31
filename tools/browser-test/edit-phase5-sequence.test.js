const {openInputs, readInput, submitInputDialog} = require('./structured-input-helpers');
// Edit a numeric list through the input dialog, then move its owner.
const { chromium } = require('playwright');
const { assert, newContext, api, getEntities, deleteFnByName } =
  require('./edit-test-helpers');

const TEST_NAME = 'test-edit-phase5';

(async () => {
  const { browser, page } = await newContext(chromium, {boot: false});
  console.log('Phase 5 — sequence edits and namespace moves');
  try {
    await deleteFnByName(page, TEST_NAME);

    const ents = await getEntities(page, 'add');
    const add = ents.fns.find(f => f.name === 'add');
    assert(add, 'add baseline resolved');
    await api(page, 'POST', '/api/entities/fn',
              'name=' + TEST_NAME + '&parent-ids=' + add.id);
    const created = (await getEntities(page, TEST_NAME)).fns.find(f => f.name === TEST_NAME);
    assert(created, 'test fn created');

    await page.goto(require('./edit-test-helpers').BASE + '/#fn:' + created.id);
    await openInputs(page, created.id);
    let binding;
    for (const values of [[1], [1, 2], [2]]) {
      const action = binding ? 'edit' : 'bind';
      const verb = binding ? 'Edit' : 'Bind';
      await page.getByRole('button', {name: verb + ' nums', exact: true}).click();
      const dialog = page.getByRole('dialog', {name: verb + ' nums', exact: true});
      const control = dialog.getByRole('textbox', {name: 'Value for nums', exact: true});
      await control.fill(JSON.stringify(values));
      const {receipt} = await submitInputDialog(page, dialog, binding ? 'Save' : 'Bind', created.id, action);
      if (binding) assert(receipt['binding-id'] === binding, 'the edit retains its input identity');
      binding = receipt['binding-id'];
      const input = await readInput(page, created.id);
      const field = input.occupied.find(item => item['binding-id'] === binding);
      assert(field && field['version-id'] === receipt['version-id'], 'exact persisted list version');
      const actual = field['edit-value-format'] === 'tagged'
        ? await page.evaluate(value => GraphdenBrowser.decode(value), field['edit-value']) : field['edit-value'];
      assert(JSON.stringify(actual) === JSON.stringify(values), 'numeric list order and contents persist');
      await page.waitForFunction(({id, version}) => gdGraphEditsReady()
        && gdStructuredInputFor(id)?.occupied?.some(field => field['version-id'] === version),
      {id: created.id, version: receipt['version-id']});
    }

    // 6. namespace-move smoke. The bottom "ns:" strip moved into the
    //    row-actions popover as a clickable `ns` badge — drive the
    //    same code path via `enterNamespaceMoveEditMode` so we don't
    //    depend on hover/popover timing. Verify both the set and the
    //    clear-back-to-root directions.
    const firstNsId = await page.evaluate(() => {
      const ns = (graphData.namespaces || []).find(n => true);
      return ns ? ns.id : null;
    });
    assert(firstNsId, 'at least one namespace exists in graphData');

    // NOTE: fire-and-return — do NOT hold the evaluate open on a promise
    // that resolves only after onPick's PUT completes. Under a loaded
    // executor that PUT can take 20s+, and a page.evaluate promise held
    // open that long dies with a phantom "Execution context was destroyed,
    // most likely because of a navigation" even though CDP shows no
    // navigation, no context-destroyed and no crash (reproduced 3/8 under
    // load, 2026-07-18). The storage poll below is the real confirmation
    // anyway, so the evaluate only needs to *dispatch* the pick.
    const dispatchDeadline = Date.now() + 30000;
    let setDispatched = false;
    while (!setDispatched && Date.now() < dispatchDeadline) {
      setDispatched = await page.evaluate(({ fnId, nsId }) => {
        const fn = typeof lookups !== 'undefined' && lookups?.fnMap?.get(fnId);
        if (!fn) return false;
        const origOpen = openNamespacePicker;
        // Stub the picker so we don't depend on popover anchoring.
        openNamespacePicker = (opts) => {
          origOpen && (openNamespacePicker = origOpen);
          opts.onPick({ id: nsId });
        };
        enterNamespaceMoveEditMode(fn, document.body);
        return true;
      }, { fnId: created.id, nsId: firstNsId });
      if (setDispatched) break;
      await new Promise(r => setTimeout(r, 200));
    }
    assert(setDispatched, 'ns-move (set) dispatched with fn present in lookups');
    // Wait until the fn's namespace-id flips to the picked ns.
    {
      const deadline = Date.now() + 30000;
      let moved = false;
      while (Date.now() < deadline) {
        const ns = (await getEntities(page, created.id)).fns
          .find((f) => f.id === created.id)?.['namespace-id'];
        if (ns === firstNsId) { moved = true; break; }
        await new Promise((r) => setTimeout(r, 200));
      }
      if (!moved) throw new Error('ns-move never settled to ' + firstNsId);
    }

    const movedNs = (await getEntities(page, created.id)).fns.find(f => f.id === created.id)['namespace-id'];
    assert(movedNs === firstNsId, 'fn now has the picked namespace-id');

    // Same shape as the set-direction above — poll-and-dispatch in ONE
    // evaluate, because onPick's success path fired another `initGraph()`
    // rebuild and a separate wait would race it.
    const clearDeadline = Date.now() + 30000;
    let clearDispatched = false;
    while (!clearDispatched && Date.now() < clearDeadline) {
      clearDispatched = await page.evaluate((fnId) => {
        const fn = typeof lookups !== 'undefined' && lookups?.fnMap?.get(fnId);
        if (!fn) return false;
        const origOpen = openNamespacePicker;
        openNamespacePicker = (opts) => {
          origOpen && (openNamespacePicker = origOpen);
          opts.onPick({ id: null });
        };
        enterNamespaceMoveEditMode(fn, document.body);
        return true;
      }, created.id);
      if (clearDispatched) break;
      await new Promise(r => setTimeout(r, 200));
    }
    assert(clearDispatched, 'ns-move (clear) dispatched with fn present in lookups');
    // Wait for the ns to clear back to root (null / undefined).
    {
      const deadline = Date.now() + 30000;
      let cleared = false;
      while (Date.now() < deadline) {
        const ns = (await getEntities(page, created.id)).fns
          .find((f) => f.id === created.id)?.['namespace-id'];
        if (ns === null || ns === undefined) { cleared = true; break; }
        await new Promise((r) => setTimeout(r, 200));
      }
      if (!cleared) throw new Error('ns never cleared back to root');
    }

    const backToRoot = (await getEntities(page, created.id)).fns.find(f => f.id === created.id)['namespace-id'];
    assert(backToRoot === null || backToRoot === undefined, 'ns cleared back to root');
  } finally {
    await deleteFnByName(page, TEST_NAME).catch(() => {});
    await browser.close();
  }
  console.log('Phase 5 — PASS');
})().catch(e => { console.error('Phase 5 — FAIL:', e.message); process.exit(1); });
