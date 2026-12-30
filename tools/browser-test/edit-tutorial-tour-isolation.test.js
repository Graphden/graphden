// Tutorial branch isolation, rollback, and lesson 02 handoff.
// Each suite owns its browser context and cleans tutorial fixtures.

const {chromium} = require('playwright');
const {assert, newContext, api} = require('./edit-test-helpers');
const {
  NS_NAME, hardCleanup, closeTourBrowser, waitTourTitle, clickTourButton,
  createTutorialSum,
  tourTitle, tourWhere,
} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-isolation — Tutorial branch isolation, rollback, and lesson 02 handoff.');
  let failed = false;
  try {
    await hardCleanup(page);
    const initialTree = await api(page, 'GET', '/api/graph/entities?scope=tree');
    const initialTutorial = (initialTree.namespaces || []).filter((n) => n.name === NS_NAME);
    if (initialTutorial.length) console.error('  preexisting tutorial namespace: '
      + JSON.stringify(initialTutorial));
    assert(initialTutorial.length === 0, 'tutorial namespace absent before isolation');
    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
    // ---------- Branch isolation × LESSON STEPS ----------
    // The intersection the reparent bug and the lesson-11 breakage both
    // escaped through: branch-mode e2e used to be env-gated
    // (GRAPHDEN_TOUR_BRANCH_E2E=1) and covered only entry/exit, while
    // the step walks all ran in-place on main. The historic reason for
    // the gate — a deterministic 240s stall of the `?branch=` load on
    // THIS stack (5/5, twice) — no longer reproduces after the
    // stale-branch + reparent + branch-router fixes (re-measured
    // 2026-08-26 in the same testcontainers environment: the whole
    // create→switch→resume flow completes in ~10s). So this now runs
    // UNGATED and walks every lesson-01 step ON the tour branch, then
    // asserts the full rollback: branch gone, main untouched, no
    // tutorial-* leak.
    // This file owns a fresh page and starts on the clean main branch.
    await page.goto(BASE + '/');
    await page.waitForFunction(() => typeof window.startTutorialIsolated === 'function',
      null, {timeout: 60000, polling: 200});
    const isoT0 = Date.now();
    const startedIso = await page.evaluate(async () => {
      return await window.startTutorialIsolated('01');
    });
    assert(startedIso, 'startTutorialIsolated returned true');
    try {
      await page.waitForFunction(() => {
        return /[?&]branch=tutorial-01-/.test(location.search)
          && !!document.querySelector('#gd-tour-pop .gd-tour-title');
      }, null, {timeout: 120000, polling: 300});
    } catch (e) {
      // Evidence first, failure second.
      const diag = await page.evaluate(() => ({
        url: location.href,
        storedBranch: (() => {
          try { return localStorage.getItem('graphden.branch'); }
          catch (_) { return 'unreadable'; }
        })(),
        tourTitle: document.querySelector('#gd-tour-pop .gd-tour-title')
          ?.textContent.trim() || null,
      }));
      console.error('  branch-isolation diagnostics: ' + JSON.stringify(diag));
      throw e;
    }
    const isoBranch = await page.evaluate(() =>
      new URLSearchParams(location.search).get('branch'));
    console.log('  branch isolation: on ' + isoBranch
      + ' after ' + (Date.now() - isoT0) + 'ms');

    // The full lesson-01 walk, on the branch — the same real-UI steps
    // the in-place suite drives, including Extend and the stored list.
    await waitTourTitle(page, 'Welcome to the interactive tutorial', 150000);
    assert(await clickTourButton(page, 'Next'), 'welcome Next');
    await createTutorialSum(page);
    await waitTourTitle(page, 'Two', 150000);
    assert(await clickTourButton(page, 'Next'), 'branch isolation: look-step Next');
    await waitTourTitle(page, "That's the whole loop", 150000);
    console.log('  branch isolation: all lesson-01 steps walked on the branch');
    const createdNamespaces = await page.evaluate(() =>
      (_tourState?.created || []).filter((row) => row.type === 'ns'));
    const exactNamespace = createdNamespaces.find((row) =>
      row.name === NS_NAME && row.id && row.receipt === 'created');
    if (!exactNamespace) console.error('  namespace receipts: '
      + JSON.stringify(createdNamespaces));
    assert(exactNamespace, 'tutorial namespace has an exact creation receipt');

    // Finish → the branch-rollback dialog (not the per-item cleanup).
    assert(await clickTourButton(page, 'Finish'), 'Finish button');
    await waitTourTitle(page, 'Delete the tutorial branch?');
    // "What now?" is a real question at the end of a lesson, and the dialog
    // that asks about the branch is where the reader is already looking.
    const nextUp = await page.evaluate(() => {
      const box = document.querySelector('.gd-tour-next');
      return box ? {
        text: box.textContent,
        buttons: Array.from(box.querySelectorAll('.gd-tour-btn'))
          .map((b) => b.textContent.trim()),
      } : null;
    });
    assert(nextUp, 'the rollback dialog offers what to read next');
    assert((nextUp.buttons || []).some((b) => /^Start 02 · /.test(b)),
      'naming the lesson that follows (got: '
      + JSON.stringify(nextUp && nextUp.buttons) + ')');
    assert(/Deletes this branch first/.test(nextUp.text),
      'and saying what continuing does to this one');
    // Use the reader's actual continuation button. The first sandbox must
    // be retired before the browser starts a new one across the page load.
    const next = page.locator('.gd-tour-next').getByRole('button', {name: /^Start 02 · /});
    await next.click();
    await page.waitForURL(url => url.searchParams.get('branch')?.startsWith('tutorial-02-'),
      {waitUntil: 'domcontentloaded', timeout: 120000});
    await waitTourTitle(page, 'Reading a card', 120000);
    const handoff = await page.evaluate(() => ({
      branch: new URLSearchParams(location.search).get('branch'),
      id: _tourState.sandboxBranchId,
      base: _tourState.sandboxBaseBranchId,
      step: document.querySelector('#gd-tour-pop .gd-tour-progress')
        ?.textContent.trim() || null,
      queued: localStorage.getItem('graphden.tour.next'),
    }));
    assert(handoff.queued === null,
      'the parked lesson is consumed, not left to re-fire on a later visit'
      + ' (got: ' + handoff.queued + ')');
    assert(/^Lesson 02 · step 1\//.test(handoff.step || ''),
      'and it opens at lesson 02\'s FIRST step (got: ' + handoff.step + ')');
    const branchesAfter = await api(page, 'GET', '/api/branches');
    const active = branchesAfter.branches.filter(row => row.name.startsWith('tutorial-'));
    assert(active.length === 1 && active[0].name !== isoBranch && active[0].name === handoff.branch
      && active[0].id === handoff.id && active[0]['base-branch-id'] === handoff.base,
      'only the exact new sandbox is present');
    const mainTree = await api(page, 'GET', '/api/graph/entities?scope=tree', undefined, {'X-Graphden-Branch': 'main'});
    assert(!mainTree.namespaces.some(ns => ns.name === NS_NAME || ns.id === exactNamespace.id),
      'the previous lesson removed its namespace');
    await page.getByRole('button', {name: 'End tour', exact: true}).click();
    await waitTourTitle(page, 'Delete the tutorial branch?');
    assert(await clickTourButton(page, 'Delete branch & return'), 'delete the second sandbox');
    await page.waitForURL(url => !url.searchParams.has('branch'), {timeout: 120000});
    const leftOver = await api(page, 'GET', '/api/branches');
    assert(!(leftOver.branches || []).some((b) => /^tutorial-/.test(b.name || '')),
      'and the handoff leaks no branch either (got: '
      + JSON.stringify((leftOver.branches || []).map((b) => b.name)) + ')');
    console.log('  handoff: a parked lesson opens isolated on the next load, once');

  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-isolation-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-isolation-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    await closeTourBrowser(browser, page, failed);
  }
  if (!failed) console.log('PASS');
  process.exit(failed ? 1 : 0);
})();
