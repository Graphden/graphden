'use strict';

const assert = require('node:assert/strict');
const graph = require('../../resources/packages/app/ui-preview/browser-runtime.js');

const literal = (value) => ({kind: 'literal', value: graph.encode(value)});
const field = (name, expr) => ({key: graph.encode(graph.keyword(name)), expr});
const record = (...fields) => ({kind: 'record', fields});
const call = (fn) => ({kind: 'call', fn, renames: []});
const lookup = (coll, name, fallback = null) => ({
  coll, key: literal(graph.keyword(name)), default: literal(fallback),
});

function run(op, args, {format = 2, helpers = [], ...options} = {}) {
  const fn = (id, primitive, bindings) => ({
    id, primitive, env: [], aliases: [],
    args: Object.entries(bindings).map(([name, expr]) => ({name, expr})),
  });
  const plan = {
    format, primitiveAbi: 1, entries: {view: 'entry'},
    inputs: {entry: {accepted: [], required: [], destinations: []}},
    primitives: [...new Set([op, ...helpers.map((helper) => helper[1])])]
      .map((name) => ({id: name, op: name})),
    functions: [fn('entry', op, args), ...helpers.map(([id, name, bindings]) => fn(id, name, bindings))],
  };
  return graph.createRuntime(plan, options).run('view');
}

const fault = {kind: 'not-an-expression'};
const nilField = field('nil', literal(null));
const details = record(field('ready', literal(false)), field('unused', fault));
const root = record(field('details', details), nilField);
const readDetails = ['read-details', 'get', lookup(root, 'details')];

assert.equal(run('get', lookup(call('read-details'), 'ready', 'fallback'), {helpers: [readDetails]}), false);
assert.equal(run('get', lookup(root, 'nil', 'fallback')), null);
assert.equal(run('get', lookup(root, 'missing', 'fallback')), 'fallback');
assert.equal(run('count', {coll: details}), 2);
assert.throws(() => run('get', lookup(details, 'unused')), /Unsupported browser expression/);
assert.throws(() => run('const', {value: root}, {format: 1}), /Invalid browser input record/);
assert.throws(() => run('const', {value: root}, {format: 3}), /Unsupported browser graph format/);
assert.throws(() => run('count', {coll: record(nilField, nilField)}), /Duplicate browser input field/);

const serverExpr = call('compute');
const serverHelper = ['compute', 'server-call', {
  func: {kind: 'server', descriptor: 'single-read'}, arg: literal('input'),
}];
const attempts = [];
const view = run('const', {value: record(field('computed', serverExpr), nilField)}, {
  helpers: [serverHelper],
  serverCall(descriptor, value) { attempts.push([descriptor, value]); return false; },
});
const key = graph.keyword('computed');
assert.deepEqual([...view.keys()], [key, graph.keyword('nil')]);
assert.equal(attempts.length, 0);
assert.equal(view.get(key), false);
assert.deepEqual([...view.values()], [false, null]);
assert.deepEqual(attempts, [['single-read', 'input']]);
assert.throws(() => view.set(key, null), /Cannot mutate/);
assert.deepEqual(graph.decode(graph.encode(view)), new Map([[key, false], [graph.keyword('nil'), null]]));
const structuredCallback = {
  kind: 'checked-closure', fn: 'callback', slots: ['item'], required: ['item'],
  presence: [{id: 'item', kind: 'supplied', sources: []}],
};
const scopedFn = (id, frame, primitive, bindings) => ({
  id, frame, primitive, env: [], aliases: [],
  args: Object.entries(bindings).map(([name, expr]) => ({name, expr})),
});
const callback = scopedFn('callback', 'callback', 'equal?', {
  a: {kind: 'supplied', slot: 'item', type: 'any'},
  b: call('outer'),
});
callback.args.find((arg) => arg.name === 'b').present = 'outer';
const externalValue = scopedFn('outer', 'entry', 'const', {value: literal(true)});
function runCallback(entry, supplied = {}, callbackPlan = callback, helpers = []) {
  return graph.createRuntime({
    format: 2, primitiveAbi: 1, entries: {view: 'entry'},
    inputs: {entry: {structured: {
      fields: [{name: 'items', slot: 'items'}],
      presence: [
        {id: 'items', kind: 'supplied', sources: []},
        {id: 'outer', kind: 'always', sources: []},
      ],
      required: [],
    }}},
    primitives: ['map', 'const', 'equal?'].map((op) => ({id: op, op})),
    functions: [entry, externalValue, callbackPlan, ...helpers],
  }).run('view', supplied);
}
const namedMap = scopedFn('entry', 'entry', 'map', {
  coll: {kind: 'supplied', slot: 'items', type: {listOf: {anyOf: ['null', 'bool']}}},
  func: structuredCallback,
});
const mapped = runCallback(namedMap, {items: [true, false, true]});
assert.deepEqual([...mapped], [true, false, true]);
assert.throws(() => runCallback(namedMap, {items: [7]}), /does not match/);
const nestedMap = scopedFn('callback', 'callback', 'map', {
  coll: literal([true]),
  func: {...structuredCallback, fn: 'inner', slots: ['nested'], required: ['nested'],
    presence: [{id: 'nested', kind: 'supplied', sources: []}]},
});
const currentItem = scopedFn('current', 'callback', 'const', {
  value: {kind: 'supplied', slot: 'item', type: 'any'},
});
const nestedCheck = scopedFn('inner', 'inner', 'equal?', {a: call('current'), b: call('outer')});
nestedCheck.args[1].present = 'outer';
const nestedRun = item => [...runCallback(namedMap, {items: [true, false]}, nestedMap, [item, nestedCheck])].map(row => [...row]);
assert.deepEqual(nestedRun(currentItem), [[true], [false]]);
assert.throws(() => nestedRun({...currentItem, frame: 'sibling'}), /Invalid browser input frame/);
const repeatedSlots = {...structuredCallback, slots: ['item', 'second'], required: ['item', 'second'],
  presence: [...structuredCallback.presence, {id: 'second', kind: 'supplied', sources: []}]};
const repeatedCallback = scopedFn('callback', 'callback', 'equal?', {
  a: {kind: 'supplied', slot: 'item', type: 'any'},
  b: {kind: 'supplied', slot: 'second', type: 'any'},
});
const repeatedMap = scopedFn('entry', 'entry', 'map', {
  coll: namedMap.args.find((arg) => arg.name === 'coll').expr,
  func: repeatedSlots,
});
assert.deepEqual([...runCallback(repeatedMap, {items: [false, null]}, repeatedCallback)], [true, true]);
const repeatedAddress = {...repeatedSlots, slots: ['item', 'item']};
const invalidMap = {...repeatedMap, args: repeatedMap.args.map((arg) =>
  arg.name === 'func' ? {...arg, expr: repeatedAddress} : arg)};
assert.throws(() => [...runCallback(invalidMap, {items: [false]}, repeatedCallback)], /Invalid checked browser callback/);
const suppliedDefault = (fallback) => scopedFn('entry', 'entry', 'const', {
  value: {kind: 'supplied-default', slot: 'items', fallback, type: {anyOf: ['null', 'text']}},
});
assert.equal(runCallback(suppliedDefault(['string', 'Ada'])), 'Ada');
assert.equal(runCallback(suppliedDefault(['string', 'Ada']), {items: null}), null);
assert.equal(runCallback(suppliedDefault(['nil'])), null);
assert.throws(() => runCallback(suppliedDefault({kind: 'call', fn: 'other'})), /Invalid browser field default/);
assert.throws(() => runCallback(suppliedDefault(['int', 3])), /Invalid browser field default/);
const localDefault = {...suppliedDefault(['string', 'Ada']), id: 'callback', frame: 'callback'};
assert.throws(() => [...runCallback(namedMap, {items: [false]}, localDefault)], /Unsupported browser expression/);
const optionalRename = scopedFn('entry', 'entry', 'const', {
  value: {
    kind: 'optional-rename', present: 'items',
    expr: {kind: 'supplied', slot: 'items', type: {anyOf: ['null', 'bool']}},
  },
});
assert.equal(runCallback(optionalRename), null);
assert.equal(runCallback(optionalRename, {items: null}), null);
assert.equal(runCallback(optionalRename, {items: false}), false);
assert.throws(() => runCallback(optionalRename, {items: 7}), /does not match/);
assert.throws(() => run('const', {value: optionalRename.args[0].expr}, {format: 1}), /Unsupported browser expression/);
const projectedDefault = scopedFn('entry', 'entry', 'const', {
  value: {...optionalRename.args[0].expr, kind: 'projection-default', fallback: {kind: 'literal', value: ['bool', true]}},
});
assert.equal(runCallback(projectedDefault), true);
assert.equal(runCallback(projectedDefault, {items: null}), null);
assert.equal(runCallback(projectedDefault, {items: false}), false);
const opaqueMap = scopedFn('entry', 'entry', 'const', {
  value: {kind: 'supplied', slot: 'items', type: {mapOf: ['keyword', 'any']}},
});
const dictionary = new Map([[graph.keyword('ref'), 'data'], [graph.keyword('value'), false]]);
assert.equal(runCallback(opaqueMap, {items: dictionary}), dictionary);
assert.throws(() => runCallback(opaqueMap, {items: new Map([['ref', 'data']])}), /does not match/);
const escaped = runCallback(scopedFn('entry', 'entry', 'const', {value: structuredCallback}));
assert.throws(() => graph.invoke(escaped, false), /outside its invocation/);
assert.throws(() => escaped.invoke(false), /outside its invocation/);
function runRecordInput(supplied, requiredFields, required = ['config']) {
  const label = {kind: 'supplied', slot: 'label', type: 'text'};
  const config = {...field('config', record({...field('label', label), present: 'label'})), present: 'config'};
  return graph.createRuntime({
    format: 2, primitiveAbi: 1, entries: {view: 'entry'},
    inputs: {entry: {structured: {
      fields: [{name: 'config', slot: 'config', fields: [
        {name: 'label', slot: 'label', key: graph.encode(graph.keyword('label'))},
      ]}],
      presence: [
        {id: 'label', kind: 'supplied', sources: []},
        {id: 'config', kind: 'supplied-record', sources: ['label'], 'required-fields': requiredFields},
      ],
      required,
    }}},
    primitives: [{id: 'const', op: 'const'}],
    functions: [scopedFn('entry', 'entry', 'const', {value: record(config)})],
  }).run('view', supplied);
}
const configKey = graph.keyword('config');
const emptyConfig = {config: new Map()};
assert.throws(() => runRecordInput({}, []), /Missing graph input field/);
assert.deepEqual([...runRecordInput(emptyConfig, []).get(configKey).keys()], []);
assert.deepEqual([...runRecordInput({}, [], []).keys()], []);
assert.throws(() => runRecordInput(emptyConfig, ['label'], []), /Missing graph input field/);
assert.equal(runRecordInput({config: new Map([[graph.keyword('label'), 'Ada']])}, ['label'], [])
  .get(configKey).get(graph.keyword('label')), 'Ada');


const recordSlot = (name, slot, fields) => ({key: graph.encode(graph.keyword(name)), slot, fields});
const recordCallback = {
  kind: 'checked-closure', fn: 'callback', slots: [], required: ['item'],
  record: {slot: 'item', fields: [
    recordSlot('value', 'value'), recordSlot('unused', 'unused'),
    recordSlot('details', 'details', [recordSlot('flag', 'flag')]),
  ]},
  presence: [
    {id: 'value', kind: 'supplied', sources: []},
    {id: 'unused', kind: 'supplied', sources: []},
    {id: 'flag', kind: 'supplied', sources: []},
    {id: 'details', kind: 'supplied-record', sources: ['flag'], 'required-fields': ['flag']},
    {id: 'item', kind: 'supplied-record', sources: ['value', 'unused', 'details'], 'required-fields': ['value']},
  ],
};
const readRecord = scopedFn('callback', 'callback', 'const', {value: {kind: 'supplied', slot: 'value', type: 'any'}});
const recordMap = scopedFn('entry', 'entry', 'map', {func: recordCallback, coll: {kind: 'supplied', slot: 'items', type: 'any'}});
const recordValue = (fields) => new Map(fields.map(([name, value]) => [graph.keyword(name), value]));
assert.deepEqual([...runCallback(recordMap, {items: [
  recordValue([['value', null]]), recordValue([['value', false], ['details', recordValue([['flag', null]])]]),
]}, readRecord)], [null, false]);
assert.throws(() => [...runCallback(recordMap, {items: [recordValue([])]}, readRecord)], /Missing graph input field/);
assert.throws(() => [...runCallback(recordMap, {items: [recordValue([['value', null], ['details', recordValue([])]])]}, readRecord)], /Missing graph input field/);
assert.throws(() => [...runCallback(recordMap, {items: [recordValue([['unknown', null]])]}, readRecord)], /Unknown graph input field/);
const lazyMap = scopedFn('entry', 'entry', 'map', {
  func: recordCallback,
  coll: {kind: 'seq', items: [record(field('value', literal('kept')), field('unused', fault))]},
});
assert.deepEqual([...runCallback(lazyMap, {}, readRecord)], ['kept']);

const broadcastRecord = {
  kind: 'checked-closure', fn: 'callback', slots: [], required: ['left', 'right'],
  records: [
    {slot: 'left', fields: [recordSlot('value', 'first-value')]},
    {slot: 'right', fields: [recordSlot('value', 'second-value')]},
  ],
  presence: [
    {id: 'first-value', kind: 'supplied', sources: []},
    {id: 'second-value', kind: 'supplied', sources: []},
    {id: 'left', kind: 'supplied-record', sources: ['first-value'], 'required-fields': ['first-value']},
    {id: 'right', kind: 'supplied-record', sources: ['second-value'], 'required-fields': ['second-value']},
  ],
};
const readTwoRecords = scopedFn('callback', 'callback', 'equal?', {
  a: {kind: 'supplied', slot: 'first-value', type: 'any'},
  b: {kind: 'supplied', slot: 'second-value', type: 'any'},
});
const mapRecords = (closure) => scopedFn('entry', 'entry', 'map', {
  func: closure, coll: {kind: 'supplied', slot: 'items', type: 'any'},
});
assert.deepEqual([...runCallback(mapRecords(broadcastRecord), {items: [
  recordValue([['value', null]]), recordValue([['value', false]]),
]}, readTwoRecords)], [true, true]);
assert.throws(() => [...runCallback(mapRecords(broadcastRecord), {items: [recordValue([])]}, readTwoRecords)],
  /Missing graph input field/);
const repeatedRecord = {...broadcastRecord, records: [broadcastRecord.records[0], broadcastRecord.records[0]]};
assert.throws(() => [...runCallback(mapRecords(repeatedRecord), {items: [recordValue([])]}, readTwoRecords)],
  /Invalid checked browser callback record/);

const requiredName = {recordFields: [[null, 'name', 'text']]};
const formMaps = {listOf: {anyOf: ['null', requiredName]}};
const validateForm = (value) => runCallback(scopedFn('entry', 'entry', 'const', {
  value: {kind: 'validate', type: formMaps, expr: literal(value)},
}));
const validForm = new Map([[graph.keyword('name'), 'form'], ['extra', false]]);
assert.deepEqual(validateForm([null, validForm]), [null, validForm]);
assert.throws(() => validateForm([new Map()]), /does not match/);
assert.throws(() => validateForm([new Map([[graph.keyword('name'), false]])]), /does not match/);

// A filter returns the original item. Force its compiled parameter cell even
// for a constant predicate, and leave unconstrained map values deferred.
const entryPredicate = {...structuredCallback, kind: 'checked-entry-closure', entryCell: 'item'};
const entryItem = scopedFn('item', 'callback', 'const', {
  value: {kind: 'supplied', slot: 'item', type: {mapOf: ['keyword', 'any']}},
});
const constantTrue = scopedFn('callback', 'callback', 'const', {value: literal(true)});
function filterAtEntry(coll, {predicate = entryPredicate, check = entryItem, supplied = {}} = {}) {
  const entry = scopedFn('entry', 'entry', 'filter', {pred: predicate, coll});
  const plan = {
    format: 2, primitiveAbi: 1, entries: {view: 'entry'},
    inputs: {entry: {structured: {fields: [{name: 'rows', slot: 'rows'}], required: [], presence: []}}},
    primitives: ['filter', 'const'].map((op) => ({id: op, op})),
    functions: [entry, constantTrue, check],
  };
  return [...graph.createRuntime(plan).run('view', supplied)];
}
const goodRow = new Map([[graph.keyword('value'), false]]);
const suppliedRows = {kind: 'supplied', slot: 'rows', type: {listOf: 'any'}};
assert.equal(filterAtEntry(suppliedRows, {supplied: {rows: [goodRow]}})[0], goodRow);
const listItem = scopedFn('item', 'callback', 'const', {
  value: {kind: 'supplied', slot: 'item', type: {listOf: 'any'}},
});
const pair = [false];
assert.equal(filterAtEntry(suppliedRows, {check: listItem, supplied: {rows: [pair]}})[0], pair);
assert.throws(() => filterAtEntry({kind: 'seq', items: [literal(false), fault]}, {check: listItem}),
  (e) => e.fnId === 'item' && /does not match/.test(e.message));
const deferredRow = record(field('untouched', fault));
const [deferred] = filterAtEntry({kind: 'seq', items: [deferredRow]});
assert.equal(deferred.size, 1);
assert.throws(() => deferred.get(graph.keyword('untouched')), /Unsupported browser expression/);
const badRows = {kind: 'seq', items: [deferredRow, literal(new Map([['bad', 1]])), fault]};
assert.throws(() => filterAtEntry(badRows), (e) => e.fnId === 'item' && /does not match/.test(e.message));
for (const options of [
  {predicate: {...entryPredicate, entryCell: 'callback'}},
  {predicate: {...entryPredicate, entryCell: undefined}},
  {check: {...entryItem, frame: 'entry'}},
  {check: scopedFn('item', 'callback', 'const', {value: literal(true)})},
  {check: scopedFn('item', 'callback', 'const', {value: {...entryItem.args[0].expr, type: 'any'}})},
]) {
  assert.throws(() => filterAtEntry(literal([]), options), /Invalid browser callback entry cell/);
}

console.log('PASS deferred browser record fields, callback entry guards, presence, and version admission');
