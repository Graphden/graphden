// Exercise an installed assertion and inspect the graph through the editor.
const {chromium} = require('playwright');
const {assert, newContext} = require('./edit-test-helpers');
const {
  closeTourBrowser, waitTourTitle, clickTourButton, filterAndSelect, tourWhere,
  hardCleanup, extendViaRowActions, changeTourInput, runSavedInputs, finishAndDelete,
} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-tests — Lesson 17: graph-backed test verdicts in the interactive tutorial.');
  let failed = false;
  try {
    await hardCleanup(page);
    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
    await page.goto(BASE + '/?tutorial=17');
    await waitTourTitle(page, 'A test is just a fn', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 17 Next');
    await waitTourTitle(page, 'Find a real test', 150000);
    const example = 'add-sums-every-number';
    await filterAndSelect(page, example, example);
    await waitTourTitle(page, 'Run the assertion', 150000);
    assert(await page.evaluate(() => {
      const row = graphData.fns.find(fn => fn.id === selectedFnId);
      return row['parent-ids'].some(id => graphData.fns.some(fn => fn.id === id && fn.name === 'assert-eq'));
    }), 'the installed example is an assertion');
    await runSavedInputs(page, example, 10);
    await waitTourTitle(page, 'Actual and expected', 150000);
    assert(await clickTourButton(page, 'Next'), 'build a second sum');
    await waitTourTitle(page, 'Something to test', 150000);
    await filterAndSelect(page, 'add', 'add');
    await waitTourTitle(page, 'Extend it', 150000);
    await extendViaRowActions(page, 'tutorial-sum', 'add');
    await waitTourTitle(page, 'Supply all four numbers', 150000);
    await changeTourInput(page, 'tutorial-sum', 'nums', 'Bind', [1, 2, 3, 4]);
    await waitTourTitle(page, 'Compare the sum', 150000);
    await runSavedInputs(page, 'tutorial-sum', 10);
    await waitTourTitle(page, 'Tests are graph, too', 150000);
    await finishAndDelete(page, 150000);
    console.log('  lesson 17: walked + cleaned');

  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-tests-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-tests-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    await closeTourBrowser(browser, page, failed);
  }
  if (!failed) console.log('PASS');
  process.exit(failed ? 1 : 0);
})();
