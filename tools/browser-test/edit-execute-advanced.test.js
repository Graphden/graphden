// Execute popover advanced flows e2e — Cancel during a running
// execution + Repeat from history.
//
// Target fn: :sleep — a single-arg (ms) base-fn honoring Thread.interrupt.
// Picking 5000ms gives a generous window to click Cancel.
//
// Coverage:
//   • run with persist=true → execution row is created
//   • cancel button surfaces during :pending
//   • cancel POST flips the status; polling renders "Cancelled."
//   • history panel lists the cancelled row
//   • Repeat refills the args form with the run's args
//
// Run from this directory:  node edit-execute-advanced.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext} = require('./edit-test-helpers');


const TARGET_FN = 'sleep';
// Default sync timeout is 10s; pick something longer so the server
// returns :pending and the cancel-button path lights up.
const SLEEP_MS = 15000;


const {openRowActionsFor} = require('./tutorial-tour-helpers');
const duration = '.execute-popover.visible .execute-popover-body input[type="number"]';

async function openExecutePopover(page, fnName) {
  await page.goto((process.env.GRAPHDEN_URL || 'http://localhost:9002') + '/#core.concurrency/' + fnName);
  await page.waitForFunction(() => graphReady() && gdGraphEditsReady() && !graph.animating,
    null, {timeout: 30000});
  await openRowActionsFor(page, fnName, 30000, {root: true});
  await page.locator('.row-actions-popover [data-action="run-fn"]').click();
  await page.locator(duration).waitFor({state: 'visible'});
}

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => {
    console.log('  [dialog]:', d.message().slice(0, 200));
    d.accept();
  });
  console.log('edit-execute-advanced — Cancel during pending + Repeat from history');

  try {
    // ===================================================================
    // Phase A: open the execute popover for :sleep.
    // ===================================================================
    await openExecutePopover(page, TARGET_FN);
    // Keep the Runs tab selected while a fresh subtree is pending. The
    // old form must never submit values under a new descriptor.
    const run = page.locator('.execute-popover.visible .execute-run-btn');
    await page.locator(duration).fill('1');
    await page.locator('.execute-popover.visible .execute-confirm-checkbox').check();
    assert(await run.isEnabled(), 'old form can run before refresh');
    let submissions = 0;
    page.on('request', request => {
      if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/execute') submissions++;
    });
    let release;
    const pending = new Promise(resolve => { release = resolve; });
    const subtree = '**/api/graph/entities?scope=subtree*';
    await page.route(subtree, async route => { await pending; await route.continue(); });
    try {
      const requested = page.waitForRequest(subtree);
      await page.evaluate(() => { void initGraph({preserveSelection: true}); });
      await requested;
      assert(await page.evaluate(() => !window.gdStructuredInputFor(selectedFnId)),
        'the previous input descriptor is unavailable during refresh');
      // A real pointer must not reach the old form. Locator.click would
      // wait for the refresh to finish and then click the new form.
      const bounds = await run.boundingBox();
      assert(bounds && await run.evaluate(el => !!el.closest('[inert]')),
        'the pending refresh keeps the old form visible but inert');
      await page.mouse.click(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
    } finally {
      release();
    }
    await page.waitForFunction(() => window.gdStructuredInputFor(selectedFnId)?.['run-available'] === true,
      null, {timeout: 45000});
    await page.unroute(subtree);
    assert(submissions === 0, 'no stale run was sent');
    await page.locator(duration).fill(String(SLEEP_MS));
    await page.locator('.execute-popover.visible .execute-confirm-checkbox').check();
    const formState = await page.evaluate(() => {
      const p = document.querySelector('.execute-popover');
      const input = p.querySelector('input[type="number"]');
      return {
        msInputFilled: !!input,
        msValue: input?.value,
        persistChecked: !!p.querySelector('.execute-persist-checkbox')?.checked,
        confirmChecked: !!p.querySelector('.execute-confirm-checkbox')?.checked,
      };
    });
    assert(formState.msInputFilled,
           ':ms input rendered and filled: '
           + JSON.stringify(formState));
    assert(formState.persistChecked,
           'persist auto-checked (fn has effects): '
           + formState.persistChecked);
    assert(formState.confirmChecked,
           'effects-confirm checkbox toggled on');

    // Click Run. The handler is async — wait for the cancel button to
    // surface (it only appears once the server returns :pending).
    await page.locator('.execute-popover.visible .execute-run-btn').click();
    // The default sync timeout is 10s; cancel-btn surfaces after the
    // server flips to :pending. Bump the wait accordingly.
    await page.waitForFunction(
      () => {
        const cb = document.querySelector(
          '.execute-popover .execute-cancel-btn');
        return cb && cb.style.display !== 'none';
      },
      null,
      {timeout: 20000});

    assert(submissions === 1, 'only the fresh form submitted a run');
    const beforeCancel = await page.evaluate(() => {
      const cb = document.querySelector(
        '.execute-popover .execute-cancel-btn');
      return {
        cancelVisible: !!cb && cb.style.display !== 'none',
        execId: cb?.dataset.execId,
        pendingMarker: !!document.querySelector('.execute-popover .execute-pending'),
      };
    });
    assert(beforeCancel.cancelVisible, 'Cancel button surfaces after Run');
    assert(beforeCancel.execId,
           'cancel button carries execution-id: ' + beforeCancel.execId);

    // ===================================================================
    // Phase C: click Cancel. Poll for the "Cancelled." marker.
    // ===================================================================
    await page.locator('.execute-popover.visible .execute-cancel-btn').click();
    await page.waitForFunction(
      () => {
        const el = document.querySelector(
          '.execute-popover .execute-cancelled');
        return el && /cancel/i.test(el.textContent || '');
      },
      null,
      {timeout: 10000});
    const cancelled = await page.evaluate(() => {
      const el = document.querySelector(
        '.execute-popover .execute-cancelled');
      return el?.textContent;
    });
    assert(/cancel/i.test(cancelled || ''),
           'result host shows "Cancelled.": ' + JSON.stringify(cancelled));

    // ===================================================================
    // Phase D: open history. The cancelled run should appear with the
    // submitted args (ms=SLEEP_MS).
    // ===================================================================
    // History is always mounted below the form in the Runs tab.
    await page.waitForSelector(
      '#gd-insp-runs .execute-history-row',
      {timeout: 10000});
    const historyState = await page.evaluate(() => {
      const rows = document.querySelectorAll(
        '#gd-insp-runs .execute-history-row');
      const first = rows[0];
      return {
        rowCount: rows.length,
        firstRowText: (first?.textContent || '').slice(0, 200),
        firstRowHasRepeat: !!first?.querySelector('.execute-history-repeat-btn'),
      };
    });
    assert(historyState.rowCount >= 1,
           'history panel lists at least one row: ' + historyState.rowCount);
    assert(historyState.firstRowHasRepeat,
           'first row has Repeat button');

    // ===================================================================
    // Phase E: Repeat the cancelled run. Args form should refill.
    // ===================================================================
    await page.locator(duration).fill('');
    await page.locator('#gd-insp-runs .execute-history-row').first()
      .locator('.execute-history-repeat-btn').click();
    await page.waitForFunction(({selector, value}) => document.querySelector(selector)?.value === value,
      {selector: duration, value: String(SLEEP_MS)}, {timeout: 10000});
    const refilled = await page.locator(duration).inputValue();
    assert(refilled === String(SLEEP_MS),
           ':ms input refilled by Repeat: ' + refilled);

    console.log('✓ execute Cancel + Repeat verified');
  } catch (e) {
    process.exitCode = 1;
    console.error('✗ test failed:', e.message);
  } finally {
    await browser.close();
  }
})();
