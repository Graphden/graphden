// Lessons 01, 02, 03 — the basic loop, reading a card, inheritance
//
// Part of the interactive-tutorial drift guard: walks every step of its
// lessons by doing the real UI actions, so a renamed class or a changed
// flow fails HERE, not on a visitor. The lessons are split across files
// because the runner caps one file at 5 minutes — see
// tutorial-tour-helpers.js.
//
// Run from this directory:  node edit-tutorial-tour.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {ancestryNames} = require('./tutorial-card-readers');
const {chromium} = require('playwright');
const {assert, newContext, api} = require('./edit-test-helpers');
const {
  NS_NAME, hardCleanup, closeTourBrowser, waitTourTitle, clickTourButton,
  filterAndSelect, extendViaRowActions, changeTourInput, runSavedInputs, createTutorialSum,
  finishAndDelete, tourWhere, waitTourClosed,
} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  // Lesson 08's "remove this binding" step fires a native confirm(); with no
  // handler Playwright auto-dismisses it and the step would never complete.
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour — lessons 01 / 02 / 03 walked end-to-end');
  let failed = false;
  try {
    await hardCleanup(page); // a previous failed run must not pre-pass checks

    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
    await page.goto(BASE + '/?tutorial=01');

    // Step 1 — welcome (manual).
    await waitTourTitle(page, 'Welcome to the interactive tutorial', 150000);
    console.log('  step 1: welcome shown');
    assert(await clickTourButton(page, 'Next'), 'welcome Next button');

    await createTutorialSum(page);
    // The look-at-it beat: the result stays on screen until the reader
    // says Next — and it had better say 2.
    await page.waitForFunction(() =>
      document.querySelector('.execute-popover.visible .execute-result-scalar')?.textContent === '2',
    null, {timeout: 60000});
    assert(await page.evaluate(() => _tourCheckPasses({kind: 'result-value', value: 2})),
      'the real scalar result DOM completes the exact-value predicate');
    await waitTourTitle(page, 'Two', 150000);
    const two = await page.waitForFunction(() => {
      const t = document.querySelector('.execute-result-host')?.textContent || '';
      return /(^|\D)2(\D|$)/.test(t.replace(/Submitting…/, '')) ? t.trim().slice(0, 80) : false;
    }, null, {timeout: 60000, polling: 200}).then((h) => h.jsonValue());
    assert(two, 'the result pane shows 2 (got: ' + two + ')');
    assert(await clickTourButton(page, 'Next'), 'lesson 01 look-step Next');
    await waitTourTitle(page, "That's the whole loop", 150000);
    console.log('  steps 7-8: executed, looked at the 2, tour advanced');
    // The last step hands over to the text: a link to the written lesson
    // and one line on what it adds beyond the steps just walked.
    const readOn = await page.evaluate(() => {
      const a = document.querySelector('#gd-tour-pop .gd-tour-read .gd-tour-read-link');
      return {
        href: a ? a.getAttribute('href') : null,
        target: a ? a.getAttribute('target') : null,
        adds: document.querySelector('#gd-tour-pop .gd-tour-read-adds')?.textContent || '',
      };
    });
    assert(/\/tutorial\/01-fn-defs$/.test(readOn.href || ''),
      'the last step links to the written lesson 01 (got: ' + readOn.href + ')');
    assert(readOn.target === '_blank', 'the text opens in its own tab — the tour stays');
    assert(/^In the text: /.test(readOn.adds) && readOn.adds.length > 30,
      'and says what the text adds (got: ' + readOn.adds + ')');

    // Step 7 — finish → cleanup dialog → delete what the tour created.
    assert(await clickTourButton(page, 'Finish'), 'Finish button');
    await waitTourTitle(page, 'Clean up tutorial items?');
    assert(await clickTourButton(page, 'Delete them'), 'Delete them button');
    await page.waitForFunction(() => !document.querySelector('#gd-tour-pop'),
      null, {timeout: 150000, polling: 200});
    console.log('  step 7: cleanup ran, tour closed');

    // The tour's own cleanup must have removed both rows.
    const tree = await api(page, 'GET', '/api/graph/entities?scope=tree');
    assert(!(tree.namespaces || []).some((n) => n.name === NS_NAME),
      'tutorial namespace deleted by the tour cleanup');

    // ---------- Lesson 02 — reading a card (look-only, platform fn) ----------
    await page.goto(BASE + '/?tutorial=02');
    await waitTourTitle(page, 'Reading a card', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 02 Next');
    await waitTourTitle(page, 'Open a real route');
    await filterAndSelect(page, 'health', 'health');
    await waitTourTitle(page, 'What the fn is for', 150000);
    const inspDesc = await page.evaluate(() =>
      document.querySelector('.gd-insp-head .gd-insp-desc')?.textContent.trim() || '');
    assert(/^GET \/health/.test(inspDesc),
      'the Inspector head shows health\'s description (got: ' + inspDesc + ')');
    assert(await clickTourButton(page, 'Next'), 'lesson 02 inspector Next');
    await waitTourTitle(page, 'What the canvas drew');
    // The step is text only — its layout request may still be in flight
    // when the popover lands (~1 s under a loaded host); a reader looks
    // at the card once it is drawn, so wait for it (bounded, honest
    // worst case) before reading what it shows.
    await page.waitForFunction(() => document.querySelectorAll(
      '.node-overlay[data-fn-name="health"] .ancestor-line[data-level]').length > 0,
    null, {timeout: 30000}).catch(() => {});
    const rows = await page.locator('.node-overlay[data-fn-name="health"] .ancestor-line[data-level]')
      .evaluateAll(ancestryNames);
    assert(rows.slice(0, 3).join(',') === 'health,get-route,route',
      'health inherits the GET method through get-route');
    assert(await clickTourButton(page, 'Next'), 'lesson 02 ancestry Next');
    await waitTourTitle(page, 'A namespace has one too', 150000);
    await page.hover('.ns-header[data-ns-path="app.routes"]');
    await page.hover('.ns-header[data-ns-path="app.routes"] .description-badge');
    const nsDesc = await page.evaluate(() =>
      document.querySelector('.description-tooltip')?.textContent || '');
    assert(/Application routes/.test(nsDesc),
      'the namespace\'s description shows on its i (got: ' + nsDesc.slice(0, 60) + ')');
    assert(await clickTourButton(page, 'Next'), 'lesson 02 namespace Next');
    await waitTourTitle(page, 'Inspect the method');
    await filterAndSelect(page, 'get-route', 'get-route');
    await waitTourTitle(page, 'Read the method');
    assert((await page.locator('.gd-insp-head .gd-insp-desc').innerText()).includes('GET'),
      'the method template describes GET');
    assert(await clickTourButton(page, 'Next'), 'lesson 02 method Next');
    await waitTourTitle(page, 'Follow the handler');
    await filterAndSelect(page, '_health-handler', '_health-handler');
    await waitTourTitle(page, 'Read the handler');
    assert(await page.evaluate(() => lookups.fnMap.get(selectedFnId)['parent-ids']
      .some(id => lookups.fnMap.get(id)?.name === 'json-ok-response')), 'handler returns a JSON response');
    assert(await clickTourButton(page, 'Next'), 'lesson 02 handler Next');
    await waitTourTitle(page, 'You can read any card now', 150000);
    assert(await clickTourButton(page, 'Finish'), 'lesson 02 Finish');
    await waitTourClosed(page, 30000);
    console.log('  lesson 02: walked (nothing created)');

    // ---------- Lesson 03 — parents & inheritance (extend flow) ----------
    await page.goto(BASE + '/?tutorial=03');
    await waitTourTitle(page, 'Inheritance, hands on', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 03 Next');
    await waitTourTitle(page, 'Find str-upper');
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'Extend str-upper', 150000);
    const child = 'tutorial-arrival';
    await extendViaRowActions(page, child, 'str-upper');
    await waitTourTitle(page, 'Try the inherited field', 150000);
    await runSavedInputs(page, child, 'GATE', {string: 'gate'});
    await waitTourTitle(page, 'Bind the inherited field', 150000);
    await changeTourInput(page, child, 'string', 'Bind', 'arrival');
    await waitTourTitle(page, 'Run the child', 150000);
    await runSavedInputs(page, child, 'ARRIVAL');
    await waitTourTitle(page, 'Inspect the parent', 150000);
    await filterAndSelect(page, 'str-upper', 'str-upper');
    await waitTourTitle(page, 'Two parents at once', 150000);
    assert(await page.evaluate(() => window.gdStructuredInputFor(selectedFnId)?.fields
      ?.some(field => field.name === 'string')), 'the parent still takes string');
    await filterAndSelect(page, 'json-ok-response', 'json-ok-response');
    await waitTourTitle(page, 'Read the diamond', 150000);
    const parents = await page.evaluate(() => lookups.fnMap.get(selectedFnId)['parent-ids']
      .map(id => lookups.fnMap.get(id)?.name).sort());
    assert(JSON.stringify(parents) === '["json-content-type","ok-response"]',
      'the installed response inherits both status and content type');
    assert(await clickTourButton(page, 'Next'), 'lesson 03 diamond Next');
    await waitTourTitle(page, "That's inheritance — both ways", 150000);
    await finishAndDelete(page, 150000);
    console.log('  lesson 03: walked + cleaned (inherited field, child binding, two parents)');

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
