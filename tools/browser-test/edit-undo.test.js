// The 30-second Undo (editor-undo.js), end to end against the live editor:
//   A. Extend → the toast offers "Undo: Created X" → click → the fn is gone.
//   B. Rename → Undo → the old name is back.
//   C. Extend, then reference the child from another fn → Undo is REFUSED
//      with the server's reason (409 in use) and the entry stays.
//   D. `Space u` runs the newest entry from the keyboard.
//   E. A literal bound on a slot → Undo → the slot is free again; an item
//      appended to a list → Undo → the item is gone.
//   F. ⋯ → Delete of a fn → Undo → the fn is back, reopened, bindings kept.
//   G. The Explorer's namespace rename → Undo → old name; its trash on the
//      namespace → Undo → re-created; its trash on a graph → Undo → revived.
const {chromium} = require('playwright');
const {assert, newContext, api, nodeApiJson, getEntities, nodeApi, waitForServerHealthy, submitInlineRow, BASE}
  = require('./edit-test-helpers');
const {writeInput, readInput} = require('./structured-input-helpers');
const {changeTourInput, openRowActionsFor} = require('./tutorial-tour-helpers');

const RUN_ID = String(Date.now()).slice(-6);
const CHILD = 'undo-child' + RUN_ID;
const RENAMED = 'undo-renamed' + RUN_ID;
const USER = 'undo-user' + RUN_ID;
const SCALAR = 'undo-scalar' + RUN_ID;
const LISTY = 'undo-listy' + RUN_ID;
const NS = 'undons' + RUN_ID;
const NS_RENAMED = 'undonsx' + RUN_ID;
const NSFN = 'undo-nsfn' + RUN_ID;

const createdFns = new Set();
const createdNamespaces = new Set();

async function removed(id) {
  const response = await nodeApi('GET', '/api/entities/fn/' + id);
  return response.status === 404 && (await response.json()).error === 'function-not-found';
}

async function cleanup() {
  for (const [kind, ids] of [['fn', createdFns], ['ns', createdNamespaces]]) {
    for (const id of [...ids].reverse()) {
      const result = await nodeApi('DELETE', '/api/entities/' + kind + '/' + id);
      assert(result.ok || result.status === 404, 'remove exact ' + kind + ' fixture');
    }
  }
}

// All callers act on the selected graph, including immediately after a binding
// save. Wait for its completed render before clicking the current root trigger.
async function openRowActionsOn(page, ownerName) {
  await openRowActionsFor(page, ownerName, 30000, {root: true});
}

async function extendVia(page, ownerName, childName) {
  await openRowActionsOn(page, ownerName);
  await page.waitForSelector('.row-actions-popover [data-action="extend-fn"]', {timeout: 15000});
  await page.evaluate(() => document.querySelector('.row-actions-popover [data-action="extend-fn"]')
    .dispatchEvent(new MouseEvent('click', {bubbles: true})));
  await page.waitForSelector('.arg-value-edit-popover .arg-value-edit-input', {timeout: 10000});
  const creation = page.waitForResponse(r => r.request().method() === 'POST'
    && new URL(r.url()).pathname === '/api/entities/fn');
  await page.evaluate((name) => {
    const pop = document.querySelector('.arg-value-edit-popover');
    const input = pop.querySelector('.arg-value-edit-input');
    input.value = name;
    input.dispatchEvent(new Event('input', {bubbles: true}));
    Array.from(pop.querySelectorAll('.arg-value-edit-btn')).find((b) => b.textContent.trim() === 'Save').click();
  }, childName);
  const response = await creation;
  const id = response.headers()['x-graphden-created-id'];
  assert(response.ok() && id, 'extend returned the created function identity');
  createdFns.add(id);
  await page.waitForFunction(id => selectedFnId === id && graphData?.fns.some(f => f.id === id),
    id, {timeout: 30000, polling: 200});
  return {id};
}

const undoToast = (page) => page.evaluate(() => {
  const t = document.getElementById('gd-undo-toast');
  return t ? { visible: t.classList.contains('gd-undo-toast-visible'),
               label: t.querySelector('.gd-undo-toast-label')?.textContent } : null;
});

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  let releaseDeleteTree;
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-undo — the 30-second Undo: extend / rename / refused-in-use / Space u');

  try {
    await waitForServerHealthy();

    // ------------------------------------------------------------ A
    await page.goto(BASE + '/#core.arithmetic.add');
    await page.waitForFunction(() => typeof graphData !== 'undefined'
      && (graphData?.fns || []).some((f) => f.name === 'add'), null, {timeout: 30000, polling: 100});
    const first = await extendVia(page, 'add', CHILD);
    let toast = await undoToast(page);
    assert(toast && toast.visible && toast.label === 'Created ' + CHILD,
      'the toast offers to undo the create: ' + JSON.stringify(toast));
    assert(await page.evaluate(() => gdUndoAvailable() && gdUndoLastLabel()) === 'Created ' + CHILD,
      'the journal holds the create');
    await page.click('#gd-undo-toast .gd-undo-toast-btn');
    await page.waitForFunction((name) => !(graphData?.fns || []).some((f) => f.name === name),
      CHILD, {timeout: 30000, polling: 200});
    assert(await removed(first.id), 'the created fn is deleted by Undo');
    assert(await page.evaluate(() => gdUndoAvailable()) === false, 'the entry is consumed');
    console.log('  A: extend → Undo → gone ✓');

    // ------------------------------------------------------------ B
    const child = await extendVia(page, 'add', CHILD);
    // Rename through the ⋯ → ✎ Rename popover on the child's own card.
    await page.goto(BASE + '/#core.arithmetic.' + CHILD);
    await page.waitForFunction((name) => (graphData?.fns || []).some((f) => f.name === name),
      CHILD, {timeout: 30000, polling: 200});
    await openRowActionsOn(page, CHILD);
    await page.waitForSelector('.row-actions-popover [data-action="rename-fn"]', {timeout: 15000});
    await page.evaluate(() => document.querySelector('.row-actions-popover [data-action="rename-fn"]')
      .dispatchEvent(new MouseEvent('click', {bubbles: true})));
    await page.waitForSelector('.arg-value-edit-popover .arg-value-edit-input', {timeout: 10000});
    await page.evaluate((name) => {
      const pop = document.querySelector('.arg-value-edit-popover');
      const input = pop.querySelector('.arg-value-edit-input');
      input.value = name;
      input.dispatchEvent(new Event('input', {bubbles: true}));
      Array.from(pop.querySelectorAll('.arg-value-edit-btn')).find((b) => b.textContent.trim() === 'Save').click();
    }, RENAMED);
    await page.waitForFunction((name) => (graphData?.fns || []).some((f) => f.name === name)
      && gdGraphEditsReady() && decodeURIComponent(location.hash).endsWith('.' + name)
      && [...document.querySelectorAll('.node-overlay')].some(el => el.textContent.includes(name))
      && document.querySelector('#gd-inspector')?.textContent.includes(name),
      RENAMED, {timeout: 30000, polling: 200});
    toast = await undoToast(page);
    assert(toast && toast.visible && toast.label === 'Renamed ' + CHILD + ' → ' + RENAMED,
      'the toast offers to undo the rename: ' + JSON.stringify(toast));
    await page.click('#gd-undo-toast .gd-undo-toast-btn');
    await page.waitForFunction((name) => (graphData?.fns || []).some((f) => f.name === name)
      && gdGraphEditsReady() && decodeURIComponent(location.hash).endsWith('.' + name)
      && [...document.querySelectorAll('.node-overlay')].some(el => el.textContent.includes(name))
      && document.querySelector('#gd-inspector')?.textContent.includes(name),
      CHILD, {timeout: 30000, polling: 200});
    const back = (await getEntities(page, child.id)).fns.find((f) => f.name === CHILD);
    assert(back, 'the old name is back after Undo');
    console.log('  B: rename → Undo → old name ✓');

    // ------------------------------------------------------------ C
    // A second fn referencing the child makes the child "in use": the undo
    // of its create must be refused with the server's reason, and stay.
    await page.goto(BASE + '/#core.logic.const');
    await page.waitForFunction(() => (graphData?.fns || []).some((f) => f.name === 'const'),
      null, {timeout: 30000, polling: 100});
    const user = await extendVia(page, 'const', USER);
    // Re-record a create entry for CHILD (the journal only holds this tab's
    // gestures; C exercises the refusal path, not the recording).
    await page.evaluate(([name, id]) => gdUndoRecordCreatedFn(name, id), [CHILD, child.id]);
    await writeInput(page, {action: 'bind', 'fn-id': user.id, path: ['value'], 'ref-fn-id': child.id});
    const refused = await page.evaluate(() => gdUndoLast());
    assert(refused === false, 'undo of an in-use create is refused');
    const errToast = await page.evaluate(() => {
      const t = document.querySelector('.gd-toast');
      return t ? t.textContent : '';
    });
    assert(/Could not undo/.test(errToast) && /Created/.test(errToast),
      'the refusal names the gesture and the reason: ' + JSON.stringify(errToast));
    assert(await page.evaluate(() => gdUndoAvailable()) === true, 'the refused entry stays for a retry');
    console.log('  C: in-use create → Undo refused with reason, entry kept ✓');

    // ------------------------------------------------------------ D
    // Drop the reference, then Space u undoes from the keyboard.
    await api(page, 'DELETE', '/api/entities/fn/' + user.id);
    await page.evaluate(() => document.activeElement?.blur?.());
    await page.keyboard.press(' ');
    await page.keyboard.press('u');
    await page.waitForFunction((name) => !(graphData?.fns || []).some((f) => f.name === name),
      CHILD, {timeout: 30000, polling: 200});
    assert(await removed(child.id),
      'Space u undid the create once the reference was gone');
    console.log('  D: Space u ✓');
    // …and the chord: Ctrl+Z undoes a fresh create from the canvas, while
    // the same chord inside a text field is left to the browser. (The
    // create undone above had no parent recorded — the test recorded it by
    // hand — so the editor is on NO selection now: go back to add first.)
    await page.goto(BASE + '/#core.arithmetic.add');
    await page.waitForFunction(() => (graphData?.fns || []).some((f) => f.name === 'add'),
      null, {timeout: 30000, polling: 100});
    await extendVia(page, 'add', CHILD);
    await page.waitForFunction(() => !document.body.classList.contains('editor-busy'),
      null, {timeout: 30000, polling: 100});
    await page.focus('#search-input');
    await page.keyboard.press('Control+z');
    await new Promise((r) => setTimeout(r, 800));
    assert(await page.evaluate(() => gdUndoAvailable()) === true,
      'Ctrl+Z inside a text field does not run the editor undo');
    await page.evaluate(() => document.activeElement?.blur?.());
    await page.keyboard.press('Control+z');
    await page.waitForFunction((name) => !(graphData?.fns || []).some((f) => f.name === name),
      CHILD, {timeout: 30000, polling: 200});
    // The undo then walks back to the parent (reload, then select `add`) —
    // wait for it to land, or the next navigation races it and the undo's
    // late `#…add` overrides the hash the test asked for.
    await page.waitForFunction(() => location.hash === '#core.arithmetic.add',
      null, {timeout: 30000, polling: 100});
    console.log('  D2: Ctrl+Z ✓');

    // ------------------------------------------------------------ E
    // Scalar and list inputs both record version-checked inverses.
    await page.goto(BASE + '/#core.strings.str-upper');
    await page.waitForFunction(() => (graphData?.fns || []).some((f) => f.name === 'str-upper'),
      null, {timeout: 30000, polling: 100});
    const scalar = await extendVia(page, 'str-upper', SCALAR);
    const stringId = await changeTourInput(page, SCALAR, 'string', 'Bind', 'abc');
    assert(await page.evaluate(() => gdUndoLastLabel()) === 'Bound string', 'scalar undo recorded');
    const before = (await readInput(page, scalar.id)).occupied;
    assert(before.length === 1 && before[0]['binding-id'] === stringId && before[0]['edit-value'] === 'abc',
      'the literal landed as one binding');
    await page.evaluate(() => gdUndoLast());
    const after = await readInput(page, scalar.id);
    assert(!after.occupied?.length && after.fields.some(f => f.name === 'string'), 'Undo frees the scalar input');

    await page.goto(BASE + '/#core.arithmetic.add');
    await page.waitForFunction(() => (graphData?.fns || []).some(f => f.name === 'add'),
      null, {timeout: 30000, polling: 100});
    const listy = await extendVia(page, 'add', LISTY);
    const listId = await changeTourInput(page, LISTY, 'nums', 'Bind', [7]);
    await changeTourInput(page, LISTY, 'nums', 'Edit', [7, 9], null, [7]);
    assert(await page.evaluate(() => gdUndoLastLabel()) === 'Edited nums', 'list undo recorded');
    await page.evaluate(() => gdUndoLast());
    const restored = (await readInput(page, listy.id)).occupied.find(f => f['binding-id'] === listId);
    assert(restored && JSON.stringify(restored['edit-value']) === JSON.stringify(['vector', [['int', 7]]]),
      'Undo restores the original list under the same identity');

    // ------------------------------------------------------------ F
    // The fn with the bound :string from E1 is deleted through its own
    // ⋯ → Delete (native confirm accepted) — then revived by Undo with
    // its binding intact, and reopened.
    await page.goto(BASE + '/#core.strings.' + SCALAR);
    await page.waitForFunction((name) => (graphData?.fns || []).some((f) => f.name === name),
      SCALAR, {timeout: 30000, polling: 200});
    const keptId = await changeTourInput(page, SCALAR, 'string', 'Bind', 'kept');
    await page.waitForFunction(() => !document.body.classList.contains('editor-busy'),
      null, {timeout: 30000, polling: 100});
    const keptBefore = (await readInput(page, scalar.id)).occupied;
    assert(keptBefore.some(f => f['binding-id'] === keptId && f['edit-value'] === 'kept'),
      'the binding landed before the delete');
    await openRowActionsOn(page, SCALAR);
    await page.waitForSelector('.row-actions-popover [data-action="delete-fn"]', {timeout: 15000});
    await page.evaluate(() => document.querySelector('.row-actions-popover [data-action="delete-fn"]')
      .dispatchEvent(new MouseEvent('click', {bubbles: true})));
    await page.waitForFunction((name) => !(graphData?.fns || []).some((f) => f.name === name),
      SCALAR, {timeout: 30000, polling: 200});
    assert(await removed(scalar.id), 'the fn is gone');
    toast = await undoToast(page);
    assert(toast && toast.visible && /^Deleted /.test(toast.label || ''),
      'the toast offers to undo the delete: ' + JSON.stringify(toast));
    assert(await page.evaluate(() => document.querySelectorAll('.node-overlay[data-original-fn-id]').length) === 0,
      'deleting the selected fn leaves no card behind');
    await page.waitForFunction(() => graph.nodes.size === 0 && graph.edges.size === 0
      && document.querySelectorAll('#edge-lines > *, #edge-hits > *, .edge-label-overlay').length === 0,
      null, {timeout: 30000});
    assert(await page.locator('#graph-empty-state').isVisible(),
      'deleted selection leaves a clean canvas with an Explorer hint');
    await page.click('#gd-undo-toast .gd-undo-toast-btn');
    await page.waitForFunction((name) => (graphData?.fns || []).some((f) => f.name === name),
      SCALAR, {timeout: 30000, polling: 200});
    const revivedEnts = await getEntities(page, scalar.id);
    const revived = revivedEnts.fns.find((f) => f.name === SCALAR);
    assert(revived && revived.id === scalar.id, 'the SAME fn is back (its identity, not a new row)');
    assert(revived['structured-input'].occupied.some(f => f['binding-id'] === keptId && f['edit-value'] === 'kept'),
      'the binding and its identity came back with the function');
    await page.waitForFunction((id) => selectedFnId === id, scalar.id, {timeout: 30000, polling: 200});
    assert(await page.evaluate(() => selectedFnId) === scalar.id, 'the revived fn is reopened');
    console.log('  F: ⋯ → Delete → Undo → revived with its binding ✓');

    // ------------------------------------------------------------ G
    // The Explorer's own rename / trash on a namespace and on a graph.
    await page.evaluate(() => { if (typeof clearSearch === 'function') clearSearch(); });
    await api(page, 'POST', '/api/entities/ns', 'name=' + NS);
    const nsRow = (await nodeApiJson('GET', '/api/graph/entities?scope=tree')).namespaces.find((n) => n.name === NS && !n['parent-id']);
    assert(nsRow, 'the namespace was created');
    createdNamespaces.add(nsRow.id);
    const created = await nodeApi('POST', '/api/entities/fn', 'name=' + NSFN + '&namespace-id=' + nsRow.id);
    const nsFnId = created.headers.get('X-Graphden-Created-Id');
    assert(created.ok && nsFnId, 'namespace fixture identity');
    createdFns.add(nsFnId);
    // Rows made over the API are not in the tree yet — a hash change
    // does not reload it; a real navigation does.
    await page.goto(BASE + '/?x=' + RUN_ID + '#' + NS + '.' + NSFN);
    await page.waitForFunction((name) => (graphData?.fns || []).some((f) => f.name === name),
      NSFN, {timeout: 60000, polling: 200});
    await page.waitForFunction((n) => Array.from(document.querySelectorAll('.ns-header'))
      .some((x) => x.querySelector('.ns-label')?.textContent.trim() === n), NS, {timeout: 30000, polling: 200});
    const nsHeader = (name) => page.evaluate((n) => {
      const h = Array.from(document.querySelectorAll('.ns-header'))
        .find((x) => x.querySelector('.ns-label')?.textContent.trim() === n);
      return h ? true : false;
    }, name);
    // The early tree may still have inert authoring controls. Resolve the
    // current row and wait for an actionable rename instead of bypassing it.
    await page.locator('.ns-header[data-ns-path="' + NS + '"] .ns-edit-btn').click({timeout: 30000});
    await submitInlineRow(page, NS_RENAMED);
    await page.waitForFunction((n) => Array.from(document.querySelectorAll('.ns-header'))
      .some((x) => x.querySelector('.ns-label')?.textContent.trim() === n), NS_RENAMED, {timeout: 30000, polling: 200});
    toast = await undoToast(page);
    assert(toast && toast.visible && toast.label === 'Renamed namespace ' + NS + ' → ' + NS_RENAMED,
      'the toast offers to undo the namespace rename: ' + JSON.stringify(toast));
    await page.click('#gd-undo-toast .gd-undo-toast-btn');
    await page.waitForFunction((n) => Array.from(document.querySelectorAll('.ns-header'))
      .some((x) => x.querySelector('.ns-label')?.textContent.trim() === n), NS, {timeout: 30000, polling: 200});
    // The old label can be painted before Undo's refresh has finished.
    // Browser clicks cannot reach inert Explorer rows until it completes;
    // page.evaluate(...click()) can, so keep this test on the user path.
    await page.waitForFunction(() => _graphRefreshDepth === 0 && !_gdUndoBusy,
      null, {timeout: 30000, polling: 100});
    assert(await nsHeader(NS) && !(await nsHeader(NS_RENAMED)), 'the old namespace name is back');
    console.log('  G1: namespace rename → Undo → old name ✓');

    // … delete its graph through the Explorer's trash (the fn row's ✕).
    // The reload after the undo can leave the namespace folded (its fn
    // leaves are lazy) — open it, then wait for the row and its trash.
    const openNsRow = async () => {
      const visible = await page.evaluate((n) => !!Array.from(document.querySelectorAll('#entity-list .entity-item'))
        .find((e) => e.querySelector('.name')?.textContent.trim() === n)?.querySelector('.ns-delete-btn'), NSFN);
      if (visible) return;
      await page.evaluate((n) => {
        const h = Array.from(document.querySelectorAll('.ns-header'))
          .find((x) => x.querySelector('.ns-label')?.textContent.trim() === n);
        h?.querySelector('.ns-label')?.click();
      }, NS);
    };
    await page.waitForFunction((n) => Array.from(document.querySelectorAll('.ns-header'))
      .some((x) => x.querySelector('.ns-label')?.textContent.trim() === n), NS, {timeout: 30000, polling: 200});
    await openNsRow();
    await page.waitForFunction((n) => !!Array.from(document.querySelectorAll('#entity-list .entity-item'))
      .find((e) => e.querySelector('.name')?.textContent.trim() === n)?.querySelector('.ns-delete-btn'),
    NSFN, {timeout: 30000, polling: 200});
    // Hold the delete's graph refresh after the write succeeds. The Undo
    // button is already offered then; its inverse must wait for that refresh
    // instead of racing a second initGraph against the first one.
    const deleteTreeRelease = new Promise((resolve) => { releaseDeleteTree = resolve; });
    let sawDeleteTree;
    const deleteTreeHeld = new Promise((resolve) => { sawDeleteTree = resolve; });
    let holdNextTree = true;
    let heldTreeRequest;
    const treeRoute = (url) => url.pathname.endsWith('/api/graph/entities')
      && url.searchParams.get('scope') === 'tree';
    await page.route(treeRoute, async (route) => {
      if (!holdNextTree) return route.continue();
      holdNextTree = false;
      heldTreeRequest = route.request();
      sawDeleteTree();
      await deleteTreeRelease;
      await route.continue();
    });
    let reviveRequests = 0;
    page.on('request', (request) => {
      if (request.method() === 'POST' && /\/api\/entities\/fn\/[^/]+\/revive(?:\?|$)/.test(request.url())) {
        reviveRequests++;
      }
    });
    await page.locator('#entity-list .entity-item').filter({has: page.locator('.name', {hasText: NSFN})})
      .locator('.ns-delete-btn').click();
    let heldTreeTimeout;
    await Promise.race([
      deleteTreeHeld,
      new Promise((_, reject) => {
        heldTreeTimeout = setTimeout(() => reject(new Error('delete graph refresh did not start')), 15000);
      }),
    ]).finally(() => clearTimeout(heldTreeTimeout));
    await page.waitForFunction(() => gdUndoLastLabel()?.startsWith('Deleted '),
      null, {timeout: 30000, polling: 100});
    toast = await undoToast(page);
    assert(toast && toast.visible && /^Deleted /.test(toast.label || ''),
      'the toast offers to undo the Explorer delete: ' + JSON.stringify(toast));
    assert(await page.evaluate(() => gdUndoAvailable() && gdUndoLastLabel()?.startsWith('Deleted ')),
      'the Explorer delete is the current, runnable Undo entry');
    await page.click('#gd-undo-toast .gd-undo-toast-btn');
    await page.waitForFunction(() => _gdUndoBusy, null, {timeout: 5000, polling: 50});
    await page.waitForTimeout(500);
    const revivedBeforeRefresh = reviveRequests;
    const treeResponse = page.waitForResponse((response) => response.request() === heldTreeRequest,
      {timeout: 30000});
    releaseDeleteTree();
    await treeResponse;
    assert(revivedBeforeRefresh === 0, 'Undo waits for the preceding graph refresh');
    await page.waitForFunction((n) => (graphData?.fns || []).some((f) => f.name === n), NSFN, {timeout: 30000, polling: 200});
    await page.waitForFunction(() => _graphRefreshDepth === 0 && !_gdUndoBusy,
      null, {timeout: 30000, polling: 100});
    assert((await getEntities(page, nsFnId)).fns.some((f) => f.name === NSFN),
      'the Explorer delete Undo revived the server row');
    console.log('  G2: Explorer trash on a graph → Undo → revived ✓');

    // … then empty the namespace for real and delete IT; Undo re-creates it.
    await api(page, 'DELETE', '/api/entities/fn/' + nsFnId);
    await page.evaluate(() => { if (typeof initGraph === 'function') return initGraph(); });
    await page.waitForFunction(() => !document.body.classList.contains('editor-busy'), null, {timeout: 30000, polling: 100});
    await page.evaluate((n) => {
      const h = Array.from(document.querySelectorAll('.ns-header'))
        .find((x) => x.querySelector('.ns-label')?.textContent.trim() === n);
      h.querySelector('.ns-delete-btn').click();
    }, NS);
    await page.waitForFunction((n) => !Array.from(document.querySelectorAll('.ns-header'))
      .some((x) => x.querySelector('.ns-label')?.textContent.trim() === n), NS, {timeout: 30000, polling: 200});
    toast = await undoToast(page);
    assert(toast && toast.visible && toast.label === 'Deleted namespace ' + NS,
      'the toast offers to undo the namespace delete: ' + JSON.stringify(toast));
    await page.click('#gd-undo-toast .gd-undo-toast-btn');
    await page.waitForFunction((n) => Array.from(document.querySelectorAll('.ns-header'))
      .some((x) => x.querySelector('.ns-label')?.textContent.trim() === n), NS, {timeout: 30000, polling: 200});
    const restoredNs = (await nodeApiJson('GET', '/api/graph/entities?scope=tree')).namespaces
      .find(n => n.name === NS && !n['parent-id']);
    assert(restoredNs?.id, 'the namespace is back');
    createdNamespaces.add(restoredNs.id);
    console.log('  G3: namespace delete → Undo → re-created ✓');

    console.log('PASS');
  } catch (e) {
    releaseDeleteTree?.();
    console.error('FAIL:', e.message);
    try {
      console.error('  undo state: ' + JSON.stringify(await page.evaluate(() => ({
        busy: _gdUndoBusy, available: gdUndoAvailable(), label: gdUndoLastLabel(),
        refreshDepth: _graphRefreshDepth, selectedFnId,
        toastVisible: document.getElementById('gd-undo-toast')?.classList.contains('gd-undo-toast-visible'),
        graphHasFn: (graphData?.fns || []).some((f) => f.name.startsWith('undo-nsfn')),
      }))));
      console.error('  server fn: ' + JSON.stringify((await getEntities(page, NSFN)).fns
        .filter((f) => f.name === NSFN).map((f) => ({id: f.id, name: f.name}))));
      await page.screenshot({path: '/tmp/edit-undo-fail.png'});
      console.error('  overlays: ' + JSON.stringify(await page.evaluate(() =>
        Array.from(document.querySelectorAll('.node-overlay')).map((o) =>
          [o.dataset.fnName, o.textContent.trim().slice(0, 30), !!o.querySelector('button.more-actions-trigger')]))));
      console.error('  hash: ' + await page.evaluate(() => location.hash));
      console.error('  ns headers: ' + JSON.stringify(await page.evaluate(() =>
        Array.from(document.querySelectorAll('.ns-header')).slice(0, 12).map((h) => h.querySelector('.ns-label')?.textContent.trim()))));
      console.error('  entity rows: ' + JSON.stringify(await page.evaluate(() =>
        Array.from(document.querySelectorAll('#entity-list .entity-item')).slice(0, 6).map((e) => [e.querySelector('.name')?.textContent.trim(), !!e.querySelector('.ns-delete-btn')]))));
    } catch (_) { /* best effort */ }
    process.exitCode = 1;
  } finally {
    try { await browser.close(); } finally { await cleanup(); }
  }
})();
