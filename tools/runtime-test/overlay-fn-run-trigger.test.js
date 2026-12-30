'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.join(__dirname,
  '../../resources/packages/app/editor/editor-overlay-fn-rows.js'), 'utf8');
function element(tag = 'div') {
  return {tag, style: {}, dataset: {}, children: [], listeners: {}, attributes: {},
    appendChild(child) { this.children.push(child); },
    setAttribute(key, value) { this.attributes[key] = value; },
    addEventListener(name, callback) { this.listeners[name] = callback; }};
}
function fixture({signedIn = true, isNavRoot = true, depth = 0, known = true} = {}) {
  const entity = {id: 'root', name: 'selected'}, calls = [], toolbars = [], presentations = [];
  const context = vm.createContext({window: {gdCanvasGraph: {mount() {}},
    gdCanvasInheritanceGraph: {mount(owner, host, surface, facts) { presentations.push({owner, host, surface, facts}); }}},
    document: {createElement: element},
    lookups: {fnMap: new Map(known ? [['root', entity]] : [])},
    uniqueInheritancePath: () => null,
    implementationFnIds: new Set(['root']), isAuthenticated: () => signedIn,
    measureCanvasText: text => text.length * 7, displayLabel: name => name, bindFullNameHover() {}, onPreviewLeave() {},
    clearPreview() {}, attachPreviewHandlers() {}, _singleEditableIncomingArg: () => null,
    createMoreActionsTrigger(options) {
      const trigger = element('button'); trigger.buildContent = options.buildContent; return trigger;
    },
    loadRowActionsContent: (...args) => toolbars.push(args),
    showExecutePopover: (...args) => calls.push(args)});
  const verified = {status: 'available', kind: 'input-record', 'run-available': true, fields: []};
  context.window.gdStructuredInputFor = id => id === entity.id ? verified : null;
  vm.runInContext(source, context);
  const level = {depth, fns: [{fnId: 'root', name: 'selected'}], blockIsRoot: true,
    groupMaxDepth: depth};
  const ctx = {overlay: element(), nodeId: 'node', originalFnId: 'root', isNavRoot,
    fullDepth: 0, partialFns: new Set(), visibleLevels: [level],
    paint: {setRowBg() {}, fnIsHighlighted: () => false,
      applyPreviewStyle() {}, restoreStyles() {}}};
  return {context, level, ctx, entity, calls, toolbars, presentations};
}
{
  const f = fixture({depth: 1});
  f.level.fns = [{fnId: 'a', name: 'parent A'}, {fnId: 'b', name: 'parent B'}];
  const line = element();
  const cells = f.context.renderMiRow(line, f.level, 0, f.ctx);
  assert.equal(cells.size, 2, 'MI render completes without a ReferenceError');
  assert.equal(line.children.length, 2, 'MI row contains only its parent cells');
  for (const [index, cell] of line.children.entries()) {
    const bodies = cell.children.filter(child => child.className === 'gd-canvas-body-host');
    const controls = cell.children.filter(child => child.tag === 'button');
    assert.equal(cell.children.length, 2, 'each parent owns one passive body and one native actions trigger');
    assert.equal(bodies.length, 1);
    assert.equal(controls.length, 1, 'each exact parent retains its native actions trigger');
    assert.equal(cell.children.filter(child => child.className === 'fn-run-trigger').length, 0,
      'MI never gets a root Run button');
    const presentation = f.presentations[index];
    assert.equal(presentation.owner, f.ctx.overlay, 'passive label shares its exact native card lifetime');
    assert.equal(presentation.host, bodies[0]);
    assert.equal(presentation.surface, 'label');
    assert.deepEqual(Object.keys(presentation.facts), ['label'], 'only label display facts reach the graph');
    assert.equal(presentation.facts.label, f.level.fns[index].name);
    controls[0].buildContent(element());
  }
  assert.deepEqual(f.toolbars.map(args => [args[1], args[2], args[3].cardFnId]),
    [['a', 'cell', 'root'], ['b', 'cell', 'root']]);
}
for (const options of [{}, {signedIn: false}, {isNavRoot: false}, {depth: 1}, {known: false}]) {
  const f = fixture(options), line = element();
  f.context.renderSingleFnRow(line, f.level, f.ctx);
  const runs = line.children.filter(child => child.className === 'fn-run-trigger');
  const visible = !Object.keys(options).length;
  assert.equal(runs.length, visible ? 1 : 0, JSON.stringify(options));
  if (visible) {
    const run = runs[0];
    assert.equal(run.attributes['aria-label'], 'Run selected');
    let stops = 0;
    run.listeners.pointerdown({stopPropagation() { stops++; }});
    run.listeners.click({stopPropagation() { stops++; }});
    assert.equal(stops, 2, 'Run does not bubble into row expansion');
    assert.equal(f.calls.length, 1);
    assert.equal(f.calls[0][0], f.entity, 'Run uses the selected entity');
    assert.equal(f.calls[0][1], run, 'Inspector execution popover anchors to Run');
  }
}
for (const [descriptor, expected] of [
  [undefined, false], [null, false], [{status: 'unavailable'}, false],
  [{status: 'available', kind: 'input-field', 'run-available': true}, false],
  [{status: 'available', kind: 'input-record', 'run-reference-paths': []}, false],
  [{status: 'available', kind: 'input-record'}, false],
  [{status: 'available', kind: 'input-record', 'run-available': true}, true],
  [{status: 'available', kind: 'input-record', 'run-reference-paths': [['callback']]}, true],
]) {
  const f = fixture(), line = element();
  if (descriptor !== undefined) f.entity['input-type-fn-id'] = 'descriptor';
  f.context.window.gdStructuredInputFor = id => id === f.entity.id ? descriptor : null;
  f.context.renderSingleFnRow(line, f.level, f.ctx);
  assert.equal(line.children.some(child => child.className === 'fn-run-trigger'), expected, JSON.stringify(descriptor));
}
console.log('overlay fn Run trigger: MI rendering and selected-root dispatch passed');

// The sizing contract must reserve the same actual chrome as the rendered row.
{
  const f = fixture();
  f.context.document.body = {classList: {contains: () => false}};
  f.context.DRAG_HANDLE_HEIGHT = 6;
  f.context.expansionState = new Set();
  f.context.getComputedStyle = () => ({fontSize: '16px', getPropertyValue: () => ''});
  vm.runInContext(fs.readFileSync(path.join(__dirname,
    '../../resources/packages/app/editor/editor-layout.js'), 'utf8'), f.context);
  f.context.overlayCssWidth = (_token, fallback) => fallback;
  const data = {id: 'root', originalFnId: 'root', label: 'web-server', type: 'fn', isRoot: true};
  const withRun = f.context.calculateNodeSize(data).width;
  f.context.isAuthenticated = () => false;
  const withoutRun = f.context.calculateNodeSize(data).width;
  assert(withRun > withoutRun, 'Run reserves width only when actually rendered');
  f.context.isAuthenticated = () => true;
  const line = element();
  f.context.renderSingleFnRow(line, f.level, f.ctx);
  assert(withRun >= data.label.length * 7 + parseFloat(line.style.padding.split(' ')[1]) + 8,
    'selected root fits its name and the rendered Run/actions padding');
}

{
  const {createDocument} = require('./mini-dom');
  let projected = null;
  let refresh = null;
  let updated = null;
  const context = vm.createContext({document: createDocument(),
    window: {gdCanvasValuesGraph: {mount(owner, _host, surface, facts) {
      projected = {owner, surface, facts}; return {update(facts) { updated = facts; }};
    }}, gdCanvasTypeStructureGraph: {bind(owner, callback) {
      assert(owner); refresh = callback;
    }}},
    DRAG_HANDLE_HEIGHT: 6, lookups: {fnMap: new Map()}, expansionState: new Set()});
  vm.runInContext(fs.readFileSync(path.join(__dirname,
    '../../resources/packages/app/editor/editor-overlay-arg.js'), 'utf8'), context);
  vm.runInContext(fs.readFileSync(path.join(__dirname,
    '../../resources/packages/app/editor/editor-layout.js'), 'utf8'), context);
  Object.assign(context, {resolveArgType: () => 'port', expectedSlotType: () => ['refine', 'int', 'range'],
    namedRefinementPin: () => null, compactTypeChipText: () => 'port',
    refinementConstraintText: () => '1…65535', argRowFromNode: () => ({type: 'port'}),
    displayLiteralLabel: text => ({text}), truncateLabel: text => text});
  assert.throws(() => context.createTypeChip({type: 'port'}), /native overlay owner/);
  const owner = context.document.createElement('section');
  context.createTypeChip({type: 'port'}, {owner});
  assert.equal(projected.owner, owner, 'type presentation shares its native overlay lifetime');
  assert.equal(projected.surface, 'type-chip');
  assert.equal(projected.facts.label, 'port');
  assert.equal(projected.facts.secondary, '1…65535', 'semantic helper projects the exact range label');
  assert.equal(projected.facts['secondary-kind'], 'refinement');
  refresh();
  assert.equal(updated.label, 'port', 'formatter refresh updates the existing type body');
  assert.equal(updated.secondary, '1…65535', 'retained body keeps the native refinement projection');
  // Actual graph rendering and expand target identity are covered by the
  // standalone canvas-values browser fixture, not imitated by this native test.
  const data = {type: 'arg', label: '8080', argType: 'port'};
  const constrained = context.calculateNodeSize(data).width;
  context.refinementConstraintText = () => null;
  const plain = context.calculateNodeSize(data).width;
  assert(constrained > plain, 'sizing includes the wider rendered refinement line');
  context.overlayCssWidth = () => 32;
  assert(context.calculateNodeSize({...data, sourceChain: [{}]}).width >= plain + 36,
    'touch source-link reserves its actual CSS icon size');
  context.getTypeNarrowingInfo = () => ({baseTypeName: 'long-underlying-type'});
  assert(context.calculateNodeSize(data).width > plain, 'sizing also includes the narrowed base line');
}
