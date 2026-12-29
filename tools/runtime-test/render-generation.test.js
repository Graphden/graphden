'use strict';

// Last response wins — the two async loaders behind every canvas render.
//   * editor-main.js `ensureSubtreeFor`: a subtree fetch superseded by a later
//     one (another root) or by the reload phase (`resetGraphCaches`) drops its
//     rows instead of installing them. A pre-mutation subtree landing after
//     the reload used to reinstall the OLD bindings and pin them via
//     `_subtreeRootId`.
//   * editor-render.js `renderGraph`: selecting A then B fast, with A's
//     layout answering last, drew A's graph under B's sidebar / Inspector.
// Runs under node's vm; no browser, no stack.

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const EDITOR = path.join(__dirname, '..', '..', 'resources', 'packages', 'app', 'editor');
const MAIN = fs.readFileSync(path.join(EDITOR, 'editor-main.js'), 'utf8');
const RENDER = fs.readFileSync(path.join(EDITOR, 'editor-render.js'), 'utf8');

let fails = 0;
let passes = 0;
function assert(cond, msg) {
  if (cond) { passes += 1; return; }
  fails += 1;
  console.error('  ✗ ' + msg);
}

const json = (body) => ({ ok: true, status: 200, json: () => Promise.resolve(body) });
const flush = async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); };

// A deferred fetch per URL: the test decides when (and in which order) each
// subtree answers.
function bootMain() {
  const pending = [];
  const ctx = vm.createContext({
    console,
    API: { api_graph_entities: '/api/graph/entities', api_types: '/api/types' },
    location: { pathname: '/', search: '', hash: '' },
    document: { addEventListener() {}, body: { classList: { contains: () => false } } },
    buildLookups: (g) => ({ fnMap: new Map(g.fns.map((f) => [f.id, f])) }),
    updateEntityList() {},
    graphData: null,
    lookups: null,
    richTypes: {},
    _rowActionsUseSiteArgs: new Map(),
  });
  ctx.window = ctx;
  ctx.window.addEventListener = () => {};
  ctx.fetch = (url) => new Promise((resolve) => pending.push({ url, resolve }));
  vm.runInContext(MAIN, ctx, { filename: 'editor-main.js' });
  vm.runInContext('graphData = graphShellFromTree({namespaces: [], counts: []});', ctx);
  const answer = (rootId) => {
    const i = pending.findIndex((p) => p.url.includes('root-id=' + rootId));
    if (i < 0) return;   // nothing asked for it
    const [p] = pending.splice(i, 1);
    p.resolve(json({ fns: [{ id: rootId }], slots: [], 'fn-slots': [],
                     bindings: [{ id: 'b-' + rootId, 'fn-id': rootId }], 'list-items': [] }));
  };
  const state = () => vm.runInContext('({root: _subtreeRootId, bindings: graphData.bindings.map((b) => b.id)})', ctx);
  return { ctx, answer, state, pending };
}

function bootRender() {
  const layouts = [];
  const drawn = [];
  const ctx = vm.createContext({
    console,
    document: {getElementById: () => null},
    selectedFnId: null,
    ensureSubtreeFor: async () => true,
    rebuildImplementationFnIds() {},
    anchorNodeId: null,
    previewState: new Map(),
    graph: { nodes: new Map(), edges: new Map() },
    fetchBackendLayout: () => new Promise((resolve) => layouts.push(resolve)),
  });
  ctx.window = ctx;
  vm.runInContext(RENDER, ctx, { filename: 'editor-render.js' });
  // First-render path only: record what would be drawn.
  ctx.createGraph = (nodes) => { drawn.push(nodes.map((n) => n.data.id).join(',')); };
  const layoutFor = (id) => ({ nodes: [{ data: { id } }], edges: [], layout: new Map() });
  return { ctx, layouts, drawn, layoutFor };
}

(async () => {
  console.log(' opening Run preserves the input view referenced by the card');
  {
    const m = bootMain();
    const initial = m.ctx.ensureSubtreeFor('A');
    const input = {status: 'available', fields: []};
    m.pending.shift().resolve(json({fns: [{id: 'A', 'structured-input': input}], slots: [], 'fn-slots': []}));
    assert(await initial, 'the selected subtree is installed');
    const run = m.ctx.ensureSubtreeFor('A');
    assert(m.pending.length === 0, 'Run reuses the installed subtree');
    if (m.pending.length) m.answer('A');
    assert(await run && m.ctx.gdStructuredInputFor('A') === input, 'the open disclosure remains current');
  }

  console.log(' ensureSubtreeFor: A then B, A answers last → B\'s rows stay');
  {
    const m = bootMain();
    const pa = m.ctx.ensureSubtreeFor('A');
    const pb = m.ctx.ensureSubtreeFor('B');
    await flush();
    m.answer('B');
    assert(await pb === true, 'B installed');
    m.answer('A');
    assert(await pa === false, 'A reports superseded');
    const s = m.state();
    assert(s.root === 'B' && s.bindings.join() === 'b-B', 'B pinned with B\'s rows, got ' + JSON.stringify(s));
    assert(vm.runInContext('graphData.fns.some((f) => f.id === "A")', m.ctx),
      'the overtaken fetch still adds its fn rows to the cache');
  }

  console.log(' ensureSubtreeFor: a fetch started before the reload phase is dropped');
  {
    const m = bootMain();
    const pa = m.ctx.ensureSubtreeFor('A');
    await flush();
    vm.runInContext('resetGraphCaches(); graphData = graphShellFromTree({namespaces: [], counts: []});', m.ctx);
    m.answer('A');
    assert(await pa === false, 'the pre-reload fetch is superseded');
    const s = m.state();
    assert(s.root === null && s.bindings.length === 0, 'the fresh shell keeps no stale rows, got ' + JSON.stringify(s));
    assert(!vm.runInContext('graphData.fns.some((f) => f.id === "A")', m.ctx),
      'nor stale fn rows from before the reload');
    const again = m.ctx.ensureSubtreeFor('A');
    await flush();
    m.answer('A');
    assert(await again === true && m.state().root === 'A', 'a fresh request installs');
  }

  console.log(' renderGraph: select A then B, A\'s layout answers last → B is drawn');
  {
    const r = bootRender();
    r.ctx.selectedFnId = 'A';
    const ra = r.ctx.renderGraph(true);
    await flush();   // A's layout request is out
    r.ctx.selectedFnId = 'B';
    const rb = r.ctx.renderGraph(true);
    await flush();
    assert(r.layouts.length === 2, 'two layout requests');
    assert(!r.ctx.graphRenderReady(), 'idle animation is not ready while current layout is pending');
    r.layouts[1](r.layoutFor('B'));
    await rb;
    assert(r.ctx.graphRenderReady(), 'installed current first graph is ready');
    r.layouts[0](r.layoutFor('A'));
    await ra;
    assert(r.drawn.join('|') === 'B', 'only B drawn, got ' + r.drawn.join('|'));
    assert(r.ctx.graphRenderReady(), 'older response cannot replace the completed generation');
  }

  console.log(' render readiness: failed layout stays unready; successful empty graph completes');
  {
    const r = bootRender();
    r.ctx.console = {error() {}};
    r.ctx.selectedFnId = 'A';
    assert(!r.ctx.graphRenderReady(), 'no render has completed initially');
    const failed = r.ctx.renderGraph(false);
    await flush(); r.layouts[0](null); await failed;
    assert(!r.ctx.graphRenderReady(), 'failed layout never certifies readiness');
    let installed = 0;
    r.ctx.createNodeOverlays = () => { installed++; };
    const empty = r.ctx.renderGraph(false);
    await flush(); r.layouts[1]({nodes: [], edges: [], layout: new Map()}); await empty;
    assert(installed === 1 && r.ctx.graphRenderReady(), 'empty first graph completes only after overlays installed');
  }

  console.log(' renderGraph: a superseded subtree is asked for again');
  {
    const r = bootRender();
    let calls = 0;
    r.ctx.ensureSubtreeFor = async () => { calls += 1; return calls > 1; };
    r.ctx.selectedFnId = 'A';
    const ra = r.ctx.renderGraph(true);
    await flush();
    r.layouts[0](r.layoutFor('A'));
    await ra;
    assert(calls === 2, 'retried once, got ' + calls);
    assert(r.drawn.join() === 'A', 'then drawn');
  }

  console.log(' render readiness: updates wait for their final animation callback');
  {
    const r = bootRender(), c = r.ctx;
    c.graph.nodes.set('same', {x: 0, y: 0});
    c.userMovedNodes = new Set(); c.savedUserPositions = new Map();
    c.ANIM_DURATION = 1;
    c.graphStopAnimation = () => {};
    c.graphNodeIds = () => [...c.graph.nodes.keys()];
    c.graphSetNodeData = () => {}; c.graphSetEdgeData = () => {};
    c.createNodeOverlays = () => {};
    c.reflowFromMeasuredHeights = () => false;
    c.updateOverlayPositions = () => {};
    let finish;
    c.graphAnimateNodes = () => {
      c.graph.animating = true;
      return new Promise(resolve => { finish = () => { c.graph.animating = false; resolve(); }; });
    };
    const update = c.renderGraph(false);
    let updateSettled = false;
    update.then(() => { updateSettled = true; });
    await flush(); r.layouts[0](r.layoutFor('same')); await flush();
    assert(!c.graphRenderReady(), 'installed overlays alone do not complete the update');
    assert(!updateSettled, 'render promise stays pending through the final animation');
    finish();
    assert(!c.graphRenderReady(), 'idle animation alone still lacks the final callback receipt');
    await update;
    assert(updateSettled && c.graphRenderReady(), 'render promise settles with completed current update');
    c.console = {error() {}};
    const failed = c.renderGraph(false);
    await flush(); r.layouts[1](null); await failed;
    assert(!c.graphRenderReady(), 'failed newer layout cannot reuse previous readiness');
  }

  console.log(' renderGraph: old removal animation cannot resurrect a cleared graph');
  {
    const r = bootRender();
    const c = r.ctx;
    const animations = [];
    c.graph.nodes.set('parent', {x: 0, y: 0});
    c.graph.nodes.set('old', {x: 0, y: 20});
    c.graph.edges.set('edge', {sourceId: 'parent', targetId: 'old'});
    c.graph.incoming = new Map([['old', new Set(['edge'])]]);
    c.userMovedNodes = new Set(); c.savedUserPositions = new Map();
    c.ANIM_DURATION = 1;
    c.graphStopAnimation = () => {};
    c.graphNodeIds = () => [...c.graph.nodes.keys()];
    c.graphSetNodeData = () => {}; c.graphSetEdgeData = () => {};
    c.graphRemoveNode = (id) => { c.graph.nodes.delete(id); };
    c.graphRemoveEdge = (id) => { c.graph.edges.delete(id); };
    c.graphAddNode = ({data, position}) => { c.graph.nodes.set(data.id, {data, ...position}); };
    c.graphAddEdge = () => {};
    c.getNodeOverlay = () => null; c.fadeOutOverlay = () => {};
    c.unregisterNodeOverlay = () => {};
    c.createNodeOverlays = () => {};
    c.reflowFromMeasuredHeights = () => false;
    c.updateOverlayPositions = () => {};
    c.easeInCubic = () => {};
    c.graphAnimateNodes = () => new Promise((resolve) => animations.push(resolve));
    const previous = c.renderGraph(false);
    let previousSettled = false;
    previous.then(() => { previousSettled = true; });
    await flush(); r.layouts[0](r.layoutFor('replacement')); await flush();
    assert(animations.length === 1, 'old removal is still animating');
    assert(!previousSettled && !c.graphRenderReady(), 'removal animation keeps render pending');
    c.graph.nodes.clear(); c.selectedFnId = null;
    const cleared = c.renderGraph(false);
    await flush(); r.layouts[1]({nodes: [], edges: [], layout: new Map()}); await cleared;
    assert(c.graph.edges.size === 0, 'empty first-render path removes orphan edges');
    animations[0](); await previous;
    assert(c.graph.nodes.size === 0, 'late animation does not restore replacement nodes');
    assert(previousSettled, 'superseded render promise settles after cancellation');
    assert(c.graphRenderReady(), 'late superseded animation cannot unset the empty graph receipt');
  }

  console.log(' empty overlay rebuild clears cards, edge labels and SVG');
  {
    let removed = 0; let edgesRebuilt = 0; let disposed = 0;
    const c = vm.createContext({previewState: new Map(), gv: {ready: () => false},
      renderEdges: () => { edgesRebuilt++; }});
    c.window = c;
    c.gdCanvasGraph = {dispose() { disposed++; }};
    vm.runInContext(fs.readFileSync(path.join(EDITOR, 'editor-overlay-manager.js'), 'utf8'), c);
    c.registerNodeOverlay({dataset: {nodeId: 'old'}, remove() { removed++; }});
    c.registerEdgeOverlay({dataset: {edgeId: 'old-edge'}, remove() { removed++; }});
    c.createNodeOverlays();
    assert(removed === 2, 'both node and edge label overlays removed');
    assert(disposed === 1, 'node removal retires passive canvas ownership; edge labels stay native');
    assert(edgesRebuilt === 1, 'SVG renderer runs even when graph is empty');
  }

  if (fails) { console.error(`✗ ${fails} failed, ${passes} passed`); process.exit(1); }
  console.log(`✓ ${passes} passed`);
})();
