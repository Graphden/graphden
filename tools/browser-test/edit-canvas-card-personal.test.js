// Actual persisted personal plans for both fn-card concerns, exact receipt
// cleanup, retained native controls and measured desktop/coarse geometry.
const {componentsForRequest, decode: decodeComponentPlanReplies} = require('./component-plan-replies');
const {chromium} = require('playwright');
const {assert, newContext, api, BASE, waitForServerHealthy, getEntities, synthArgs} = require('./edit-test-helpers');
const {undoConfiguration} = require('./configuration-undo-test-helpers');
const {unexpectedSelectiveCopyErrors} = require('./selective-copy-errors');
const {observeRootServerCalls, withoutRecoveredServerErrors, rootServerDiagnostic} = require('./root-server-call-test-helpers');
const {observeUIPlanLoads, captureLoadedUIComponents, waitForLoadedUIComponents, drainUIPlanReplies} = require('./ui-component-runtime-test-helpers');
(async () => {
  await waitForServerHealthy();
  const {browser, page} = await newContext(chromium, {boot: false});
  const copies = [], activations = [], probes = [], errors = [], plans = [], rootPlans = [], pending = [];
  const planLoads = await observeUIPlanLoads(page);
  const serverCalls = await observeRootServerCalls(page);
  const sourceRequests = planLoads.requests;
  const requestSequences = new WeakMap();
  let requestSequence = 0;
  let originalRuntimes;
  let phase = 'boot';
  await page.addInitScript(() => {
    window.canvasProofLifecycle = [];
    for (const type of ['gd-auth-changed', 'gd-graph-changed', 'focus', 'visibilitychange'])
      window.addEventListener(type, () => canvasProofLifecycle.push(type));
    document.addEventListener('DOMContentLoaded', () => {
      if (typeof gdPrefOnChange === 'function') gdPrefOnChange(key => {
        if (key === 'components') canvasProofLifecycle.push('components-preference');
      });
    }, {once: true});
  });
  page.on('pageerror', error => errors.push({kind: 'pageerror', text: error.message, stack: error.stack}));
  page.on('console', message => { if (message.type() === 'error') errors.push({kind: 'console', text: message.text(), url: message.location().url}); });
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (path === '/api/ui/root/plan') requestSequences.set(request, ++requestSequence);
    if (path === '/api/ui/configuration/plan') requestSequences.set(request, new Map(
      componentsForRequest(request.postDataJSON()).map(component => [component, ++requestSequence])));
  });
  page.on('response', response => {
    const path = new URL(response.url()).pathname;
    if (path !== '/api/ui/configuration/plan' && path !== '/api/ui/root/plan') return;
    pending.push((async () => {
      const body = await response.json().catch(() => null);
      if (path === '/api/ui/root/plan') {
        rootPlans.push({sequence: requestSequences.get(response.request()), status: response.status(),
          ok: body?.ok === true, code: body?.code, retryable: body?.retryable === true});
        return;
      }
      for (const item of decodeComponentPlanReplies(response.request().postDataJSON(), response.status(), body))
        plans.push({kind: 'plan', url: response.url(), sequence: requestSequences.get(response.request()).get(item.component),
          transportId: requestSequences.get(response.request()).values().next().value, transportStatus: response.status(),
          component: item.component, status: item.status, ok: item.body?.ok, fallback: item.body?.fallback,
          code: item.body?.code, selectionId: item.body?.['selection-id'], retryable: item.body?.retryable === true});
    })());
  });
  async function editLiteral(copy, name, slot, value, position) {
    const fn = copy.manifest.functions.find(row => row.name === name);
    assert(fn, 'exact copied helper ' + name);
    const entities = await getEntities(page, fn.id);
    const arg = synthArgs(entities).find(row => row['fn-id'] === fn.id && row.name === slot);
    assert(arg?.['binding-id'], 'own literal binding ' + slot);
    const item = position === undefined ? null : entities['list-items'].find(row => row['binding-id'] === arg['binding-id'] && row.position === position);
    assert(position === undefined || item, 'exact literal list item');
    const result = await api(page, 'PUT', '/api/entities/' + (item ? 'binding-list-item/' + item.id : 'binding/' + arg['binding-id']),
      'value=' + encodeURIComponent(JSON.stringify(value)));
    assert(result.ok || result.status === 200, 'ordinary source edit saved');
  }
  async function settleComponents(snapshot) {
    await waitForLoadedUIComponents(page, snapshot);
    await planLoads.flush();
    await drainUIPlanReplies(sourceRequests, planLoads.replies, pending, true, async names => {
      await waitForLoadedUIComponents(page, {...snapshot, names});
      await planLoads.flush();
    });
  }
  function withoutRecoveredRootErrors(input) {
    const refusals = rootPlans.filter(row => row.status === 422);
    for (const refusal of refusals) {
      assert(refusal.code === 'policy-refresh-required' && refusal.retryable
        && rootPlans.some(row => row.sequence > refusal.sequence && row.status === 200 && row.ok),
      'root policy refusal recovered by a later successful plan');
    }
    const rootErrors = input.filter(error => error.kind === 'console'
      && error.url && new URL(error.url).pathname === '/api/ui/root/plan'
      && /status of 422\b/.test(error.text || ''));
    assert(rootErrors.length === refusals.length, 'each recovered root refusal has one browser error');
    return input.filter(error => !rootErrors.includes(error));
  }
  async function select(id) {
    await page.evaluate(async id => { await ensureSubtreeFor(id); await selectFn(id); }, id);
    await page.waitForFunction(id => selectedFnId === id && graphReady() && !graph.animating
      && document.querySelector('.node-overlay[data-original-fn-id="' + id + '"]'), id, {timeout: 60000});
    await page.mouse.move(5, 5);
  }
  async function activate(copy) {
    // Direct fixture API writes do not carry the editor's mutation lifecycle.
    // Let the currently owned root query finish before changing its source.
    await serverCalls.settle();
    await page.evaluate(() => gdCaptureUIConfiguration());
    const state = await page.evaluate(() => gdUIConfigurationState());
    const preview = await api(page, 'POST', '/api/ui/configuration/preview', {operation: 'activate', command: {
      'selection-id': copy.manifest.roots['configuration-id'], 'expected-preference': state.preference,
      'expected-configuration-revision': state.revision,
    }});
    assert(preview.ok, 'persisted configuration preview');
    const applied = await api(page, 'POST', '/api/ui/configuration/apply', preview.request);
    assert(applied.ok && applied.committed, 'persisted configuration activation');
    activations.push(preview);
    phase = 'activate-' + copy.manifest.component;
    await page.evaluate(() => gdPrefsRefresh());
    await page.waitForFunction(({component, id}) => gdUIComponentRuntimeIdentity(component) === id,
      {component: copy.manifest.component, id: preview.receipt.id}, {timeout: 60000});
    await settleComponents({configuration: preview.receipt.id, names: originalRuntimes.names});
    await serverCalls.settle();
    return preview;
  }
  async function createProbe(copy, suffix, parents, extra = '') {
    const namespace = copy.manifest.namespaces.find(row => copy.manifest.functions.some(fn => fn['namespace-id'] === row.id))
      || copy.manifest.namespaces.at(-1);
    const name = 'canvas-card-' + suffix + '-' + process.pid + '-' + Date.now().toString(36);
    const created = await api(page, 'POST', '/api/entities/fn', 'name=' + name + '&namespace-id=' + namespace.id
      + '&parent-ids=' + parents.join(',') + extra);
    assert(created.ok || created.id || created.status === 200 || created.status === 201, 'owned presentation probe created');
    const fn = (await getEntities(page, name)).fns.find(row => row.name === name);
    assert(fn, 'exact created presentation probe'); probes.push(fn.id); return fn;
  }
  try {
    await page.goto(BASE + '/#app.server/web-server');
    await page.waitForFunction(() => gdPrefsReady && gdPrefOwner && gdUIConfigurationState?.()?.revision
      && graphReady() && !graph.animating, null, {timeout: 60000});
    originalRuntimes = await captureLoadedUIComponents(page);
    await settleComponents(originalRuntimes);
    await serverCalls.settle();
    assert((await api(page, 'POST', '/api/ui/configuration/prepare', {home: true})).ok, 'personal home prepared');
    const owner = await page.evaluate(() => gdPrefOwner);
    async function createCopy(component) {
      const preview = await api(page, 'POST', '/api/ui/components/create/preview', {owner, 'namespace-id': null, component});
      assert(preview.ok && preview.manifest.component === component, 'exact component preview ' + component);
      const copy = {request: preview.request, manifest: preview.manifest}; copies.push(copy);
      const applied = await api(page, 'POST', '/api/ui/components/create/apply', preview.request);
      assert(applied.ok && applied.committed, 'exact component copy ' + component);
      return copy;
    }
    const inheritance = await createCopy('canvas-inheritance');
    let metadata;
    await editLiteral(inheritance, '_body', 'attrs', {class: 'gd-canvas-inheritance-label gd-canvas-inheritance-personal'});
    await editLiteral(inheritance, '_starts-group-remaining-3', 'else', true);
    await editLiteral(inheritance, '_label-declarations', 'vals', '0 12px', 1);
    const base = await page.evaluate(async () => {
      const result = {};
      for (const name of ['const', 'add', 'env']) result[name] = (await resolveFnByName(name))?.id;
      return result;
    });
    assert(base.const && base.add && base.env, 'native primitive identities resolved');
    const mi = await createProbe(inheritance, 'mi', [base.const, base.add]);
    const groupWitness = inheritance.manifest.functions.find(row => row.name === '_starts-group-remaining-3');
    await select(groupWitness.id);
    await page.evaluate(id => {
      const card = document.querySelector('.node-overlay[data-original-fn-id="' + id + '"]');
      const run = card.querySelector('.fn-run-trigger');
      if (!run) throw new Error('native Run target missing');
      run.focus(); window.cardFocusProof = {card, run,
        group: card.querySelector('.ancestor-line[data-level="1"]').dataset.groupId};
    }, groupWitness.id);
    phase = 'personal-inheritance';
    const inheritedActivation = await activate(inheritance);
    assert(await page.evaluate(() => cardFocusProof.card.isConnected && document.activeElement === cardFocusProof.run
      && cardFocusProof.card.querySelector('.fn-run-trigger') === cardFocusProof.run
      && cardFocusProof.card.querySelector('.ancestor-line[data-level="1"]').dataset.groupId !== cardFocusProof.group),
      'actual personal grouping updates retained native row/control without losing focus');
    await select(mi.id);
    await page.waitForSelector('.node-overlay .gd-canvas-inheritance-personal', {timeout: 60000});
    assert(await page.evaluate(id => {
      const card = document.querySelector('.node-overlay[data-original-fn-id="' + id + '"]');
      const cells = [...card.querySelectorAll('.ancestor-line[data-level="1"] > span')];
      return cells.length === 2 && cells.every(cell => cell.querySelector('.gd-canvas-inheritance-personal')
        && cell.querySelector('button.more-actions-trigger'));
    }, mi.id), 'stored authorized personal plan presents both native MI cell owners');
    const anonymous = await createProbe(inheritance, 'anonymous', [base.env]);
    const renamed = await api(page, 'PUT', '/api/entities/fn/' + anonymous.id, 'name=');
    assert(renamed.ok || renamed.status === 200, 'owned row made anonymous through ordinary CRUD');
    assert(!(await getEntities(page, anonymous.id)).fns.find(row => row.id === anonymous.id)?.name,
      'exact anonymous row identity retained');
    const anonymousOwner = await createProbe(inheritance, 'anonymous-owner', [anonymous.id]);
    await select(anonymousOwner.id);
    const ancestorCard = '.node-overlay[data-original-fn-id="' + anonymousOwner.id + '"]';
    for (const [depth, id] of [[1, anonymous.id], [2, base.env]]) {
      const row = page.locator(ancestorCard + ' .ancestor-line[data-level="' + depth + '"]');
      assert((await row.textContent()).includes('env'), 'same-source display row remains visible at depth ' + depth);
      await row.locator('button.more-actions-trigger').click();
      const description = page.locator('.row-actions-popover [data-fn-id="' + id + '"] [data-action="description"]');
      await description.waitFor({state: 'visible', timeout: 60000});
      await description.click();
      await page.keyboard.press('Escape');
    }
    assert(true, 'distinct anonymous/source rows retain usable exact native action owners');
    metadata = await createCopy('canvas-metadata');
    for (const [name, cls] of [['_return-normal', 'gd-canvas-metadata-return-text'],
      ['_return-refine', 'gd-canvas-metadata-refine'], ['_lambda-body', 'gd-canvas-metadata-lambda']]) {
      await editLiteral(metadata, name, 'attrs', {class: cls + ' gd-canvas-metadata-personal'});
    }
    await editLiteral(metadata, '_effect-class', 'parts', 'gd-canvas-metadata-personal gd-canvas-metadata-effect gd-canvas-metadata-effect-', 0);
    await editLiteral(metadata, '_style-effect', 'vals', '0 12px', 1);
    const effect = await createProbe(metadata, 'effect', [base.env], '&expects-effects=' + encodeURIComponent('["network"]'));
    phase = 'personal-metadata';
    // API fixture setup changes the registry outside the page's type shell.
    // Hydrate the real authorized shell before retaining its native controls.
    await page.reload();
    await page.waitForFunction(() => gdPrefsReady && graphReady() && !graph.animating, null, {timeout: 60000});
    await select(effect.id);
    await page.waitForSelector('.node-overlay[data-original-fn-id="' + effect.id + '"] .effects-chip-env', {timeout: 60000});
    await page.evaluate(id => {
      const card = document.querySelector('.node-overlay[data-original-fn-id="' + id + '"]');
      const lambda = card.querySelector('.lambda-params-chip'); lambda.focus();
      window.metadataFocusProof = {card, lambda, effect: card.querySelector('.effects-chip-env')};
    }, effect.id);
    const metadataActivation = await activate(metadata);
    assert(await page.evaluate(expected => gdUIComponentsRoots()['canvas-inheritance-id'] === expected,
      inheritance.manifest.roots['canvas-inheritance-id']), 'second component retains the first authored component identity');
    await page.waitForFunction(() => metadataFocusProof.card.querySelector('.gd-canvas-metadata-personal')
      && metadataFocusProof.effect.querySelector('.gd-canvas-metadata-drift'), null, {timeout: 60000});
    assert(await page.evaluate(() => metadataFocusProof.card.isConnected && document.activeElement === metadataFocusProof.lambda
      && metadataFocusProof.card.querySelector('.lambda-params-chip') === metadataFocusProof.lambda
      && metadataFocusProof.card.querySelector('.effects-chip-env') === metadataFocusProof.effect),
      'actual personal metadata retains exact native lambda/effect controls and focus');
    console.log('bounded activation identities', JSON.stringify(await page.evaluate(() => ({
        inheritance: gdUIComponentRuntimeIdentity('canvas-inheritance'),
        metadata: gdUIComponentRuntimeIdentity('canvas-metadata'),
        selectedInheritance: gdUIComponentsRoots()['canvas-inheritance-id'],
        selectedMetadata: gdUIComponentsRoots()['canvas-metadata-id'], lifecycle: canvasProofLifecycle,
      }))));
    for (const dark of [false, true]) {
      await page.evaluate(dark => applyTheme(dark), dark);
      const geometry = await page.evaluate(async () => {
        for (let i = 0; i < 3; i++) await new Promise(requestAnimationFrame);
        const card = metadataFocusProof.card;
        const dims = () => JSON.stringify([...graph.nodes.values()].map(node => [node.id, node.x, node.y, nodeWidth(node), nodeHeight(node)]));
        const stable = dims(), zoom = viewport.zoom;
        let policyCalls = 0;
        const policyMethods = ['groups', 'paintBatch'];
        const originals = policyMethods.map(name => gdCanvasInheritanceGraph[name]);
        policyMethods.forEach((name, index) => { gdCanvasInheritanceGraph[name] = (...args) => {
          policyCalls++; return originals[index](...args);
        }; });
        const layout = () => new Map([...graph.nodes].map(([id, node]) => [id,
          {x: node.x, y: node.y, width: nodeWidth(node), height: nodeHeight(node)}]));
        const converged = !reflowFromMeasuredHeights(layout()) && stable === dims();
        viewport.zoom = zoom * 0.85; applyViewportTransform(); updateOverlayPositions();
        for (let i = 0; i < 2; i++) await new Promise(requestAnimationFrame);
        const zoomIndependent = stable === dims();
        viewport.zoom = zoom; applyViewportTransform(); updateOverlayPositions();
        policyMethods.forEach((name, index) => { gdCanvasInheritanceGraph[name] = originals[index]; });
        const controls = [...card.querySelectorAll('button')].filter(button => button.getBoundingClientRect().width > 0);
        const hit = controls.every(button => {
          const rect = button.getBoundingClientRect();
          const target = document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2);
          return target === button || button.contains(target);
        });
        const passive = [...card.querySelectorAll('.gd-canvas-body-host')];
        const accessible = controls.every(button => !!(button.getAttribute('aria-label') || button.textContent || button.title).trim())
          && passive.every(host => !host.querySelector('button, input, a, [tabindex]'));
        return {converged, zoomIndependent, policyCalls, hit, accessible,
          fits: card.scrollWidth <= card.clientWidth + 2, coarse: matchMedia('(pointer: coarse)').matches,
          metadata: card.querySelectorAll('.gd-canvas-metadata-personal').length};
      });
      console.log('bounded card geometry', JSON.stringify({dark, ...geometry}));
      assert(geometry.converged && geometry.zoomIndependent && geometry.policyCalls === 0
        && geometry.hit && geometry.accessible && geometry.fits,
        'native geometry/focus/a11y remain valid in ' + (dark ? 'dark' : 'light') + ' theme');
      if (process.env.GRAPHDEN_CANVAS_SCREENSHOT)
        await page.screenshot({path: process.env.GRAPHDEN_CANVAS_SCREENSHOT + (dark ? '.dark.png' : '.light.png')});
    }
    // A real authored stylesheet may omit the optional label; the native
    // details affordance, target and focus must survive that source reload.
    phase = 'hidden-personal-metadata';
    const metadataRuntimes = await captureLoadedUIComponents(page);
    await settleComponents(metadataRuntimes);
    await editLiteral(metadata, '_style-effect', 'vals', 'none', 0);
    await page.evaluate(async () => {
      window.dispatchEvent(new Event('gd-graph-changed'));
      await gdEditorRoot.component('account-menu');
      await gdCanvasMetadataGraph.reload();
    });
    await page.waitForFunction(() => getComputedStyle(metadataFocusProof.effect.querySelector('.gd-canvas-metadata-effect')).display === 'none',
      null, {timeout: 60000});
    await settleComponents(metadataRuntimes);
    const hiddenControl = await page.evaluate(() => {
      const effect = metadataFocusProof.effect, rect = effect.getBoundingClientRect();
      const mark = effect.querySelector(':scope > .canvas-metadata-control-mark');
      const box = mark.getBoundingClientRect(), style = getComputedStyle(effect);
      const target = document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2);
      return {retained: effect.isConnected && metadataFocusProof.card.querySelector('.effects-chip-env') === effect,
        focus: document.activeElement === metadataFocusProof.lambda,
        mark: !mark.closest('[data-gd-ui-style]') && box.width > 0 && box.height > 0,
        // Native CSS minimums are layout sizes; the canvas viewport scales
        // their screen boxes together with every other native control.
        minimum: effect.offsetWidth >= parseFloat(style.minWidth) && effect.offsetHeight >= parseFloat(style.minHeight),
        hit: target === effect || effect.contains(target),
        layout: [effect.offsetWidth, effect.offsetHeight], screen: [rect.width, rect.height],
        min: [parseFloat(style.minWidth), parseFloat(style.minHeight)], zoom: viewport.zoom};
    });
    console.log('bounded hidden native control', JSON.stringify(hiddenControl));
    assert(hiddenControl.retained && hiddenControl.focus && hiddenControl.mark && hiddenControl.minimum && hiddenControl.hit,
      'actual stored hidden label retains native details mark, minimum hit area and focused controls');
    if (process.env.GRAPHDEN_CANVAS_SCREENSHOT)
      await page.screenshot({path: process.env.GRAPHDEN_CANVAS_SCREENSHOT + '.hidden.png'});
    // Exercise the actual retained effect anchor, then restore its label.
    await page.locator('.node-overlay[data-original-fn-id="' + effect.id + '"] .effects-chip-env').click();
    await page.locator('.type-explainer.visible').waitFor({state: 'visible', timeout: 60000});
    await page.keyboard.press('Escape');
    phase = 'restore-visible-metadata';
    await editLiteral(metadata, '_style-effect', 'vals', 'inline-flex', 0);
    await page.evaluate(async () => {
      window.dispatchEvent(new Event('gd-graph-changed'));
      await gdEditorRoot.component('account-menu');
      await gdCanvasMetadataGraph.reload();
    });
    await page.waitForFunction(() => getComputedStyle(metadataFocusProof.effect.querySelector('.gd-canvas-metadata-effect')).display === 'inline-flex',
      null, {timeout: 60000});
    await settleComponents(metadataRuntimes);
    phase = 'restore';
    // Undo below writes through the fixture API, outside the editor mutation
    // lifecycle. Retire the old root before revoking its source so an in-flight
    // server query cannot be treated as a current consumer of the new policy.
    await page.evaluate(async () => {
      gdEditorRoot.dispose();
      await window.__gdFlushRootServerReceipts();
    });
    for (const activation of [...activations].reverse()) {
      const undone = await undoConfiguration(page, activation); assert(undone.ok, 'exact configuration restored');
      activations.pop();
    }
    await page.evaluate(() => gdPrefsRefresh());
    await page.waitForFunction(() => !document.querySelector('.gd-canvas-inheritance-personal, .gd-canvas-metadata-personal'), null, {timeout: 60000});
    await settleComponents(originalRuntimes);
    for (const [component, activation] of [['canvas-inheritance', inheritedActivation], ['canvas-metadata', metadataActivation]]) {
      assert(plans.some(row => row.component === component && row.status === 200 && row.ok
        && !row.fallback && row.selectionId === activation.receipt.id), 'actual authorized stored plan exported for ' + component);
    }
    await serverCalls.settle();
    await Promise.all(pending);
    const browserErrors = withoutRecoveredRootErrors(withoutRecoveredServerErrors(errors, serverCalls.events));
    assert(unexpectedSelectiveCopyErrors(browserErrors, plans, true).length === 0, 'no unexpected browser/source errors');
    console.log('PASS persisted canvas inheritance and metadata personal plans, native controls, geometry and restore');
  } catch (error) {
    console.log('bounded server call diagnostics', JSON.stringify(rootServerDiagnostic(error, serverCalls.events)));
    console.log('bounded card proof failure', JSON.stringify({phase, errors,
      requests: sourceRequests.slice(-32).map(({component, status, loadId, abortError, signalAborted}) =>
        ({component, status, loadId, abortError, signalAborted})),
      plans: plans.map(row => ({component: row.component, status: row.status, code: row.code}))}));
    console.log('bounded runtime diagnostics', JSON.stringify(await page.evaluate(() => ({
      ready: gdPrefsReady, status: gdUIComponentsStatus(),
      inheritance: gdUIComponentRuntimeIdentity('canvas-inheritance'),
      metadata: gdUIComponentRuntimeIdentity('canvas-metadata'),
      selectedInheritance: gdUIComponentsRoots()['canvas-inheritance-id'],
      selectedMetadata: gdUIComponentsRoots()['canvas-metadata-id'],
      lifecycle: canvasProofLifecycle,
      metadataBodies: document.querySelectorAll('.gd-canvas-metadata-personal').length,
    })).catch(() => null)));
    if (process.env.GRAPHDEN_CANVAS_SCREENSHOT)
      await page.screenshot({path: process.env.GRAPHDEN_CANVAS_SCREENSHOT + '.failure.png'});
    throw error;
  } finally {
    try {
      for (const activation of [...activations].reverse()) assert((await undoConfiguration(page, activation)).ok, 'cleanup restores exact prior configuration');
      await page.goto('about:blank');
      for (const id of [...probes].reverse()) {
        const result = await api(page, 'DELETE', '/api/entities/fn/' + id);
        assert(result.ok || result.status === 200 || result.status === 404, 'only exact presentation probe deleted');
      }
      for (const copy of [...copies].reverse()) {
        const headers = {'X-Graphden-Branch': copy.request['branch-id']};
        const result = await api(page, 'POST', '/api/functions/delete-batch', {functions: copy.manifest.functions}, headers);
        const expected = new Set(copy.manifest.functions.map(row => row.id));
        const actual = [...(result.deleted || []), ...(result['already-absent'] || [])];
        assert(actual.length === expected.size && new Set(actual).size === expected.size && actual.every(id => expected.has(id)), 'only exact created component cohort cleaned');
        for (const namespace of [...copy.manifest.namespaces].reverse()) {
          const result = await api(page, 'DELETE', '/api/entities/ns/' + namespace.id, undefined, headers);
          assert(result.ok || result.status === 200 || result.status === 404, 'only exact receipt namespace cleaned');
        }
      }
    } finally { await browser.close(); }
  }
})().catch(error => { console.error(error.name + ': ' + error.message); process.exitCode = 1; });
