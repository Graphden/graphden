// Lessons 05 and 06 — free arguments and lists
//
// Part of the interactive-tutorial drift guard: walks every step of its
// lessons by doing the real UI actions, so a renamed class or a changed
// flow fails HERE, not on a visitor. Lesson 07 runs in its own file so each
// walkthrough fits the runner timeout.
//
// Run from this directory:  node edit-tutorial-tour-args.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext, api: nodeApi} = require('./edit-test-helpers');
const {
  cleanupRecordedTutorialBranches, waitTourTitle, clickTourButton,
  filterAndSelect, extendViaRowActions,
  finishAndDelete, tourWhere, changeTourInput, runSavedInputs,
} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  // Lesson 08's "remove this binding" step fires a native confirm(); with no
  // handler Playwright auto-dismisses it and the step would never complete.
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-args — lessons 05 / 06');
  let failed = false;
  const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
  const ownedBranches = [];
  let ownedBranch;
  const api = (page, method, path, body, headers) => {
    assert(ownedBranch?.id, 'Node API uses the exact owned fixture branch');
    return nodeApi(page, method, path, body, {...headers, 'X-Graphden-Branch': ownedBranch.id});
  };
  try {
    const name = 'tutorial-args-' + process.pid + '-' + Date.now().toString(36);
    const created = await nodeApi(page, 'POST', '/api/branches', {name, 'base-branch-id': 'main'});
    assert(created.ok === true && created.branch?.id && created.branch.name === name
      && created.branch['base-branch-id'], 'fresh fixture branch has a canonical successful POST receipt');
    ownedBranch = created.branch;
    ownedBranches.push({...ownedBranch, type: 'branch'});
    const lessonUrl = id => BASE + '/?branch=' + encodeURIComponent(ownedBranch.name) + '&tutorial=' + id;
    // ---------- Lesson 05 — free arguments ----------
    await page.goto(lessonUrl('05'));
    await waitTourTitle(page, 'Free args: the template mechanism', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 05 Next');
    await waitTourTitle(page, 'Find str-upper');
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'A free arg becomes a Run field');
    await runSavedInputs(page, 'str-upper', 'ADA', {string: 'Ada'});
    await waitTourTitle(page, 'A string came back', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 05 look-step Next');
    await waitTourTitle(page, 'Pin it in a child', 150000);
    await extendViaRowActions(page, 'tutorial-greeting', 'str-upper');
    await waitTourTitle(page, 'Save a greeting', 150000);
    await changeTourInput(page, 'tutorial-greeting', 'string', 'Bind', 'hello');
    await waitTourTitle(page, 'Bound beats free', 150000);
    await runSavedInputs(page, 'tutorial-greeting', 'HELLO');
    await waitTourTitle(page, 'Return to str-upper', 150000);
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'A second child', 150000);
    await extendViaRowActions(page, 'tutorial-renamed', 'str-upper');
    await waitTourTitle(page, 'Rename it', 150000);
    await changeTourInput(page, 'tutorial-renamed', 'string', 'Rename', 'payload');
    await waitTourTitle(page, 'The new name is the interface', 150000);
    await runSavedInputs(page, 'tutorial-renamed', 'GRACE', {payload: 'Grace'});
    await waitTourTitle(page, 'Templates, specialized', 150000);
    const renamedId = await page.evaluate(() => selectedFnId);
    const renamedRan = await api(page, 'POST', '/api/execute',
      {'fn-id': renamedId, args: {payload: 'Ada'}});
    assert(renamedRan.result === 'ADA', 'the renamed input accepts another caller value');
    await finishAndDelete(page, 150000);
    console.log('  lesson 05: walked + cleaned');

    // ---------- Lesson 06 — bind and edit a list ----------
    await page.goto(lessonUrl('06'));
    await waitTourTitle(page, 'Lists on the card', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 06 Next');
    await waitTourTitle(page, 'Find add');
    await filterAndSelect(page, 'add', 'add');
    await waitTourTitle(page, 'Extend it');
    await extendViaRowActions(page, 'tutorial-base-sum', 'add');
    await waitTourTitle(page, 'Seed the list', 150000);
    const owner = 'tutorial-base-sum';
    const binding = await changeTourInput(page, owner, 'nums', 'Bind', [1, 2]);
    assert(binding, 'nums has a saved binding');
    await waitTourTitle(page, 'Sum the first list', 150000);
    await runSavedInputs(page, owner, 3);
    await waitTourTitle(page, 'Change the order', 150000);
    assert(await changeTourInput(page, owner, 'nums', 'Edit', [2, 0, 1]) === binding,
      'reordering edits the same binding');
    await waitTourTitle(page, 'Add a number', 150000);
    assert(await changeTourInput(page, owner, 'nums', 'Edit', [2, 0, 1, 3], null, [2, 0, 1]) === binding,
      'adding another number edits the same binding');
    await waitTourTitle(page, 'Run it', 150000);
    await runSavedInputs(page, owner, 6);
    await waitTourTitle(page, 'Six', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 06 result Next');
    await waitTourTitle(page, 'Inspect the parent', 150000);
    await filterAndSelect(page, 'add', 'add');
    await waitTourTitle(page, "That's a list", 150000);
    await page.waitForFunction(() => window.gdStructuredInputFor(selectedFnId)?.fields
      ?.some(field => field.name === 'nums' && field.kind === 'input-field'), null, {timeout: 150000});
    await finishAndDelete(page, 150000);
    console.log('  lesson 06: walked + cleaned (bind, reorder, edit, run and inspect parent)');

    console.log('PASS lessons 05 and 06');
  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    try { await cleanupRecordedTutorialBranches(page, ownedBranches); }
    catch (_) { failed = true; console.error('FAIL: exact owned args branch cleanup refused'); }
    await browser.close();
  }
  process.exit(failed ? 1 : 0);
})();
