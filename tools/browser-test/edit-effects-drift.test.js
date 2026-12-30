// Effects drift visualisation e2e — fn-card's bottom-strip effect
// chips visually distinguish three states:
//
//   computed ∩ declared           — solid chip (normal)
//   computed NOT declared (drift) — solid + `.gd-canvas-metadata-drift` (red outline)
//   declared NOT computed (over)  — outlined `.gd-canvas-metadata-ghost`
//
// Coverage:
//   • Drift case: seed an `:env`-parented probe with
//     `:expects-effects []` (empty declared, but `:env` effect
//     computes). Verify the `:env` chip carries `gd-canvas-metadata-drift`.
//   • Ghost case: seed an `:const`-parented probe with
//     `:expects-effects [:network]` (declared network, but pure
//     fn). Verify a `:network` chip with `gd-canvas-metadata-ghost`.
//
// Run from this directory:  node edit-effects-drift.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext, api, getEntities, deleteFnByName} =
  require('./edit-test-helpers');
const {readInput, writeInput} = require('./structured-input-helpers');


const RUN_ID = '-' + process.pid + '-' + Date.now().toString(36);
const DRIFT_FN = 'effects-drift-probe' + RUN_ID;
const GHOST_FN = 'effects-ghost-probe' + RUN_ID;


async function cleanup(page) {
  try { await deleteFnByName(page, DRIFT_FN); } catch (_) {}
  try { await deleteFnByName(page, GHOST_FN); } catch (_) {}
}


(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => {
    console.log('  [dialog]:', d.message().slice(0, 200));
    d.accept();
  });
  console.log('edit-effects-drift — drift (red) + ghost (outlined) chips');

  try {
    await cleanup(page);

    // ===================================================================
    // Seed both probes.
    // ===================================================================
    const envFn = (await getEntities(page, 'env')).fns.find(f => f.name === 'env' && !f['parent-ids']?.length);
    const constFn = (await getEntities(page, 'const')).fns.find(f => f.name === 'const' && !f['parent-ids']?.length);
    assert(envFn && constFn, ':env + :const baselines resolved');

    // DRIFT — env-parented with empty declared. The form-parser
    // treats blank value as "no declaration" (nil); the literal
    // string "[]" is the wire-format for "explicitly empty".
    await api(page, 'POST', '/api/entities/fn',
              'name=' + DRIFT_FN + '&parent-ids=' + envFn.id
              + '&expects-effects=' + encodeURIComponent('[]'));
    const driftProbe = (await getEntities(page, DRIFT_FN)).fns.find(
      (f) => f.name === DRIFT_FN);
    assert(driftProbe, 'drift probe created');
    await writeInput(page, {action: 'bind', 'fn-id': driftProbe.id, path: ['name'], value: 'MY_VAR'});
    assert((await readInput(page, driftProbe.id)).fields.length === 0, 'environment lookup has no remaining inputs');

    // GHOST — const-parented with declared `:network` (no actual
    // network call).
    await api(page, 'POST', '/api/entities/fn',
              'name=' + GHOST_FN + '&parent-ids=' + constFn.id
              + '&expects-effects=' + encodeURIComponent('network'));
    const ghostProbe = (await getEntities(page, GHOST_FN)).fns.find(
      (f) => f.name === GHOST_FN);
    assert(ghostProbe, 'ghost probe created');

    // ===================================================================
    // Phase A: drift probe. :env chip should carry gd-canvas-metadata-drift.
    // ===================================================================
    await page.goto((process.env.GRAPHDEN_URL || 'http://localhost:9002')+'/#' + DRIFT_FN);
    await page.waitForFunction(
      () => graphReady()
            && !!document.querySelector('button.more-actions-trigger')
            && !graph.animating,
      null,
      {timeout: 20000, polling: 100});
    await page.waitForSelector('.effects-chip-env', {timeout: 15000});
    const driftState = await page.evaluate(() => {
      const chips = Array.from(document.querySelectorAll('.effects-chip-env'));
      return {
        chipCount: chips.length,
        hasDrift: chips.some((c) => !!c.querySelector('.gd-canvas-metadata-drift')),
        anyTitle: chips.find((c) => c.title)?.title || '',
      };
    });
    assert(driftState.chipCount >= 1,
           ':env effect chip rendered: ' + driftState.chipCount);
    assert(driftState.hasDrift,
           ':env chip carries .gd-canvas-metadata-drift (computed ⊃ declared)');
    assert(/DRIFT|undeclared/i.test(driftState.anyTitle),
           'chip title flags drift / undeclared: '
           + JSON.stringify(driftState.anyTitle).slice(0, 200));

    // ===================================================================
    // Phase B: ghost probe. :network chip should carry
    // gd-canvas-metadata-ghost.
    // ===================================================================
    await page.goto('about:blank');
    await page.goto((process.env.GRAPHDEN_URL || 'http://localhost:9002')+'/#' + GHOST_FN);
    await page.waitForFunction(
      () => graphReady()
            && !!document.querySelector('button.more-actions-trigger')
            && !graph.animating,
      null,
      {timeout: 20000, polling: 100});
    await page.waitForSelector('.effects-chip-network', {timeout: 15000});
    const ghostState = await page.evaluate(() => {
      const chips = Array.from(document.querySelectorAll('.effects-chip-network'));
      return {
        chipCount: chips.length,
        hasGhost: chips.some((c) => !!c.querySelector('.gd-canvas-metadata-ghost')),
        anyTitle: chips.find((c) => c.title)?.title || '',
      };
    });
    assert(ghostState.chipCount >= 1,
           ':network effect chip rendered: ' + ghostState.chipCount);
    assert(ghostState.hasGhost,
           ':network chip carries .gd-canvas-metadata-ghost (declared but not computed)');
    assert(/declared but not computed|declared/i.test(ghostState.anyTitle),
           'chip title flags over-declared / declared-not-computed: '
           + JSON.stringify(ghostState.anyTitle).slice(0, 200));

    console.log('✓ effects drift verified — drift chip + ghost chip + tooltips');
  } catch (e) {
    process.exitCode = 1;
    console.error('✗ test failed:', e.message);
  } finally {
    await cleanup(page).catch(() => {});
    await browser.close();
  }
})();
