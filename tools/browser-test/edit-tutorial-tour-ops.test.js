// Lesson 16 — effects and explicit secret forms
//
// Part of the interactive-tutorial drift guard: walks every step of its
// lessons by doing the real UI actions, so a renamed class or a changed
// flow fails HERE, not on a visitor. The lessons are split across files
// because the runner caps one file at 5 minutes — see
// tutorial-tour-helpers.js.
//
// Run from this directory:  node edit-tutorial-tour-ops.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext, api} = require('./edit-test-helpers');
const {
  closeTourBrowser, waitTourTitle, clickTourButton, filterAndSelect, waitTourClosed, tourWhere,
} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-ops — lesson 16');
  let failed = false;
  try {
    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
    // ---------- Lesson 16 — effects (chip, ack gate, run) ----------
    await page.goto(BASE + '/?tutorial=16');
    await waitTourTitle(page, 'Effects are declared, then they spread', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 16 Next');
    await waitTourTitle(page, 'Find the clock');
    await filterAndSelect(page, 'current-time-ms', 'current-time-ms');
    await waitTourTitle(page, 'Read the effect chip', 150000);
    // The step's title lands as soon as the fn is SELECTED; the Inspector
    // Overview (the step's target — the card's strip is hidden on compact
    // cards, and its chips sit in the DOM unseen) paints a beat later.
    await page.waitForSelector('.gd-insp-effects .effects-chip', {timeout: 60000});
    const effChip = await page.evaluate(
      () => document.querySelector('.gd-insp-effects .effects-chip')?.className);
    assert(/effects-chip-time/.test(effChip || ''),
      'the clock carries a :time effect chip (got: ' + effChip + ')');
    assert(await clickTourButton(page, 'Next'), 'lesson 16 chip Next');
    await waitTourTitle(page, 'Open Run');
    await page.locator('.node-overlay[data-fn-name="current-time-ms"] .ancestor-line[data-level="0"] .fn-run-trigger').click();
    await waitTourTitle(page, 'Acknowledge, then run', 150000);
    const run = page.getByRole('form', {name: 'Run function'}).getByRole('button', {name: 'Run', exact: true});
    assert(await run.isDisabled(), 'effects require acknowledgement');
    await page.locator('.execute-popover.visible .execute-confirm-checkbox').check();
    await run.press('Enter');
    await waitTourTitle(page, 'The value — or the refusal', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 16 look-step Next');
    await waitTourTitle(page, 'Two gates, one vocabulary', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 16 gates Next');
    await waitTourTitle(page, 'Where a secret goes', 150000);
    await filterAndSelect(page, 'sql-exec', 'sql-exec');
    await waitTourTitle(page, 'Secrets ride the same rails', 150000);
    assert(await page.evaluate(() => {
      const field = window.gdStructuredInputFor(selectedFnId)?.fields?.find(row => row.name === 'password');
      return !field?.['bind-path'] && !document.querySelector('[aria-label="Bind password"]');
    }), 'no ordinary password binding in the public input form');
    assert(await clickTourButton(page, 'Finish'), 'lesson 16 Finish');
    await waitTourClosed(page, 30000);
    console.log('  lesson 16: walked');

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
