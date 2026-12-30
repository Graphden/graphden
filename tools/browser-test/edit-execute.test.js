// Execute popover smoke — opens the ▶ popover on :add, fills the
// nums textarea, clicks Run, asserts the inline result is 6. Then
// re-runs with persist?=true and verifies the History panel surfaces
// the persisted row.
//
// Run from this directory:  node edit-execute.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext} = require('./edit-test-helpers');


const {openRowActionsFor} = require('./tutorial-tour-helpers');
const nums = '.execute-popover.visible .execute-popover-body textarea.arg-value-edit-input';

async function openExecutePopoverFor(page, fnNameHash) {
  await page.goto('about:blank');
  await page.goto((process.env.GRAPHDEN_URL || 'http://localhost:9002') + '/#' + fnNameHash);
  await page.waitForFunction(() => graphReady() && gdGraphEditsReady() && !graph.animating,
    null, {timeout: 30000});
  await openRowActionsFor(page, 'add', 30000, {root: true});
  await page.locator('.row-actions-popover [data-action="run-fn"]').click();
  await page.locator(nums).waitFor({state: 'visible'});
}

async function fillNumsAndRun(page, jsonText, persistFlag) {
  await page.locator(nums).fill(jsonText);
  const options = page.locator('.execute-popover.visible details.execute-options');
  const persist = options.locator('.execute-persist-checkbox');
  if (await persist.isChecked() !== persistFlag) {
    if (!await persist.isVisible()) await options.locator('summary').click();
    await persist.setChecked(persistFlag);
  }
  await page.locator('.execute-popover.visible .execute-run-btn').click();
}

async function readResult(page) {
  // Wait until either the scalar result OR the error pane mounts.
  await page.waitForFunction(
    () => {
      const p = document.querySelector('.execute-popover.visible');
      return p && (!!p.querySelector('.execute-result-scalar')
                   || !!p.querySelector('.execute-error-pane'));
    },
    null,
    {timeout: 10000, polling: 100});
  return await page.evaluate(() => {
    const popover = document.querySelector('.execute-popover.visible');
    if (!popover) return { ok: false };
    const scalar = popover.querySelector('.execute-result-scalar');
    const err = popover.querySelector('.execute-error-pane');
    return {
      ok: true,
      scalarText: scalar?.textContent,
      errorText: err?.querySelector('.execute-error-head')?.textContent,
    };
  });
}


(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  console.log('edit-execute — ▶ popover, fill args, Run, History panel');
  try {
    // === Phase A: inline run (no persist) ===
    await openExecutePopoverFor(page, 'core.arithmetic/add');
    const titleA = await page.locator('.execute-popover-title').textContent();
    assert(titleA.includes(':add'),
           'popover title reads "Run :add" (got ' + titleA + ')');
    assert(await page.locator(nums).count() === 1, 'one numeric sequence input');
    const format = page.locator('.execute-popover.visible .execute-popover-body select[aria-label^="Value format"]');
    await page.waitForFunction(() => document.activeElement?.matches(
      '.execute-popover.visible .execute-popover-body select[aria-label^="Value format"]'), null, {timeout: 3000});
    await format.press('Tab');
    await page.waitForFunction(selector => document.activeElement === document.querySelector(selector),
      nums, {timeout: 3000});
    await fillNumsAndRun(page, '[1, 2, 3]', false);
    const resultA = await readResult(page);
    assert(resultA.scalarText === '6',
           '(add [1,2,3]) → 6 rendered as scalar (got '
           + JSON.stringify(resultA) + ')');

    // === Phase B: persist run + history list reveals row ===
    // The run pane lives in the inspector's Runs tab now — nothing to
    // close; re-navigating remounts it fresh.
    await openExecutePopoverFor(page, 'core.arithmetic/add');
    await fillNumsAndRun(page, '[10, 20]', true);
    const resultB = await readResult(page);
    assert(resultB.scalarText === '30',
           '(add [10,20]) with persist? → 30 (got '
           + JSON.stringify(resultB) + ')');

    // History is always mounted below the form in the Runs tab — the
    // run handler refreshes it after the persisted run; wait for the row.
    await page.waitForFunction(
      () => document.querySelectorAll('#gd-insp-runs .execute-history-row').length >= 1,
      null,
      {timeout: 10000, polling: 100});
    const historyState = await page.evaluate(() => {
      const rows = document.querySelectorAll('#gd-insp-runs .execute-history-row');
      return {
        rowCount: rows.length,
        firstStatus: rows[0]?.querySelector('.execute-history-status')?.textContent,
        firstPreview: rows[0]?.querySelector('.execute-history-preview')?.textContent,
        repeatBtnExists: !!rows[0]?.querySelector('.execute-history-repeat-btn'),
      };
    });
    assert(historyState.rowCount >= 1,
           'at least one persisted row in history (got ' + historyState.rowCount + ')');
    assert(historyState.firstStatus === 'succeeded',
           'first row status is succeeded (got ' + historyState.firstStatus + ')');
    assert(historyState.repeatBtnExists, 'Repeat button rendered on history row');

    // === Phase C: Repeat button refills the form with the row's args ===
    await page.locator(nums).fill('');
    await page.locator('#gd-insp-runs .execute-history-row').first()
      .locator('.execute-history-repeat-btn').click();
    await page.waitForFunction(selector => {
      try { return JSON.stringify(JSON.parse(document.querySelector(selector).value)) === '[10,20]'; }
      catch (_) { return false; }
    }, nums, {timeout: 10000});

    // === Phase D: native Enter activation on the Run button ===
    // Textareas keep newline behaviour; a container has no native action.
    // Focus the real Run button and let the browser activate it.
    await fillNumsAndRun(page, '[100, 200]', false);   // baseline result via click
    // Wait for baseline result (300) so we can detect the flip to 15.
    await page.waitForFunction(
      () => {
        const s = document.querySelector(
          '.execute-popover.visible .execute-result-scalar');
        return s?.textContent === '300';
      },
      null,
      {timeout: 10000, polling: 100});
    await page.locator(nums).fill('[7, 8]');
    await page.locator('.execute-popover.visible .execute-run-btn').focus();
    await page.keyboard.press('Enter');
    // Wait for the scalar to flip from baseline 300 to 15.
    await page.waitForFunction(
      () => {
        const s = document.querySelector(
          '.execute-popover.visible .execute-result-scalar');
        return s?.textContent === '15';
      },
      null,
      {timeout: 10000, polling: 100});
    const enterResult = await page.evaluate(() => {
      const scalar = document.querySelector(
        '.execute-popover.visible .execute-result-scalar');
      return scalar?.textContent;
    });
    assert(enterResult === '15',
           'Enter-key triggered Run, (add [7,8]) → 15 rendered (got '
           + JSON.stringify(enterResult) + ')');

    console.log('✓ execute popover smoke verified');
  } catch (e) {
    process.exitCode = 1;
    console.error('✗ test failed:', e.message);
  } finally {
    await browser.close();
  }
})();
