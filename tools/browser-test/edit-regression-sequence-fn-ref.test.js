// A list-valued input supplied by a function must produce a visible
// edge and a separate card for the referenced function. The original
// regression dropped that card even though the reference was persisted.
// Build the list and its caller here so no examples package is required.
//
// Run from this directory:  node edit-regression-sequence-fn-ref.test.js
// Exit code 0 = PASS, 1 = FAIL.

const { chromium } = require('playwright');
const { assert, newContext, api, getEntities, deleteFnByName } =
  require('./edit-test-helpers');
const {readInput, writeInput} = require('./structured-input-helpers');

const LIST_FN = 'test-regr-seq-list';
const STR_FN = 'test-regr-seq-str';
const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';

(async () => {
  const { browser, page } = await newContext(chromium, {boot: false});
  console.log('regression — list input bound to a function must produce an edge');
  try {
    // The str fn refs the list fn, so it has to go first.
    await deleteFnByName(page, STR_FN);
    await deleteFnByName(page, LIST_FN);

    const listEnts = await getEntities(page, 'list');
    const listBase = listEnts.fns.find((f) => f.name === 'list' && !f['parent-ids']?.length);
    const strEnts = await getEntities(page, 'str');
    const strBase = strEnts.fns.find((f) => f.name === 'str' && !f['parent-ids']?.length);
    assert(listBase && strBase, ':list and :str base fns resolved');

    await api(page, 'POST', '/api/entities/fn',
              'name=' + LIST_FN + '&parent-ids=' + listBase.id);
    const listFn = (await getEntities(page, LIST_FN)).fns.find((f) => f.name === LIST_FN);
    assert(listFn, LIST_FN + ' created');

    const items = ['a', 'b', 'c'];
    await writeInput(page, {action: 'bind', 'fn-id': listFn.id, path: ['items'], value: items});
    const listRun = await api(page, 'POST', '/api/execute', {'fn-id': listFn.id, args: {}});
    assert(listRun.status === 'succeeded' && JSON.stringify(listRun.result) === JSON.stringify(items),
      'the stored list returns all three items in order');

    await api(page, 'POST', '/api/entities/fn',
              'name=' + STR_FN + '&parent-ids=' + strBase.id);
    const strFn = (await getEntities(page, STR_FN)).fns.find((f) => f.name === STR_FN);
    assert(strFn, STR_FN + ' created');
    const receipt = await writeInput(page,
      {action: 'bind', 'fn-id': strFn.id, path: ['parts'], 'ref-fn-id': listFn.id});

    // Distinguish a missing layout edge from a failed reference write.
    const stored = await readInput(page, strFn.id);
    const reference = stored.occupied.find(field => field.path.length === 1 && field.path[0] === 'parts');
    assert(reference && reference['edit-ref']?.id === listFn.id
      && reference['binding-id'] === receipt['binding-id'] && reference['version-id'] === receipt['version-id'],
      'the parts reference points to the exact list function');

    await page.goto(BASE + '/#' + STR_FN);
    await page.waitForFunction(
      () => graphReady() && !!document.querySelector('button.more-actions-trigger')
            && !graph.animating,
      null, { timeout: 20000, polling: 100 });
    // The ref's subtree loads async AFTER the root card's graphReady
    // gate, so a single read races it. Poll for the shape instead.
    await page.waitForFunction(
      () => graphReady()
            && graphView.nodeList().filter((n) => n.data.originalFnId).length >= 2
            && graphView.edgeList().some((e) => e.data.argName === 'parts'),
      null, { timeout: 15000, polling: 100 });

    const snapshot = await page.evaluate(() => ({
      fnNodes: graphView.nodeList().filter((n) => n.data.originalFnId)
                 .map((n) => ({ id: n.data.id, label: (n.data.label || '').trim(), orig: n.data.originalFnId })),
      edges: graphView.edgeList().map((e) => ({
        arg: e.data.argName, source: e.data.source, target: e.data.target })),
    }));

    const partsEdges = snapshot.edges.filter((e) => e.arg === 'parts');
    assert(partsEdges.length === 1,
           'exactly one `parts` edge leaves the root card, got '
           + JSON.stringify(snapshot.edges.map((e) => e.arg)));

    const rootNode = snapshot.fnNodes.find((n) => n.orig === strFn.id);
    const listNode = snapshot.fnNodes.find((n) => n.orig === listFn.id);
    assert(rootNode, 'the root card is present');
    assert(listNode,
           'the bound list renders its OWN card (this is the regression), cards: '
           + JSON.stringify(snapshot.fnNodes.map((n) => n.label)));

    const edge = partsEdges[0];
    assert(edge.target === listNode.id, 'the parts edge ends on the referenced list card');
    assert(edge.source === rootNode.id && edge.source.startsWith('fn-' + strFn.id),
           'the `parts` edge starts at the root card, got ' + edge.source);

    console.log('  ✓ parts edge present, ' + snapshot.fnNodes.length + ' fn-cards: '
                + JSON.stringify(snapshot.fnNodes.map((n) => n.label)));
    console.log('regression-sequence-fn-ref — PASS');
  } catch (e) {
    console.error('regression-sequence-fn-ref — FAIL:', e.message);
    process.exitCode = 1;
  } finally {
    try {
      await deleteFnByName(page, STR_FN);
      await deleteFnByName(page, LIST_FN);
    } catch (_) { /* cleanup best-effort; the leak check reports it */ }
    await browser.close();
  }
})();
