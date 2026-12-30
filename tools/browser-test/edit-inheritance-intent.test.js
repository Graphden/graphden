const {readInput, writeInput} = require('./structured-input-helpers');
// Real editor intent menu + atomic API: preserve own composition and source,
// UUID navigation, both variation kinds, all-consumer semantics and cleanup.
const { chromium } = require('playwright');
const { assert, newContext, api, getEntities, nodeApi, deleteFnByName, closeInspectorSheet } = require('./edit-test-helpers');

const suffix = '-' + process.pid + '-' + Date.now().toString(36);
const nsName = 'intent' + suffix;
const names = { P: 'source' + suffix, F: 'child' + suffix, Q: 'source-consumer' + suffix,
  R: 'child-consumer' + suffix, O: 'owner' + suffix, O2: 'owner-consumer' + suffix,
  copy: '_parent-copy' + suffix, refCopy: '_reference-copy' + suffix };
const base = process.env.GRAPHDEN_URL || 'http://localhost:9002';

async function makeFn(page, name, parentId, namespaceId) {
  await api(page, 'POST', '/api/entities/fn', new URLSearchParams({
    name, 'namespace-id': namespaceId, 'parent-ids': parentId,
  }).toString());
  const result = await api(page, 'GET', '/api/graph/entities?scope=search&q=' + encodeURIComponent(name));
  const fn = result.fns?.find(row => row.name === name && row['namespace-id'] === namespaceId);
  assert(fn, 'created ' + name);
  return fn;
}

function endPolicy(input) {
  return input.policies?.find(entry => entry.path.length === 1 && entry.path[0] === 'end')?.policy;
}

async function openIntent(page, fnName, depth = 1) {
  const trigger = page.locator('.node-overlay[data-fn-name="' + fnName
    + '"] .ancestor-line[data-level="' + depth + '"] button.more-actions-trigger');
  if (page.viewportSize().width <= 400) {
    await trigger.hover();
    await page.locator('.row-actions-popover').waitFor({state: 'visible'});
    const anchor = await trigger.boundingBox();
    const menu = await page.locator('.row-actions-popover').boundingBox();
    assert(menu.y + menu.height <= anchor.y || menu.y >= anchor.y + anchor.height,
      'narrow hover menu leaves its trigger reachable for the pending pointer click');
    assert(menu.y >= 0 && menu.y + menu.height <= page.viewportSize().height,
      'narrow row menu stays vertically bounded');
  }
  await trigger.click();
  await page.click('.row-actions-popover [data-action="inheritance-intent"]');
  await page.waitForSelector('.inheritance-intent-popover [data-preview]');
}

async function revealTrigger(page, fnName) {
  await closeInspectorSheet(page);
  await page.evaluate(async name => {
    toggleCollapsed(true);
    for (let i = 0; i < 2; i++) await new Promise(requestAnimationFrame);
    const trigger = document.querySelector('.node-overlay[data-fn-name="' + name
      + '"] .ancestor-line[data-level="1"] button.more-actions-trigger');
    const rect = trigger.getBoundingClientRect();
    const surface = document.getElementById('graph-surface').getBoundingClientRect();
    const x = surface.left + surface.width / 2;
    const y = surface.top + surface.height / 3;
    setViewportPan(viewport.pan.x + x - rect.left, viewport.pan.y + y - rect.top);
    for (let i = 0; i < 2; i++) await new Promise(requestAnimationFrame);
  }, fnName);
}

(async () => {
  const { browser, page } = await newContext(chromium, { boot: false });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  let namespaceId;
  try {
    await api(page, 'POST', '/api/entities/ns', 'name=' + encodeURIComponent(nsName));
    const tree = await api(page, 'GET', '/api/graph/entities?scope=tree');
    namespaceId = tree.namespaces?.find(row => row.name === nsName && !row['parent-id'])?.id;
    assert(namespaceId, 'owned namespace created');
    const subs = await getEntities(page, 'subs');
    const baseFn = subs.fns.find(row => row.name === 'subs' && !(row['parent-ids'] || []).length);
    assert(baseFn, 'subs identity resolved');
    const P = await makeFn(page, names.P, baseFn.id, namespaceId);
    await writeInput(page, {action: 'configure', 'fn-id': P.id, path: ['end'], previous: {}, policy: {terminal: true}});
    const F = await makeFn(page, names.F, P.id, namespaceId);
    await writeInput(page, {action: 'bind', 'fn-id': F.id, path: ['string'], value: 'graphden'});
    await writeInput(page, {action: 'bind', 'fn-id': F.id, path: ['start'], value: 5});
    const Q = await makeFn(page, names.Q, P.id, namespaceId);
    const R = await makeFn(page, names.R, F.id, namespaceId);
    const ownBefore = (await readInput(page, F.id)).occupied;
    assert(ownBefore.length === 2, 'two owned inputs before reparenting');

    await page.goto(base + '/#' + nsName + '.' + names.F);
    await page.waitForSelector('.node-overlay[data-fn-name="' + names.F + '"]');
    await openIntent(page, names.F);
    assert(/all its consumers in this branch/.test(await page.textContent('.inheritance-intent-scope')),
      'menu explains function identity scope');
    assert(/Other children of the source keep the original/.test(
      await page.textContent('.inheritance-intent-scope')),
    'menu explains impact on the source sibling branches');
    const effective = page.locator('.inheritance-intent-slot-details');
    assert(await effective.count() === 1, 'preview offers effective slot provenance');
    assert(/Effective slots \(\d+; \+\d+, -\d+, renamed \d+\)/.test(
      await effective.locator('summary').textContent()),
    'preview names added, removed and renamed slot counts');
    await effective.locator('summary').click();
    assert(await effective.locator('li').count() > 0, 'effective slots are rendered');
    assert((await effective.textContent()).includes('declared by'),
      'slot rows identify their declaring function');
    await page.click('[data-action="inheritance-source"]');
    await page.waitForFunction(id => selectedFnId === id, P.id);
    await page.waitForSelector('.node-overlay[data-fn-name="' + names.P + '"]');
    assert(true, 'Go to source navigates by source UUID');
    await page.evaluate(id => navigateInheritanceSource(id), F.id);
    await page.waitForSelector('.node-overlay[data-fn-name="' + names.F + '"]');
    await openIntent(page, names.F);
    await page.keyboard.press('Escape');
    await page.waitForSelector('.inheritance-intent-popover', { state: 'detached' });
    assert(await page.evaluate(() => document.activeElement?.classList.contains('more-actions-trigger')),
      'Escape restores the row trigger focus');

    await page.route('**/partials/inheritance-intent?*', route => route.fulfill({
      status: 503, contentType: 'text/plain', body: 'Preview temporarily unavailable.',
    }));
    await page.click('.node-overlay[data-fn-name="' + names.F + '"] .ancestor-line[data-level="1"] button.more-actions-trigger');
    await page.click('.row-actions-popover [data-action="inheritance-intent"]');
    await page.waitForFunction(() => document.querySelector('.inheritance-intent-popover')
      ?.textContent.includes('Preview temporarily unavailable.'));
    await page.click('.inheritance-intent-popover [aria-label="Close inheritance actions"]');
    await page.waitForSelector('.inheritance-intent-popover', { state: 'detached' });
    await page.unroute('**/partials/inheritance-intent?*');
    assert(true, 'failed preview retains a visible working Close control');

    await openIntent(page, names.F);
    await page.evaluate(() => inheritanceIntentAnchor.remove());
    await page.waitForSelector('.inheritance-intent-popover', { state: 'detached' });
    assert(true, 'removing the anchor dismisses the owned popup');
    await page.evaluate(() => initGraph());
    await openIntent(page, names.F);
    await page.setViewportSize({ width: 390, height: 240 });
    await page.waitForSelector('.inheritance-intent-popover', { state: 'detached' });
    assert(true, 'resizing the graph anchor offscreen dismisses its popup');
    await revealTrigger(page, names.F);
    await openIntent(page, names.F);
    const bounds = await page.locator('.inheritance-intent-popover').boundingBox();
    assert(bounds.x >= 0 && bounds.y >= 0 && bounds.x + bounds.width <= 390
      && bounds.y + bounds.height <= 240, 'intent stays inside narrow viewport');
    await page.screenshot({ path: '/tmp/graphden-inheritance-intent-narrow.png' });
    await page.setViewportSize({ width: 1400, height: 900 });
    await page.evaluate(() => closeInheritanceIntent());
    await revealTrigger(page, names.F);
    await openIntent(page, names.F);
    await page.fill('[data-variation-name]', names.copy);
    await page.click('[data-action="inheritance-variation"]');
    await page.waitForSelector('.node-overlay[data-fn-name="' + names.copy + '"]');
    const after = await getEntities(page, F.id);
    const copy = after.fns.find(row => row.name === names.copy);
    assert(copy && copy.id !== P.id && copy['namespace-id'] === namespaceId, 'named sibling has new identity');
    assert(JSON.stringify(copy['parent-ids']) === JSON.stringify(P['parent-ids']), 'copy is sibling of source');
    assert(after.fns.find(row => row.id === F.id)['parent-ids'][0] === copy.id, 'target points to sibling');
    assert(JSON.stringify(after.fns.find(row => row.id === F.id)['structured-input'].occupied) === JSON.stringify(ownBefore),
      'target own composition preserved');
    const copiedSeal = endPolicy(await readInput(page, copy.id));
    assert(copiedSeal?.terminal, 'source own seal copied');
    await writeInput(page, {action: 'configure', 'fn-id': copy.id, path: ['end'], previous: copiedSeal, policy: {}});
    await writeInput(page, {action: 'bind', 'fn-id': F.id, path: ['end'], value: 7});
    const runF = await api(page, 'POST', '/api/execute', { 'fn-id': F.id, args: {} });
    const runR = await api(page, 'POST', '/api/execute', { 'fn-id': R.id, args: {} });
    assert(runF.result === 'de' && runR.result === 'de', 'second consumer of target sees changed identity');
    const original = await getEntities(page, Q.id);
    assert(original.fns.find(row => row.id === Q.id)['parent-ids'][0] === P.id
      && endPolicy(await readInput(page, P.id))?.terminal,
    'original source and its second consumer stay unchanged');

    const constGraph = await getEntities(page, 'const');
    const constFn = constGraph.fns.find(row => row.name === 'const' && !(row['parent-ids'] || []).length);
    const O = await makeFn(page, names.O, constFn.id, namespaceId);
    const reference = await writeInput(page, {action: 'bind', 'fn-id': O.id, path: ['value'], 'ref-fn-id': P.id});
    const O2 = await makeFn(page, names.O2, O.id, namespaceId);
    await page.goto(base + '/#' + nsName + '.' + names.O);
    await page.waitForSelector('.node-overlay[data-fn-name="' + names.P + '"]');
    await openIntent(page, names.P, 0);
    await page.fill('[data-variation-name]', names.refCopy);
    await page.click('[data-action="inheritance-variation"]');
    await page.waitForSelector('.node-overlay[data-fn-name="' + names.refCopy + '"]');
    const ownerAfter = await getEntities(page, O2.id);
    const refCopy = ownerAfter.fns.find(row => row.name === names.refCopy);
    assert((await readInput(page, O.id)).occupied.find(row => row['binding-id'] === reference['binding-id'])?.['edit-ref']?.id === refCopy.id,
      'own-ref changes exact owner binding, visible to owner consumer');
    assert(endPolicy(await readInput(page, P.id))?.terminal,
      'own-ref preserves original source seal');

    const descriptor = { type: 'fn', id: refCopy.id, name: refCopy.name, 'namespace-id': namespaceId };
    assert(await page.evaluate(row => _tourFnIdForCreation(row), descriptor) === refCopy.id,
      'cleanup resolves existing row by exact subtree UUID on real API');
    const missing = await api(page, 'GET', '/api/graph/entities?scope=subtree&root-id=00000000-0000-4000-8000-000000000000');
    assert(Array.isArray(missing.fns) && missing.fns.length === 0, 'missing subtree root returns valid empty graph');
    assert(await page.evaluate(row => _tourFnIdForCreation(row), { ...descriptor,
      id: '00000000-0000-4000-8000-000000000000' }) === null, 'missing identity does not fall back to same name');
    assert(errors.length === 0, 'no browser exceptions');
    console.log('PASS inheritance intent');
  } finally {
    for (const name of [names.O2, names.O, names.R, names.F, names.Q, names.refCopy, names.copy, names.P]) {
      await deleteFnByName(page, name);
    }
    if (namespaceId) {
      const response = await nodeApi('DELETE', '/api/entities/ns/' + namespaceId);
      assert(response.ok, 'fixture namespace cleaned');
    }
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
