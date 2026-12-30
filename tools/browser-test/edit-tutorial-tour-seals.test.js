// Lesson 07 — optional, required and sealed through the real tutorial UI.
// Its own exact-owned branch keeps this long walkthrough below the runner's
// per-file timeout and lets a failure retry only this lesson.

const {chromium} = require('playwright');
const {assert, newContext, api: nodeApi} = require('./edit-test-helpers');
const {cleanupRecordedTutorialBranches, waitTourTitle, clickTourButton,
  filterAndSelect, extendViaRowActions, changeTourInput, runSavedInputs,
  finishAndDelete, tourWhere} = require('./tutorial-tour-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (dialog) => { dialog.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-seals — lesson 07');
  let failed = false;
  const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
  const ownedBranches = [];
  let ownedBranch;
  try {
    const name = 'tutorial-seals-' + process.pid + '-' + Date.now().toString(36);
    const created = await nodeApi(page, 'POST', '/api/branches', {name, 'base-branch-id': 'main'});
    assert(created.ok === true && created.branch?.id && created.branch.name === name
      && created.branch['base-branch-id'], 'fresh fixture branch has a canonical successful POST receipt');
    ownedBranch = created.branch;
    ownedBranches.push({...ownedBranch, type: 'branch'});
    const lessonUrl = id => BASE + '/?branch=' + encodeURIComponent(ownedBranch.name) + '&tutorial=' + id;
    // ---------- Lesson 07 — optional, required and sealed ----------
    await page.goto(lessonUrl('07'));
    await waitTourTitle(page, 'Three decisions beside a value', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 07 Next');
    await waitTourTitle(page, 'Find subs');
    await filterAndSelect(page, 'subs', 'subs');
    await waitTourTitle(page, 'Extend it');
    await extendViaRowActions(page, 'tutorial-cut', 'subs');
    const owner = 'tutorial-cut';
    await waitTourTitle(page, 'Bind the string', 150000);
    await changeTourInput(page, owner, 'string', 'Bind', 'graphden');
    await waitTourTitle(page, 'And the start', 150000);
    await changeTourInput(page, owner, 'start', 'Bind', 5);
    await waitTourTitle(page, 'Run without it', 150000);
    await runSavedInputs(page, owner, 'den');
    await waitTourTitle(page, 'den', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 07 optional result Next');

    async function configureEnd(seal) {
      const card = page.locator('.node-overlay[data-fn-name="tutorial-cut"]');
      const inputs = card.getByRole('button', {name: 'Structured inputs', exact: true});
      if (await inputs.getAttribute('aria-expanded') !== 'true') await inputs.press('Enter');
      await page.getByRole('button', {name: 'Constraints end', exact: true, disabled: false}).press('Enter');
      const dialog = page.getByRole('dialog', {name: 'Constraints for end'});
      const required = dialog.getByRole('checkbox', {name: 'Require this input'});
      assert(await required.isChecked() === seal, 'the saved requirement is reflected on reopen');
      if (seal) await dialog.getByRole('checkbox', {name: 'Seal against descendants'}).check();
      else await required.check();
      const [response] = await Promise.all([
        page.waitForResponse(r => new URL(r.url()).pathname === '/api/structured-input/apply'
          && r.request().postDataJSON()?.action === 'configure', {timeout: 150000}),
        dialog.getByRole('button', {name: 'Save', exact: true}).click(),
      ]);
      assert(response.ok() && (await response.json()).committed, 'saved the end constraint');
    }
    await waitTourTitle(page, 'Require the end index', 150000);
    await configureEnd(false);
    await waitTourTitle(page, 'Supply the end index', 150000);
    await runSavedInputs(page, owner, 'de', {end: 7});
    await waitTourTitle(page, 'Seal the field', 150000);
    await configureEnd(true);
    await waitTourTitle(page, 'Required and sealed', 150000);
    await finishAndDelete(page, 150000);
    console.log('PASS lesson 07');
  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-seals-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-seals-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    try { await cleanupRecordedTutorialBranches(page, ownedBranches); }
    catch (_) { failed = true; console.error('FAIL: exact owned seals branch cleanup refused'); }
    await browser.close();
  }
  process.exit(failed ? 1 : 0);
})();
