// A bound input owns its edge label. Rename through the visible control,
// then verify the persisted path and the function it still references.
const {readInput, writeInput, submitInputDialog} = require('./structured-input-helpers');
const {chromium} = require('playwright');
const {assert, newContext, api, getEntities, deleteFnByName} =
  require('./edit-test-helpers');


const RUN_ID = '-' + process.pid + '-' + Date.now().toString(36);
const PROBE_FN = 'edge-rename-probe' + RUN_ID;
const NEW_NAME = 'items';


async function cleanup(page) {
  try { await deleteFnByName(page, PROBE_FN); } catch (_) {}
}


(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => {
    console.log('  [dialog]:', d.message().slice(0, 200));
    d.accept();
  });
  console.log('edit-edge-rename — edge-label click → input → save → persisted path');

  try {
    await cleanup(page);

    // ===================================================================
    // Seed: probe parented `:add`. Inherits a `:nums` slot.
    // ===================================================================
    const ents = await getEntities(page, 'add');
    const addFn = ents.fns.find(
      (f) => f.name === 'add' && (f['parent-ids'] || []).length === 0);
    assert(addFn, ':add baseline resolved');
    await api(page, 'POST', '/api/entities/fn',
              'name=' + PROBE_FN + '&parent-ids=' + addFn.id);
    const probe = (await getEntities(page, PROBE_FN)).fns.find(
      (f) => f.name === PROBE_FN);
    assert(probe, 'probe fn-def created');
    const range = (await getEntities(page, 'range')).fns.find(f => f.name === 'range' && !f['parent-ids']?.length);
    assert(range, 'numeric sequence producer resolved');
    await writeInput(page, {action: 'bind', 'fn-id': probe.id, path: ['nums'], 'ref-fn-id': range.id});

    // ===================================================================
    // Phase A: navigate; verify the :nums edge-label visible.
    // ===================================================================
    await page.goto((process.env.GRAPHDEN_URL || 'http://localhost:9002') + '/#fn:' + probe.id);
    await page.waitForFunction(
      () => graphReady()
            && !!document.querySelector('button.more-actions-trigger')
            && !graph.animating,
      null,
      {timeout: 20000, polling: 100});
    // The native rename owner and its optional passive label have separate
    // contracts. The owner's irreducible edit mark is not label text.
    const rename = page.getByRole('button', {name: 'Rename slot nums', exact: true});
    await rename.waitFor({timeout: 15000});
    assert(await rename.count() === 1, 'exact native nums rename owner');
    const initialLabel = await rename.evaluate(owner => ({
      labelText: owner.querySelector(':scope > .canvas-bindings-body-frame > .gd-canvas-body-host')?.textContent.trim(),
      mark: owner.querySelector(':scope > .canvas-bindings-control-mark')?.textContent,
    }));
    assert(initialLabel.labelText === 'nums',
           'edge label reads "nums": ' + JSON.stringify(initialLabel.labelText));
    assert(initialLabel.mark === '✎', 'native edit mark is separate from the passive label');

    // ===================================================================
    // Phase B: click the label → rename popover.
    // ===================================================================
    await rename.click();
    await page.waitForSelector(
      '.arg-value-edit-popover .arg-value-edit-input',
      {timeout: 5000});
    const formState = await page.evaluate(() => {
      const p = document.querySelector('.arg-value-edit-popover');
      const input = p?.querySelector('.arg-value-edit-input');
      return {
        popoverVisible: !!p,
        currentValue: input?.value,
        ariaLabel: p?.getAttribute('aria-label'),
      };
    });
    assert(formState.popoverVisible, 'rename popover opens');
    assert(formState.currentValue === 'nums',
           'input pre-filled with "nums": '
           + JSON.stringify(formState.currentValue));
    assert(/rename/i.test(formState.ariaLabel || ''),
           'aria-label names "Rename arg": '
           + JSON.stringify(formState.ariaLabel));

    // ===================================================================
    // Phase C: type new name + save.
    // ===================================================================
    await page.fill('.arg-value-edit-popover .arg-value-edit-input', NEW_NAME);
    const {command} = await submitInputDialog(page, page.locator('.arg-value-edit-popover'), 'Save', probe.id, 'rename');
    assert(command['new-name'] === NEW_NAME && command.path.join('.') === 'nums', 'rename targets the original path');
    // Wait for the popover to dismiss + the edge-label to reflect the
    // new name.
    await page.waitForFunction(
      (newName) => {
        const popoverGone = !document.querySelector('.arg-value-edit-popover');
        if (!popoverGone) return false;
        const owners = Array.from(document.querySelectorAll('.edge-label-overlay [role="button"]'))
          .filter(el => el.getAttribute('aria-label') === 'Rename slot ' + newName);
        return owners.length === 1 && owners[0]
          .querySelector(':scope > .canvas-bindings-body-frame > .gd-canvas-body-host')?.textContent.trim() === newName;
      },
      NEW_NAME,
      {timeout: 30000});

    const input = await readInput(page, probe.id);
    const [field] = input.occupied;
    assert(input.occupied.length === 1 && field.path.length === 1 && field.path[0] === NEW_NAME,
           'the renamed input is still occupied');
    assert(field['edit-ref']?.id === range.id, 'the reference survives the rename');

    console.log('✓ edge-label rename verified — click / form / save / storage');
  } catch (e) {
    process.exitCode = 1;
    console.error('✗ test failed:', e.message);
  } finally {
    await cleanup(page).catch(() => {});
    await browser.close();
  }
})();
