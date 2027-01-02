// Exercise an installed assertion and inspect the graph through the editor.
const {chromium} = require('playwright');
const {assert, newContext} = require('./edit-test-helpers');
const {
  closeTourBrowser, waitTourTitle, clickTourButton, filterAndSelect, tourWhere,
  waitTourClosed,
} = require('./tutorial-tour-helpers');


(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-ux-trace.test — lesson 18');
  let failed = false;
  try {
    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
    await page.goto(BASE + '/?tutorial=18');
    await waitTourTitle(page, 'What actually ran?', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 18 Next');
    await waitTourTitle(page, 'Find a real test', 150000);
    const example = 'add-sums-every-number';
    await filterAndSelect(page, example, example);
    await waitTourTitle(page, 'Run it with a trace', 150000);
    const card = page.locator('.node-overlay[data-fn-name="add-sums-every-number"]');
    await card.locator('.ancestor-line[data-level="0"] .fn-run-trigger').click();
    const options = page.locator('.execute-popover.visible .execute-options');
    assert(!(await options.evaluate(element => element.open)), 'Run options start collapsed');
    await options.locator('summary').click();
    await page.check('.execute-popover.visible .execute-persist-checkbox');
    await page.check('.execute-popover.visible .execute-trace-checkbox');
    await page.click('.execute-popover.visible .execute-run-btn');
    await waitTourTitle(page, 'Draw the timing path', 150000);
    await page.click('.execute-show-path-btn');
    assert(await page.locator('.path-trace-badge').count() > 0, 'timing path has actual call badges');
    assert(await page.locator('.path-value-badge').count() === 0, 'without capture there are no value badges');
    await waitTourTitle(page, 'Open the call tree', 150000);
    await page.keyboard.press('Escape');
    const treeButton = page.locator('#gd-insp-runs [data-latest-run] .execute-history-tree-btn');
    const saved = await page.locator('body').getAttribute('data-gd-persisted-run');
    assert(saved && await treeButton.getAttribute('data-execution-id') === saved,
      'the highlighted tree belongs to the run just saved');
    assert(await treeButton.evaluate(button => {
      const row = button.closest('.execute-history-row').getBoundingClientRect();
      const bounds = button.getBoundingClientRect();
      return bounds.left >= Math.max(0, row.left) && bounds.right <= Math.min(innerWidth, row.right);
    }), 'the tree action fits inside the inspector without horizontal scrolling');
    await treeButton.click();
    await waitTourTitle(page, 'Read the tree', 150000);
    const tree = await page.evaluate(() => ({
      rows: Array.from(document.querySelectorAll('.trace-view-panel .trace-row'))
        .map((r) => r.textContent.replace(/\s+/g, ' ').trim().slice(0, 60)),
      values: Array.from(document.querySelectorAll('.trace-view-panel .trace-value'))
        .map((v) => v.textContent.replace(/\s+/g, ' ').trim().slice(0, 40)),
    }));
    assert(tree.rows.length >= 2 && tree.rows[0].includes(example), 'the tree starts at the installed test');
    await page.keyboard.press('Escape');
    assert(await clickTourButton(page, 'Next'), 'read the tree');
    await waitTourTitle(page, 'Find str-upper', 150000);
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'Run with captured values', 150000);
    const upper = page.locator('.node-overlay[data-fn-name="str-upper"]');
    await upper.locator('.ancestor-line[data-level="0"] .fn-run-trigger').click();
    await page.getByRole('form', {name: 'Run function'}).getByLabel('string', {exact: true}).fill('hello');
    if (!await options.evaluate(element => element.open)) await options.locator('summary').press('Enter');
    await page.check('.execute-popover.visible .execute-trace-checkbox');
    await page.click('.execute-popover.visible .execute-capture-values-checkbox');
    assert(await page.evaluate(() =>
      document.querySelector('.execute-popover.visible .execute-capture-values-checkbox').checked),
      'capture values stays ticked after the confirm');
    await page.evaluate(() => document.querySelector('.execute-run-btn').click());
    await waitTourTitle(page, 'Draw the path', 150000);
    await page.waitForSelector('.execute-show-path-btn', {timeout: 60000});
    await page.evaluate(() => document.querySelector('.execute-show-path-btn').click());
    await waitTourTitle(page, 'Read the path', 150000);
    assert(await upper.evaluate(node => node.classList.contains('path-highlighted')),
      'the executed function is highlighted');
    assert(await clickTourButton(page, 'Next'), 'read the path');
    await waitTourTitle(page, 'Open a captured value', 150000);
    const captured = upper.locator('.path-value-badge');
    await captured.focus();
    await page.keyboard.press('Enter');
    await page.waitForSelector('.path-value-popover-body');
    assert((await page.locator('.path-value-popover-body').textContent()).includes('HELLO'),
      'the captured result contains HELLO');
    await waitTourTitle(page, "That's debugging in place", 150000);
    assert(await clickTourButton(page, 'Finish'), 'lesson 18 Finish');
    await waitTourClosed(page, 30000);
    console.log('  lesson 18: walked');

  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      console.error('  recent trail at failure:', await page.evaluate(() => ({
        stored: localStorage.getItem('graphden.recentFns'),
        rootId: window.gdEditorRoot?.rootId(),
        selected: typeof selectedFnId === 'undefined' ? null : selectedFnId,
        search: typeof searchFilter === 'undefined' ? null : searchFilter,
        recentHost: (() => {
          const host = document.getElementById('gd-recent-fns');
          return host ? {hidden: host.hidden, rows: host.querySelectorAll('.gd-recent-row').length,
            text: host.textContent.slice(0, 160)} : null;
        })(),
      })));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-ux-trace.test-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-ux-trace.test-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    await closeTourBrowser(browser, page, failed);
  }
  if (!failed) console.log('PASS');
  process.exit(failed ? 1 : 0);
})();
