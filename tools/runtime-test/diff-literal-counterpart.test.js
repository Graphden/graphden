// Two graph occurrences joined as a replacement; exact source identity and
// literal presence come from the branch diff, never the label ∅.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const {createDocument} = require('./mini-dom');
const {installWindowEvents} = require('./window-events');
const document = createDocument();
const ctx = vm.createContext({console, document, localStorage: {getItem: () => null}});
ctx.window = ctx;
installWindowEvents(ctx);
const source = name => fs.readFileSync(path.join(__dirname,
  '../../resources/packages/app/editor/', name), 'utf8');
for (const name of ['editor-diff-mode.js', 'editor-diff-inspector.js', 'editor-diff-ghost.js']) {
  vm.runInContext(source(name), ctx);
}
const binding = (id, slot, text, change = 'modified') => ({'entity-name': 'input-binding',
  'entity-id': id, 'binding-id': id, 'slot-id': slot, 'source-literal': true, change,
  fields: [{field: 'value', source: text, target: 'old'}]});
ctx.fixture = {branch: 'source', byFnId: new Map([['owner', {'fn-id': 'owner', __kind: 'modified', entries: [
  binding('one-binding', 'one-slot', '∅'), binding('two-binding', 'two-slot', 'false'),
  binding('added-binding', 'added-slot', 'added', 'added-in-source'),
  binding('one-item', 'path-a', 'first'), binding('two-item', 'path-b', 'second'),
]}]]), affected: new Map()};
vm.runInContext('_gdDiffMode = fixture;', ctx);
ctx.argRowFromNode = data => data.arg;
const arg = (slot) => ({'fn-id': 'owner', 'slot-id': slot, name: 'renamed'});
const node = (id, slot) => ({id: () => id,
  data: key => key ? (key === 'type' ? 'value' : false) : {arg: arg(slot)}});
ctx.gv = {nodes: () => [node('first-use', 'one-slot'), node('second-use', 'one-slot'),
  node('other-slot', 'two-slot'), node('first-item', 'path-a'),
  node('second-item', 'path-b'), node('added', 'added-slot')], edges: () => []};
const wants = ctx._gdGhostWants();
assert.equal(wants.length, 5, 'separate uses and nested fields keep separate counterparts; additions remain additions');
assert.deepEqual(Array.from(wants, want => want.entityId),
  ['one-binding', 'one-binding', 'two-binding', 'one-item', 'two-item']);
assert.deepEqual(Array.from(wants, want => want.text), ['∅', '∅', 'false', 'first', 'second']);
assert.equal(ctx.gdDiffLiteralChange(ctx.gdDiffSlotDetails('owner')['list-slot']), null,
  'the aggregate list never borrows its first changed item literal');
const literal = ctx._gdGhostLiteralEl(wants[0], 'source');
assert.ok(literal, 'a real literal string ∅ is not confused with absent value');
assert.equal(literal.dataset.entityId, 'one-binding');
assert.equal(literal.dataset.anchorId, 'first-use');
assert.equal(literal.dataset.branch, 'source');
assert.match(literal.textContent, /read-only/);
assert.equal(literal.querySelectorAll('button,input,textarea').length, 0, 'source literal has no edit controls');
assert.equal(ctx.gdDiffWasEl(ctx.gdDiffArgDetails(arg('one-slot'))), null,
  'the replacement is not repeated as an inline there value');
const nested = ctx._gdGhostLiteralEl(wants[4], 'source');
assert.equal(nested.dataset.slotId, 'path-b');
assert.match(nested.textContent, /second/);
assert.equal(ctx._gdGhostLiteralEl({...wants[0], bindingId: 'other'}, 'source'), null);
const detail = ctx.gdDiffArgDetails(arg('one-slot'));
assert.equal(ctx.gdDiffLiteralChange({...detail, sourceLiteral: false}), null);
assert.equal(ctx.gdDiffLiteralChange({...detail, sourceRef: 'ref'}), null);
const link = ctx._gdGhostLinkEl();
ctx._gdGhostReplacementLabel(link);
assert.equal(link.querySelector('[class="gd-ghost-replacement-label"]').textContent, 'replacement');
assert.equal(ctx.gdDiffLiteralChange({change: 'modified', entityId: 'binding', sourceRef: 'ref',
  fields: [{field: 'value', source: '∅'}]}), null, 'fn-ref counterparts remain source subtrees');
(async () => {
  ctx.fetch = () => { throw Error('A literal needs no separate graph request'); };
  ctx.gv.node = () => ({position: () => ({x: 0, y: 0}), width: () => 100, height: () => 40});
  ctx.gdDiffGhostsRender(document.body);
  ctx.gv.nodes = () => [];
  ctx.gdDiffGhostsRender(document.body);
  await new Promise(resolve => setTimeout(resolve, 0));
  assert.equal(document.body.querySelectorAll('.gd-ghost-literal').length, 0,
    'old async counterpart never reappears after its occurrence is removed');

  const row = document.createElement('div');
  ctx.gdDiffMarkInputs(row, 'owner-card', 'owner');
  ctx.gv = {nodes: () => [], edges: () => []};
  const changes = ctx._gdGhostWants(row);
  assert.equal(changes.length, 4, 'changed structured fields remain visible without standalone value nodes');
  assert.ok(changes.every(change => change.anchorId === 'owner-card'));
  assert.equal(changes[0].entityId, 'one-binding');
  assert.equal(changes[0].text, '∅');
  assert.equal(row.querySelector('.arg-overlay-diff-focus').textContent, 'value: old');
  console.log('diff literal counterparts: PASS');
})().catch(error => {console.error(error); process.exitCode = 1;});
