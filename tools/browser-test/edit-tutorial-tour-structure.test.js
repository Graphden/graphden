// Lessons 08, 04, 09 — types, slots and bindings, higher-order functions
//
// Part of the interactive-tutorial drift guard: walks every step of its
// lessons by doing the real UI actions, so a renamed class or a changed
// flow fails HERE, not on a visitor. The lessons are split across files
// because the runner caps one file at 5 minutes — see
// tutorial-tour-helpers.js.
//
// Run from this directory:  node edit-tutorial-tour-structure.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext, api} = require('./edit-test-helpers');
const {
  NS_NAME, FN_NAME, hardCleanup, closeTourBrowser, waitTourTitle, settleTourRing, clickTourButton,
  filterAndSelect, extendViaRowActions, changeTourInput, runSavedInputs,
  createBranchViaChip, switchBranchViaChip, runViaRowActions,
  createRootNamespace, createFnInNamespace, setParentViaStrip,
  runWithEffectAck, finishAndDelete, tourWhere,
  bindOptionalArgChip, appendFnRefViaChip, createRecordType,
  clickTourAdvance, waitTourClosed, appendSeqItemViaEdge, bindSeqAnchorPlaceholder,
  setLambdaParamsViaInspector,
} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  // Lesson 08's "remove this binding" step fires a native confirm().
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-structure — lessons 08 / 04 / 09');
  let failed = false;
  try {
    await hardCleanup(page);
    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
    // ---------- Lesson 08 — types (input constraints and record creation) ----------
    await page.goto(BASE + '/?tutorial=08');
    await waitTourTitle(page, 'Types are fn-rows too', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 08 Next');
    await waitTourTitle(page, 'Find str-len');
    await filterAndSelect(page, 'str-len', 'str-len');
    await waitTourTitle(page, 'Read the chips', 150000);
    // The step rings the :string slot's type chip; under gate load the
    // selected card can land its chips well after the title (gate #6 of
    // 2026-09-22: >20 s), so wait for the chip like a reader would, then
    // let the audit's sampler see the ring before moving on.
    await page.waitForSelector('.arg-type-chip', {timeout: 150000});
    await settleTourRing(page, 20000);
    assert(await clickTourButton(page, 'Next'), 'lesson 08 chips Next');
    await waitTourTitle(page, 'Extend it');
    await extendViaRowActions(page, 'tutorial-typed', 'str-len');
    await waitTourTitle(page, 'Inspect the inherited field', 150000);
    const card = page.locator('.node-overlay[data-fn-name="tutorial-typed"]');
    const inputs = card.getByRole('button', {name: 'Remaining inputs', exact: true});
    if (await inputs.getAttribute('aria-expanded') !== 'true') await inputs.press('Enter');
    await page.getByRole('button', {name: 'Constraints string', exact: true, disabled: false}).press('Enter');
    await waitTourTitle(page, 'Keep the declared type');
    const policy = page.getByRole('dialog', {name: 'Constraints for string'});
    const type = policy.getByRole('combobox', {name: 'Input type constraint'});
    assert(await type.inputValue() === '', 'type constraint defaults to keeping the current type');
    for (const name of ['Require this input', 'Seal against descendants']) {
      assert(await policy.getByRole('checkbox', {name}).isVisible(), name + ' is available');
    }
    await policy.getByRole('button', {name: 'Cancel'}).click();
    await waitTourTitle(page, 'Read the other constraints');
    assert(await clickTourButton(page, 'Next'), 'lesson 08 constraints Next');
    // --- the "author your own type" arc ---
    // The filter still holds `str-len` from earlier in this lesson, and a
    // filtered tree hides every other row — including the namespace the
    // next steps need. Clearing it is a step of its own, ringed on the ×.
    await waitTourTitle(page, 'Clear the filter', 150000);
    await page.evaluate(() => document.querySelector('#search-clear')?.click());
    await waitTourTitle(page, 'Types are things you MAKE, too', 150000);
    // The filter is debounced; the next steps need the unfiltered tree back,
    // so wait for rows beyond the single filtered match to be visible again
    // rather than for 600ms.
    await page.waitForFunction(() => Array.from(
      document.querySelectorAll('#entity-list .entity-item'))
      .filter((e) => !e.hasAttribute('hidden')).length > 1,
    null, {timeout: 30000, polling: 100}).catch(() => {});
    await createRootNamespace(page, NS_NAME).catch(() => {});
    await waitTourTitle(page, 'New type…', 150000);
    await createRecordType(page, NS_NAME, 'tutorial-point',
                           [['x', 'int'], ['y', 'int']]);
    await waitTourTitle(page, 'A type is a fn row', 150000);
    await waitTourTitle(page, "That's the type system", 150000);
    // A type-row is a fn row: no impl, no parents, classified `record`.
    const typeFound = await api(page, 'GET',
      '/api/graph/entities?scope=search&q=tutorial-point');
    const typeFn = (typeFound.fns || []).find((f) => f.name === 'tutorial-point');
    assert(typeFn, 'tutorial-point exists');
    assert((typeFn['parent-ids'] || []).length === 0,
      'a type-row has no parents');
    assert(typeFn.role === 'record',
      'the server classifies it as a record (got: ' + typeFn.role + ')');
    await finishAndDelete(page, 150000);
    console.log('  lesson 08: walked + cleaned');

    // ---------- Lesson 04 — slots and bindings (two children, one slot) ----
    await page.goto(BASE + '/?tutorial=04');
    await waitTourTitle(page, 'One slot, many bindings', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 04 Next');
    await waitTourTitle(page, 'Find str-upper');
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'Make the first child', 150000);
    await extendViaRowActions(page, 'tutorial-a', 'str-upper');
    await waitTourTitle(page, 'Bind the inherited slot', 150000);
    const aBinding = await changeTourInput(page, 'tutorial-a', 'string', 'Bind', 'alpha');
    await waitTourTitle(page, 'Run tutorial-a', 150000);
    await runSavedInputs(page, 'tutorial-a', 'ALPHA');
    await waitTourTitle(page, 'ALPHA', 150000);
    assert(await page.waitForFunction(() => /ALPHA/.test(
      document.querySelector('.execute-result-host')?.textContent || ''), null,
      {timeout: 60000, polling: 200}).then(() => true, () => false),
      'tutorial-a ran and the pane shows ALPHA');
    assert(await clickTourButton(page, 'Next'), 'lesson 04 ALPHA Next');
    await waitTourTitle(page, 'Back to the parent', 150000);
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'Make a second child', 150000);
    await extendViaRowActions(page, 'tutorial-b', 'str-upper');
    await waitTourTitle(page, 'Give it a different value', 150000);
    const bBinding = await changeTourInput(page, 'tutorial-b', 'string', 'Bind', 'beta');
    await waitTourTitle(page, 'Run tutorial-b', 150000);
    await runSavedInputs(page, 'tutorial-b', 'BETA');
    await waitTourTitle(page, 'BETA', 150000);
    assert(await page.waitForFunction(() => /BETA/.test(
      document.querySelector('.execute-result-host')?.textContent || ''), null,
      {timeout: 60000, polling: 200}).then(() => true, () => false),
      'tutorial-b ran and the pane shows BETA');
    assert(await clickTourButton(page, 'Next'), 'lesson 04 BETA Next');
    assert(aBinding && bBinding && aBinding !== bBinding, 'the children own distinct bindings');
    await waitTourTitle(page, 'Change it', 150000);
    const edited = await changeTourInput(page, 'tutorial-b', 'string', 'Edit', 'gamma');
    assert(edited === bBinding, 'editing preserves the binding identity');
    await page.waitForFunction(() => gdGraphEditsReady(), null, {timeout: 150000});
    await runSavedInputs(page, 'tutorial-b', 'GAMMA');
    await waitTourTitle(page, 'Take it away', 150000);
    const removed = await changeTourInput(page, 'tutorial-b', 'string', 'Remove');
    assert(removed === bBinding, 'removed only the second binding');
    await waitTourTitle(page, 'Return to the first child', 150000);
    await filterAndSelect(page, 'tutorial-a', 'tutorial-a');
    await waitTourTitle(page, 'Check the first binding', 150000);
    await runSavedInputs(page, 'tutorial-a', 'ALPHA');
    await waitTourTitle(page, 'One slot, two values', 150000);
    assert(await page.evaluate(id => window.gdStructuredInputFor(selectedFnId)?.occupied
      ?.some(field => field['binding-id'] === id), aBinding), 'the first binding is unchanged');
    await finishAndDelete(page, 150000);
    console.log('  lesson 04: walked + cleaned');

    // ---------- Lesson 09 — higher-order functions ----------
    await page.goto(BASE + '/?tutorial=09');
    await waitTourTitle(page, 'A slot that wants a function', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 09 Next');
    await waitTourTitle(page, 'Find map');
    await filterAndSelect(page, 'map', 'map');
    await waitTourTitle(page, 'Read the two slots', 150000);
    // A reader reads the two chips before moving on — and the step's ring
    // sits on them, so the audit must see them (map's canvas is a big one;
    // under gate load the chips land after the title does).
    await page.waitForSelector('.arg-type-chip', {timeout: 60000});
    // …and let the ring settle on them: the audit records a ring only once
    // it has held a tick, and a Next pressed the instant the chips appear
    // reads as NEVER-RINGED.
    await settleTourRing(page, 10000);
    assert(await clickTourButton(page, 'Next'), 'lesson 09 slots Next');
    await waitTourTitle(page, 'Extend it');
    await extendViaRowActions(page, 'tutorial-map', 'map');
    // Narrowing (2026-09-14): the data goes in FIRST, so the reader can watch
    // :func's chip tighten from (item:'a) to (item:text) before the picker
    // ever opens — and the picker then says so too.
    await waitTourTitle(page, 'The data first', 150000);
    await bindSeqAnchorPlaceholder(page, 'graph');
    await waitTourTitle(page, 'And a second item', 150000);
    await appendSeqItemViaEdge(page, 'den');
    await waitTourTitle(page, 'Watch the other slot', 150000);
    assert(await page.waitForFunction(() => Array.from(document.querySelectorAll('.arg-type-chip'))
      .some((c) => /item:text/.test((c.querySelector(':scope > .gd-canvas-body-host')?.textContent || '').replace(/\s+/g, ''))), null,
      {timeout: 60000, polling: 200}).then(() => true, () => false),
      ':func\'s chip reads (item:text) once :coll holds text');
    assert(await clickTourButton(page, 'Next'), 'lesson 09 chip-step Next');
    await waitTourTitle(page, 'A callable slot offers no literal', 150000);
    // Clicking the callable slot's "+" goes straight to the fn picker —
    // no value form in between. That IS the lesson's claim. :coll is bound,
    // so the one placeholder left is :func's.
    await page.waitForSelector('.placeholder-binder', {timeout: 30000});
    await page.evaluate(() => document.querySelector('.placeholder-binder').click());
    await waitTourTitle(page, 'Narrower already', 150000);
    const pickerState = await page.evaluate(() => {
      const pk = document.querySelector('.fn-picker-popover');
      return {
        expected: pk?.querySelector('.fn-picker-expected')?.textContent.trim(),
        valueForms: document.querySelectorAll('.arg-value-edit-popover').length
      };
    });
    assert(/item:text/.test((pickerState.expected || '').replace(/\s+/g, '')),
      'the picker already expects (item:text) — narrowed by the bound list (got: ' + pickerState.expected + ')');
    assert(pickerState.valueForms === 0,
      'a callable slot offered no literal value form');
    await page.fill('.fn-picker-search', 'str-upper');
    await page.waitForFunction(() => Array.from(document.querySelectorAll('.fn-picker-row-compat'))
      .some((r) => /(^|[./])str-upper$/.test(r.dataset.fnName || '')), null,
      {timeout: 30000, polling: 150});
    await page.evaluate(() => Array.from(document.querySelectorAll('.fn-picker-row-compat'))
      .find((r) => /(^|[./])str-upper$/.test(r.dataset.fnName || '')).click());
    await waitTourTitle(page, 'Run it', 150000);
    await runViaRowActions(page);
    await waitTourTitle(page, 'Once per item', 150000);
    assert(await page.waitForFunction(() => /GRAPH\W+DEN/.test(
      (document.querySelector('.execute-result-host')?.textContent || '').replace(/\s+/g, ' ')), null,
      {timeout: 60000, polling: 200}).then(() => true, () => false),
      'the pane shows ["GRAPH" "DEN"] — str-upper ran once per item');
    assert(await clickTourButton(page, 'Next'), 'lesson 09 look-step Next');
    // A callable of the reader's own + its λ declaration (2026-09-20).
    await waitTourTitle(page, 'A callable of your own', 150000);
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'Extend it', 150000);
    await extendViaRowActions(page, 'tutorial-upper', 'str-upper');
    await waitTourTitle(page, 'Back to the Overview', 150000);
    await page.evaluate(() => document.getElementById('gd-insp-tab-overview').click());
    await waitTourTitle(page, 'Say what a caller fills', 150000);
    await setLambdaParamsViaInspector(page, 'tutorial-upper', ['string']);
    await waitTourTitle(page, "That's a HOF", 150000);
    const upperIdx = await api(page, 'GET', '/api/graph/entities?scope=search&q=tutorial-upper');
    const shout = (upperIdx.fns || []).find((f) => f.name === 'tutorial-upper');
    const shoutRow = shout
      ? ((await api(page, 'GET', '/api/graph/entities?scope=subtree&root-id=' + shout.id)).fns || [])
        .find((f) => f.id === shout.id)
      : null;
    assert(shoutRow && JSON.stringify(shoutRow['lambda-params']) === JSON.stringify(['string']),
      'the fn row carries lambda-params ["string"] (got: ' + JSON.stringify(shoutRow?.['lambda-params']) + ')');
    await finishAndDelete(page);
    console.log('  lesson 09: walked + cleaned (+ λ)');

  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    await closeTourBrowser(browser, page, failed);
  }
  if (!failed) console.log('PASS');
  process.exit(failed ? 1 : 0);
})();
