// Lessons 35, 32 — finite HTTP and package distribution.
// Lesson25 has its own native file: edit-ui-components.test.js.
//
// Part of the interactive-tutorial drift guard: walks every step of its
// lessons by doing the real UI actions, so a renamed class or a changed
// flow fails HERE, not on a visitor. The lessons are split across files
// because the runner caps one file at 5 minutes — see
// tutorial-tour-helpers.js.
//
// These are the tours that CARRY a `:requires` yet still run on this
// stack: it has an authenticated HTTP host, an open registry, and writable
// graph namespaces. The org tours (27-30, 33, 36, 37) need
// a tenancy addon and can only be checked as LOCKED — that assertion lives
// in edit-tutorial-tour-picker.test.js.
//
// Run from this directory:  node edit-tutorial-tour-platform.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext} = require('./edit-test-helpers');
const {handlerPreviewTestOptions} = require('./handler-preview-test-options');
const {
  hardCleanup, closeTourBrowser, waitTourTitle, clickTourButton, filterAndSelect,
  createRootNamespace, createFnInNamespace, setParentViaStrip,
  finishAndDelete, tourWhere, openOperateSection, waitTourClosed, openTutorialCatalog,
} = require('./tutorial-tour-helpers');

const {trackPublications, walkLesson35} = require('./tutorial-http-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {...handlerPreviewTestOptions(), boot: false});
  // Uninstall and revert both confirm natively.
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-platform — lessons 35 / 32');
  const cleanupPublications = trackPublications(page);
  let failed = false;
  const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';
  try {
    await hardCleanup(page);

    // ---------- lesson 35 — actual finite HTTP publication ----------
    await walkLesson35(page, BASE, finishAndDelete);
    console.log('  lesson 35: real public response + Stop + exact cleanup');

    // ---------- lesson 32 — publish / install / uninstall ----------
    await page.goto(BASE + '/?branch=main');
    await openTutorialCatalog(page);
    await page.locator('[data-lesson-id="32"] .gd-tour-btn-primary').click();
    await waitTourTitle(page, 'Sharing more than one fn', 150000);
    const packageBranch = await page.evaluate(() => {
      const state = _tourState;
      const branch = state.created.find(row => row.type === 'branch'
        && row.id === state.sandboxBranchId && row.name === state.sandboxBranch
        && row.receipt === 'created');
      return branch && _tourPrincipalMatches(state) ? {id: branch.id, name: branch.name,
        active: _tourSessionBranch() === branch.name} : null;
    });
    assert(packageBranch?.id && packageBranch.active,
      'lesson 32 chooser created its exact owned active sandbox');
    assert(await clickTourButton(page, 'Next'), 'lesson 32 Next');
    await waitTourTitle(page, 'A namespace to publish');
    await createRootNamespace(page, 'mycorp');
    await waitTourTitle(page, 'Put a function in it', 150000);
    await createFnInNamespace(page, 'mycorp', 'greet');
    await waitTourTitle(page, 'Give it a parent', 150000);
    await setParentViaStrip(page, 'const');
    await waitTourTitle(page, 'Publish the namespace', 150000);
    await page.locator('.ns-header[data-ns-path="mycorp"] .ns-publish-btn').click({timeout: 15000});
    await page.waitForSelector('#gd-nspub-name', {timeout: 15000});
    await page.locator('#gd-nspub-name').fill('mycorp-hello');
    await page.locator('#gd-nspub-version').fill('1.0.0');
    await page.locator('#gd-nspub-go').click();
    await page.waitForSelector('#gd-nspub-result.packages-fork-ok', {timeout: 30000});
    await waitTourTitle(page, 'Install your own package', 150000);
    // Close the publish dialog, then install through the packages chip.
    await page.keyboard.press('Escape');
    await page.waitForFunction(() => !document.querySelector('#gd-nspub-pop'),
      null, {timeout: 10000, polling: 200});
    await page.waitForSelector('#gd-pkg-chip', {timeout: 15000});
    await page.locator('#gd-pkg-chip').click();
    const panel = page.locator('#gd-pkg-pop [data-packages-panel]');
    const install = panel.locator('[hx-post="/api/packages/panel-install?name=mycorp-hello&version=1.0.0"]');
    await install.waitFor({state: 'attached', timeout: 30000});
    const collapsed = panel.locator('details:not([open])').filter({has: page.locator('.packages-install-btn')});
    if (await collapsed.count()) await collapsed.locator('summary').click();
    await install.click();
    const uninstall = panel.locator('tr').filter({hasText: 'mycorp-hello'}).locator('.packages-uninstall');
    await uninstall.waitFor({state: 'visible', timeout: 30000});
    await waitTourTitle(page, 'A pin and versioned references', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 32 pin Next');
    await waitTourTitle(page, 'Uninstall');
    await uninstall.click();
    await uninstall.waitFor({state: 'detached', timeout: 30000});
    await waitTourTitle(page, "That's distribution", 150000);
    await finishAndDelete(page);
    console.log('  lesson 32: walked + cleaned (published, pinned, unpinned)');

  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-platform-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-platform-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    try { await cleanupPublications(); }
    catch (error) { failed = true; console.error(error); }
    await closeTourBrowser(browser, page, failed);
  }
  if (!failed) console.log('PASS');
  process.exit(failed ? 1 : 0);
})();
