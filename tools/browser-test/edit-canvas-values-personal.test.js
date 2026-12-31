// Persisted canvas-values: real authorization, scoped customization and measured geometry.
// Exact receipt cleanup leaves existing personal configuration and graphs intact.
const {componentsForRequest, decode: decodeComponentPlanReplies} = require('./component-plan-replies');
const {deleteCopiedNamespaces, editCopiedLiteral, openInputs, readInput, writeInput} = require('./structured-input-helpers');
const { chromium } = require('playwright');
const {
  assert,
  newContext,
  api,
  BASE,
  waitForServerHealthy,
  waitFor,
} = require('./edit-test-helpers');
const { unexpectedSelectiveCopyErrors } = require('./selective-copy-errors');
const { undoConfiguration } = require('./configuration-undo-test-helpers');
const {observeRootServerCalls, withoutRecoveredServerErrors, withoutRecoveredRootErrors,
  rootServerDiagnostic} =
  require('./root-server-call-test-helpers');
(async () => {
  await waitForServerHealthy();
  const { browser, page } = await newContext(chromium, { boot: false });
  const serverCalls = await observeRootServerCalls(page);
  const errors = [],
    plans = [],
    rootPlans = [],
    pending = [];
  let sequence = 0;
  let rootSequence = 0;
  const rootRequests = new WeakMap();
  let receipt, activation, witnessId;
  let phase = "boot";
  page.on('pageerror', (e) => errors.push({ kind: 'pageerror', text: e.message }));
  page.on('console', (m) => {
    if (m.type() === 'error')
      errors.push({ kind: 'console', text: m.text(), url: m.location().url });
  });
  page.on('request', request => {
    if (new URL(request.url()).pathname === '/api/ui/root/plan')
      rootRequests.set(request, ++rootSequence);
  });
  page.on('response', (r) => {
    if (new URL(r.url()).pathname === '/api/ui/root/plan') {
      pending.push((async () => {
        const body = await r.json().catch(() => null);
        rootPlans.push({sequence: rootRequests.get(r.request()), status: r.status(),
          ok: body?.ok === true, code: body?.code, retryable: body?.retryable === true});
      })());
    }
    if (r.url().endsWith('/ui/configuration/plan')) {
      const own = new Map(componentsForRequest(r.request().postDataJSON()).map(component => [component, ++sequence]));
      pending.push(
        (async () => {
          const b = await r.json().catch(() => null);
          for (const item of decodeComponentPlanReplies(r.request().postDataJSON(), r.status(), b))
            plans.push({kind: 'plan', url: r.url(), sequence: own.get(item.component), component: item.component,
              transportId: own.values().next().value, transportStatus: r.status(),
              selectionId: item.body?.['selection-id'], status: item.status, ok: item.body?.ok,
              fallback: item.body?.fallback, code: item.body?.code, retryable: item.body?.retryable === true});
        })(),
      );
    }
  });
  try {
    await page.goto(BASE + '/#app.server/web-server');
    await page.waitForFunction(
      () =>
        window.gdPrefsReady &&
        window.gdPrefOwner &&
        window.gdUIConfigurationState?.()?.revision &&
        graphReady() &&
        !graph.animating,
    );
    await serverCalls.settle();
    assert(
      (await api(page, 'POST', '/api/ui/configuration/prepare', { home: true })).ok,
      'explicit personal home ready',
    );
    assert(await page.evaluate(expected => matchMedia('(pointer: coarse)').matches === expected,
      !!process.env.GRAPHDEN_VIEWPORT), 'browser input mode matches the requested desktop/coarse pass');
    const owner = await page.evaluate(() => gdPrefOwner);
    const p = await api(page, 'POST', '/api/ui/components/create/preview', {
      owner,
      'namespace-id': null,
      component: 'canvas-values',
    });
    assert(p.ok && p.manifest.component === 'canvas-values', 'canvas-only create preview');
    receipt = { request: p.request, manifest: p.manifest };
    const created = await api(page, 'POST', '/api/ui/components/create/apply', p.request);
    assert(created.ok && created.committed, 'exact canvas copy committed');
    const editLiteral = (...args) => editCopiedLiteral(page, receipt, ...args);
    await editLiteral('_canvas-values-label-tree', 'attrs', {class: 'gd-canvas-values-label gd-canvas-values-personal'});
    await editLiteral('_canvas-values-type-primary', 'attrs', {class: 'gd-canvas-values-primary gd-canvas-values-label gd-canvas-values-personal'});
    await editLiteral('_canvas-values-style-label', 'keys', 'padding', 0);
    await editLiteral('_canvas-values-style-label', 'vals', '36px', 0);
    // This copied accessor's default is not used by valid surface records.
    // Give its literal a real native color type, so the backend graph repr and
    // inherited ANY→color chain can be measured without injecting either.
    const colorId = await page.evaluate(async () => (await resolveFnByName('core.refinements/color'))?.id);
    assert(colorId, 'canonical installed color type resolved by qualified name');
    const defaultArg = await editLiteral('_canvas-values-surface', 'default', '#1234');
    const narrowed = await writeInput(page, {
      action: 'configure', 'fn-id': defaultArg.owner, path: ['default'], previous: {},
      policy: {'type-override-fn-id': colorId},
    });
    assert(narrowed.committed, 'copied default has an ordinary color binding override');
    const saved = await readInput(page, defaultArg.owner);
    const policy = saved.policies.find(entry => entry.path.length === 1 && entry.path[0] === 'default');
    assert(policy?.policy['type-override-fn-id'] === colorId, 'the field policy owns the color constraint');
    assert(saved.occupied.some(entry => entry['binding-id'] === defaultArg['binding-id']
      && entry['edit-value'] === '#1234'), 'narrowing preserves the literal and its identity');
    await editLiteral('_canvas-values-style-history-row', 'keys', 'padding', 2);
    await editLiteral('_canvas-values-style-history-row', 'vals', '160px', 2);
    const probe = p.manifest.functions.find(row => row.name === '_canvas-values-surface');
    assert(probe, 'native history and repr probe belongs to the same exact receipt');
    const witness = p.manifest.functions.find(row => row.name === '_canvas-values-rule-label');
    assert(witness, 'two-item sequence witness belongs to the exact receipt');
    witnessId = witness.id;
    await page.evaluate(() => gdCaptureUIConfiguration());
    const state = await page.evaluate(() => gdUIConfigurationState());
    activation = await api(page, 'POST', '/api/ui/configuration/preview', {
      operation: 'activate',
      command: {
        'selection-id': p.manifest.roots['configuration-id'],
        'expected-preference': state.preference,
        'expected-configuration-revision': state.revision,
      },
    });
    assert(activation.ok, 'ordinary activation preview');
    const applied = await api(page, 'POST', '/api/ui/configuration/apply', activation.request);
    assert(applied.ok && applied.committed, 'ordinary selection persisted');
    await serverCalls.settle();
    // API setup deliberately happened outside the page's preference/index
    // state. A hash-only navigation does not reload either of those stores.
    phase = 'persisted-runtime';
    await page.reload();
    await page.waitForFunction(id => gdUIComponentRuntimeIdentity('canvas-values') === id
      && graphReady() && !graph.animating, activation.receipt.id, {timeout: 60000});
    await serverCalls.settle();
    const show = async id => {
      await page.evaluate(async owner => { await ensureSubtreeFor(owner); await selectFn(owner); }, id);
      await page.waitForFunction(owner => selectedFnId === owner && graphReady()
        && !graph.animating && gdGraphEditsReady(), id);
      await openInputs(page, id);
    };
    const action = name => page.getByRole('button', {name, exact: true});
    const reachable = async button => {
      await button.scrollIntoViewIfNeeded();
      await button.click({trial: true});
      assert(await button.evaluate(el => {
        const r = el.getBoundingClientRect();
        return r.width > 0 && r.height > 0 && el.contains(document.elementFromPoint(
          r.left + r.width / 2, r.top + r.height / 2));
      }), 'the center of the control receives pointer events');
    };
    phase = 'sequence-controls';
    const keys = (await readInput(page, witness.id)).occupied.find(row => row.path.join('.') === 'keys');
    const list = keys?.['edit-ref']?.id;
    assert(list, 'the copied rule has an editable key list');
    await show(list);
    for (const index of [0, 1]) {
      for (const verb of ['Edit', 'Remove', 'Recheck type', 'Constraints']) {
        await reachable(action(verb + ' item-' + index));
      }
    }
    const remove = action('Remove item-1');
    await remove.focus();
    await page.evaluate(() => setViewportZoom(viewport.zoom * 0.8));
    await reachable(remove);
    assert(await remove.evaluate(el => el === document.activeElement), 'zoom retains the focused list control');
    await remove.press('Enter');
    const removal = page.getByRole('dialog', {name: 'Remove item-1', exact: true});
    await removal.waitFor();
    await page.keyboard.press('Escape');
    await removal.waitFor({state: 'detached'});
    assert((await readInput(page, list)).occupied.some(row => row.path.join('.') === 'item-1'),
      'cancelling removal preserves the list item');
    phase = 'native-repr-history';
    await show(probe.id);
    const edit = action('Edit default');
    const row = page.locator('.structured-bound-row').filter({has: edit});
    const label = row.locator('.structured-bound-value .gd-canvas-values-personal');
    await label.waitFor();
    await row.locator('.type-inline-chip .gd-canvas-values-personal').waitFor();
    await row.locator('.arg-literal-preview svg rect[fill="#1234"]').waitFor();
    const history = row.locator('.gd-canvas-values-history-type');
    await history.nth(1).waitFor();
    assert((await history.allTextContents()).map(s => s.trim().toLowerCase()).join(',') === 'any,color',
      'the declared and effective types appear in order');
    const customWidth = await label.evaluate(el => el.offsetWidth);
    const card = page.locator('.node-overlay[data-original-fn-id="' + probe.id + '"]');
    await card.evaluate(el => { window.valuesLiveProof = {id: el.dataset.nodeId, card: el}; });
    await reachable(edit);
    await edit.evaluate(el => { valuesLiveProof.native = el; });
    phase = 'native-action';
    await edit.click();
    const popover = page.getByRole('dialog', {name: 'Edit default', exact: true});
    const input = popover.getByLabel('New value for default', {exact: true});
    await input.waitFor();
    assert((await input.inputValue()).includes('#1234'), 'the editor reopens the persisted color');
    await input.focus();
    await page.keyboard.press('Escape');
    await popover.waitFor({state: 'detached'});
    assert(await page.evaluate(() => valuesLiveProof.native.isConnected), 'cancel keeps the original edit control');
    phase = 'native-drag';
    // Escape dismissed the editor only. Close its parent input panel before
    // dragging the card underneath it, then reopen it for the live undo.
    await page.keyboard.press('Escape');
    await page.locator('.type-inline-host[data-structured-inputs]:visible').first().waitFor({state: 'hidden'});
    await reachable(card.locator('.drag-handle'));
    const handle = await page.evaluateHandle(() => valuesLiveProof.card.querySelector('.drag-handle'));
    const dragBox = await handle.asElement().boundingBox();
    assert(dragBox, 'native drag handle is measured');
    await page.evaluate(() => {
      const node = graph.nodes.get(valuesLiveProof.id);
      valuesLiveProof.beforeDrag = {x: node.x, y: node.y, zoom: viewport.zoom};
    });
    await page.mouse.move(dragBox.x + dragBox.width / 2, dragBox.y + dragBox.height / 2);
    await page.mouse.down();
    await page.mouse.move(dragBox.x + dragBox.width / 2 + 24, dragBox.y + dragBox.height / 2 + 18, {steps: 5});
    await page.mouse.up();
    const dragged = await page.evaluate(() => {
      const node = graph.nodes.get(valuesLiveProof.id);
      valuesLiveProof.dragged = {x: node.x, y: node.y};
      const before = valuesLiveProof.beforeDrag;
      return userMovedNodes.has(valuesLiveProof.id)
        && Math.abs(node.x - before.x - 24 / before.zoom) <= 1
        && Math.abs(node.y - before.y - 18 / before.zoom) <= 1;
    });
    assert(dragged, 'real pointer drag marks the native node as user positioned');
    if (process.env.GRAPHDEN_CANVAS_SCREENSHOT)
      await page.screenshot({path: process.env.GRAPHDEN_CANVAS_SCREENSHOT, fullPage: false});
    phase = 'builtin-shrink';
    await openInputs(page, probe.id);
    await label.waitFor();
    const restoreSequence = sequence;
    const undone = await undoConfiguration(page, activation);
    assert(undone.ok, 'original preference restored before measuring builtin shrink');
    activation = null;
    await page.evaluate(() => gdPrefsRefresh());
    assert(await waitFor(async () => {
      const terminal = plans.find(row => row.sequence > restoreSequence && row.component === 'canvas-values'
        && ((row.status === 200 && row.ok && row.selectionId === state.selection?.['fn-id'])
          || (row.status === 422 && row.code === 'component-missing' && row.fallback === 'builtin')));
      return terminal && await page.evaluate(({selection, missing}) => {
        const current = gdUIConfigurationState();
        return current?.selection?.['fn-id'] === selection
          && (missing ? gdUIComponentRuntimeIdentity('canvas-values') === null
            : gdUIComponentRuntimeIdentity('canvas-values') === selection);
      }, {selection: state.selection?.['fn-id'], missing: terminal.code === 'component-missing'});
    }, 60000), 'undo reaches the terminal restored selection and authorized plan');
    await page.waitForFunction(() => !document.querySelector('.gd-canvas-values-personal'));
    const restored = row.locator('.structured-bound-value .gd-canvas-values-label');
    await restored.waitFor();
    assert(await restored.evaluate((el, width) => el.offsetWidth < width, customWidth),
      'the restored label shrinks after removing the custom padding');
    assert(await page.evaluate(() => valuesLiveProof.card.isConnected
      && graph.nodes.get(valuesLiveProof.id).x === valuesLiveProof.dragged.x
      && graph.nodes.get(valuesLiveProof.id).y === valuesLiveProof.dragged.y),
      'restoring the presentation keeps the dragged card in place');
    await Promise.all(pending);
    await serverCalls.settle();
    const unexpected = unexpectedSelectiveCopyErrors(
      withoutRecoveredRootErrors(
        withoutRecoveredServerErrors(errors, serverCalls.events), rootPlans), plans, true);
    if (unexpected.length) {
      const route = (url) => {
        let path;
        try { path = new URL(url).pathname; } catch (_) { return 'other'; }
        if (path === '/api/ui/configuration/plan') return 'configuration-plan';
        if (path === '/api/ui/root/plan') return 'root-plan';
        if (path === '/api/ui/server-call') return 'server-call';
        return 'other';
      };
      console.log(
        'unexpected error counts',
        JSON.stringify({
          phase,
          count: unexpected.length,
          unexpected: unexpected.slice(0, 12).map((error) => ({
            kind: error.kind,
            route: route(error.url),
            status: Number(error.text?.match(/status of (\d{3})/)?.[1]) || null,
          })),
          plans: plans.map(({ component, status, code }) => ({ component, status, code })),
          rootPlans: rootPlans.map(({status, code}) => ({status, code})),
        }),
      );
    }
    assert(unexpected.length === 0, 'no runtime errors or unclassified console errors');
    console.log('PASS persisted canvas-values two surfaces/native ownership/measured geometry');
  } catch (error) {
    await Promise.all(pending);
    const facts = await page.evaluate(({selection, witness}) => ({
      selectedRoot: selectedFnId === witness,
      selectedRuntime: gdUIComponentRuntimeIdentity('canvas-values') === selection,
      values: document.querySelectorAll('.structured-bound-value .gd-canvas-values-personal').length,
      types: document.querySelectorAll('.arg-type-chip .gd-canvas-values-personal').length,
      sequences: document.querySelectorAll('.structured-bound-row').length,
      controls: document.querySelectorAll('button[aria-label^="Remove item-"]').length,
      fallback: document.querySelectorAll('.gd-canvas-values-label').length,
    }), {selection: activation?.receipt?.id, witness: witnessId}).catch(() => null);
    console.log('bounded canvas proof failure', JSON.stringify({phase, facts,
      errors: errors.length, plans: plans.map(({component, status, code}) => ({component, status,
        code: typeof code === 'string' && /^[a-z0-9:/-]{1,80}$/.test(code) ? code : null})),
      rootPlans: rootPlans.map(({status, code}) => ({status, code})),
      server: rootServerDiagnostic(error, serverCalls.events)}));
    if (process.env.GRAPHDEN_CANVAS_SCREENSHOT)
      await page.screenshot({path: process.env.GRAPHDEN_CANVAS_SCREENSHOT + '.failure.png'}).catch(() => {});
    throw error;
  } finally {
    try {
      if (activation?.ok) {
        const undone = await undoConfiguration(page, activation);
        assert(undone.ok, 'original configuration restored from exact receipt');
      }
      if (receipt) {
        const headers = { 'X-Graphden-Branch': receipt.request['branch-id'] };
        const r = await api(
          page,
          'POST',
          '/api/functions/delete-batch',
          { functions: receipt.manifest.functions },
          headers,
        );
        const ack = [...(r.deleted || []), ...(r['already-absent'] || [])],
          expected = new Set(receipt.manifest.functions.map((x) => x.id));
        assert(
          ack.length === expected.size &&
            new Set(ack).size === expected.size &&
            ack.every((id) => expected.has(id)),
          'only exact created canvas-values functions cleaned',
        );
        await deleteCopiedNamespaces(receipt);
      }
    } finally {
      await browser.close();
    }
  }
})().catch((e) => {
  console.error(e.name + ': ' + e.message);
  process.exitCode = 1;
});
