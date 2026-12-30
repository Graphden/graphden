// Lessons 10, 11, 13 — components, the escape hatch, recursion
//
// Part of the interactive-tutorial drift guard: walks every step of its
// lessons by doing the real UI actions, so a renamed class or a changed
// flow fails HERE, not on a visitor. The lessons are split across files
// because the runner caps one file at 5 minutes — see
// tutorial-tour-helpers.js.
//
// Run from this directory:  node edit-tutorial-tour-compose.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext, api} = require('./edit-test-helpers');
const {
  hardCleanup, closeTourBrowser, waitTourTitle, clickTourButton, filterAndSelect,
  extendViaRowActions, changeTourInput, runSavedInputs, finishAndDelete,
  tourWhere, clickTourAdvance, waitTourClosed,
} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  // Lesson 08's "remove this binding" step fires a native confirm().
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-compose — lessons 10 / 11 / 13');
  let failed = false;
  try {
    await hardCleanup(page);
    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
    // ---------- Lesson 10 — components (data and function references) ------
    await page.goto(BASE + '/?tutorial=10');
    await waitTourTitle(page, 'A page is a function', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 10 Next');
    await waitTourTitle(page, 'Find button');
    await filterAndSelect(page, 'button', 'button');
    await waitTourTitle(page, 'Make it yours', 150000);
    await extendViaRowActions(page, 'tutorial-button', 'button');
    await waitTourTitle(page, 'Give it a label', 150000);
    await changeTourInput(page, 'tutorial-button', 'label', 'Bind', 'Run');
    await waitTourTitle(page, 'Style it', 150000);
    await changeTourInput(page, 'tutorial-button', 'attrs', 'Bind', {class: 'primary'});
    await waitTourTitle(page, 'Run the button', 150000);
    const button = ['button', {class: 'primary'}, 'Run'];
    await runSavedInputs(page, 'tutorial-button', button);
    await waitTourTitle(page, 'A real button', 150000);
    const preview = page.locator('iframe.execute-result-component-preview');
    await preview.waitFor({timeout: 60000});
    const doc = await preview.getAttribute('srcdoc');
    assert(/rel="stylesheet"/.test(doc) && /<button[^>]*>Run<\/button>/.test(doc),
      'the styled preview contains the saved button');
    assert(await clickTourButton(page, 'Next'), 'lesson 10 button Next');
    await waitTourTitle(page, 'Find a wrapper');
    await filterAndSelect(page, 'wrap-element', 'wrap-element');
    await waitTourTitle(page, 'Extend the wrapper', 150000);
    await extendViaRowActions(page, 'tutorial-section', 'wrap-element');
    await waitTourTitle(page, 'Name the tag', 150000);
    await changeTourInput(page, 'tutorial-section', 'tag', 'Bind', 'section');
    await waitTourTitle(page, 'Put your button inside', 150000);
    const inputs = page.locator('.node-overlay[data-fn-name="tutorial-section"]')
      .getByRole('button', {name: 'Structured inputs', exact: true});
    if (await inputs.getAttribute('aria-expanded') !== 'true') await inputs.press('Enter');
    await page.getByRole('button', {name: 'Bind content', exact: true, disabled: false}).press('Enter');
    const dialog = page.getByRole('dialog', {name: 'Bind content', exact: true});
    await dialog.getByRole('button', {name: 'Choose function'}).press('Enter');
    await page.getByPlaceholder('Filter fns…').fill('tutorial-button');
    await page.locator('.fn-picker-row', {hasText: 'tutorial-button'}).click();
    const [response] = await Promise.all([
      page.waitForResponse(r => new URL(r.url()).pathname === '/api/structured-input/apply'
        && r.request().method() === 'POST', {timeout: 150000}),
      dialog.getByRole('button', {name: 'Bind', exact: true}).click(),
    ]);
    assert(response.request().postDataJSON()['ref-fn-id'] && (await response.json()).committed,
      'the section stores a reference to the button');
    await waitTourTitle(page, 'Run the section', 150000);
    await runSavedInputs(page, 'tutorial-section', ['section', {}, button]);
    await waitTourTitle(page, 'Nested components', 150000);
    await finishAndDelete(page);
    console.log('  lesson 10: walked + cleaned');

    // ---------- Lesson 11 — the escape hatch (script source) --------
    await page.goto(BASE + '/?tutorial=11');
    await waitTourTitle(page, 'When no component fits', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 11 Next');
    await waitTourTitle(page, 'Find custom-script');
    await filterAndSelect(page, 'custom-script', 'custom-script');
    await waitTourTitle(page, 'Extend it', 150000);
    await extendViaRowActions(page, 'tutorial-source', 'custom-script');
    await waitTourTitle(page, 'Write some JavaScript', 150000);
    const code = "document.title = 'Graphden';";
    await changeTourInput(page, 'tutorial-source', 'body', 'Bind', code);
    await waitTourTitle(page, 'Run it', 150000);
    await runSavedInputs(page, 'tutorial-source', code);
    await waitTourTitle(page, 'Source, not a preview', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 11 source Next');
    await waitTourTitle(page, 'Know what you gave up', 150000);
    await finishAndDelete(page);
    console.log('  lesson 11: walked + cleaned');

    // ---------- Lesson 13 — recursion (a READING tour) ----------
    // The only lesson that asks the reader to READ a fn rather than build
    // one: `:fix` needs ~7 fn-defs, which is a written lesson, not twenty
    // steps of clicking. What the tour must prove is that the fn it points
    // at is really there and really recursive — a renamed step or a
    // re-parented `:branch-chain` would leave the lesson describing a graph
    // that no longer exists.
    await page.goto(BASE + '/?tutorial=13');
    await waitTourTitle(page, 'Loops, where cycles are forbidden', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 13 opening Next');
    await waitTourTitle(page, 'Find a real one', 30000);
    await filterAndSelect(page, 'branch-chain', 'branch-chain');
    await waitTourTitle(page, 'Its parent is :fix', 150000);

    const shape = await api(page, 'GET',
      '/api/graph/entities?scope=search&q=branch-chain');
    const chain = (shape.fns || []).find((f) => f.name === 'branch-chain');
    assert(chain, 'the lesson\'s example fn exists');
    const sub = await api(page, 'GET',
      '/api/graph/entities?scope=subtree&root-id=' + chain.id);
    const byId = new Map((sub.fns || []).map((f) => [f.id, f]));
    const parents = (chain['parent-ids'] || []).map((id) => byId.get(id)?.name);
    assert(parents.includes('fix'),
      'branch-chain still inherits :fix (parents: ' + parents.join(', ') + ')');
    const names = (sub.fns || []).map((f) => f.name);
    assert(names.includes('_branch-chain-step'),
      'its step fn is still in the closure');
    assert(names.includes('_branch-chain-recurse'),
      'and so is the arm that invokes :self — the recursion the lesson reads');

    for (let i = 0; i < 5; i++) {
      assert(await clickTourAdvance(page, 'Next'), 'lesson 13 Next #' + (i + 1));
    }
    await waitTourTitle(page, "That's recursion", 30000);
    assert(await clickTourButton(page, 'Finish'), 'lesson 13 Finish');
    await waitTourClosed(page, 30000);
    console.log('  lesson 13: walked (reading tour — :fix, its step, its :self arm)');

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
