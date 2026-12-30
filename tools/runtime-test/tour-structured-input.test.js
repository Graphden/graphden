'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');
const fs = require('node:fs');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname,
  '../../resources/packages/app/editor/editor-tour-structured-input.js'), 'utf8');
const samples = require('../../resources/packages/app/tour/structured-lessons.json');
for (const sample of Object.values(samples)) sample['reference-roles'] = Object.keys(sample.references || {});
const template = 'profile-template';
const lesson = {id: '43', 'template-id': template};
const legacy = {id: '15'};
const payload = {'structured-samples': samples, lessons: [legacy, lesson], 'structured-templates': {'43': template}};
const field = name => ({name, kind: 'input-field', type: 'text'});
const available = fields => ({status: 'available', 'run-available': true,
  fields: [{name: 'profile', fields}]});
const templateInput = {...available(['id', 'name', 'email'].map(field)),
  'extend-available': true, 'extend-namespace-id': null};
const childInput = available([field('id'), {...field('name'), 'bind-path': ['profile', 'name']}, field('email')]);
const childReceipt = {type: 'fn', name: 'tutorial-structured-profile', id: 'own-child', 'parent-id': template,
  'namespace-id': null, 'branch-id': 'sandbox-id', receipt: 'created'};
const sandbox = {type: 'branch', name: 'tutorial-43-test', id: 'sandbox-id', 'base-branch-id': 'main-id', receipt: 'created'};
const saved = {lessonId: '43', sandboxBranch: sandbox.name, sandboxBranchId: sandbox.id,
  sandboxBaseBranchId: sandbox['base-branch-id'], created: [sandbox, childReceipt]};

function boot() {
  let branch = 'main';
  let principalMatches = true;
  let exactBranch = true;
  let response = {id: template, 'structured-input': templateInput};
  const reads = [];
  const ctx = vm.createContext({
    API: {api_graph_entities: '/api/graph/entities', api_branches: '/api/branches'},
    addEventListener(name, fn) { if (name === 'gd-graph-changed') ctx.invalidate = fn; },
    isAuthenticated: () => true,
    _tourStartTicket: () => ({branch}),
    _tourStartCurrent: ticket => ticket?.branch === branch,
    _tourPrincipalMatches: () => principalMatches,
    _tourSessionBranch: () => branch,
    _tourOwnedBranch: state => state?.sandboxBranch,
    _tourBranchStatus: async () => exactBranch ? 'available' : 'missing',
    _tourLessons: payload, _tourState: null, _tourLoadState: () => null,
    _tourStep: () => ({creates: {type: 'fn', name: childReceipt.name, 'parent-id': template}}),
    switchToBranch() {},
    authFetch: async url => { reads.push(url); return {ok: true, json: async () => ({fns: [response]})}; },
  });
  ctx.window = ctx;
  vm.runInContext(source, ctx);
  return {ctx, reads, setBranch: name => {branch = name;}, setResponse: value => {response = value;},
    setPrincipal: value => {principalMatches = value;}, setExactBranch: value => {exactBranch = value;}};
}

async function run() {
  const t = boot();
  const scope = current => t.ctx._tourScopeStructuredLesson(payload, current || (() => true));
  assert.strictEqual(await scope(), payload);
  assert.equal(t.ctx._tourStructuredLessonProved(lesson), true);
  assert.equal(t.reads.at(-1), '/api/graph/entities?scope=subtree&root-id=' + template);

  const start = t.reads.length;
  assert.deepEqual(await Promise.all([scope(), scope(), scope()]), [payload, payload, payload]);
  assert.equal(t.reads.length, start + 1, 'overlapping checks share one pending template read');
  const stale = scope();
  t.ctx.invalidate();
  const freshRead = scope();
  assert.deepEqual(Array.from((await stale).lessons), [legacy]);
  assert.strictEqual(await freshRead, payload);
  assert.equal(t.reads.length, start + 3, 'a completed or invalidated read cannot satisfy a new check');

  const twin = {...lesson, id: '99'};
  const shared = {...payload, lessons: [lesson, twin],
    'structured-templates': {'43': template, '99': template},
    'structured-samples': {...samples, '99': {...samples['43'], child: 'another-child'}}};
  const before = t.reads.length;
  assert.strictEqual(await t.ctx._tourScopeStructuredLesson(shared, () => true), shared);
  assert.equal(t.reads.length, before + 1, 'one subtree read per distinct template within a catalogue');
  assert.equal(t.ctx._tourStructuredLessonProved(twin), true);
  await t.ctx._tourScopeStructuredLesson(shared, () => true);
  assert.equal(t.reads.length, before + 2, 'a new pass verifies the live graph again');

  const fresh = {id: '98', 'template-id': template};
  const alternate = {lessons: [fresh], 'structured-templates': {'98': template},
    'structured-samples': {'98': {child: 'exercise', fields: {title: {type: 'text', bind: true}}}}};
  t.setResponse({id: template, 'structured-input': {...templateInput, fields: [field('title')]}});
  assert.strictEqual(await t.ctx._tourScopeStructuredLesson(alternate, () => true), alternate);
  assert.equal(t.ctx._tourStructuredLessonProved(fresh), true);
  assert.deepEqual(Array.from((await t.ctx._tourScopeStructuredLesson({...alternate, 'structured-samples': {}},
    () => true)).lessons), []);

  const missingNamespace = {...templateInput};
  delete missingNamespace['extend-namespace-id'];
  for (const bad of [
    {id: 'same-name-impostor', 'structured-input': templateInput},
    {id: template, 'structured-input': missingNamespace},
    {id: template, 'structured-input': {...templateInput, 'run-available': false}},
    {id: template, 'structured-input': {...templateInput, 'extend-available': false}},
    {id: template, 'structured-input': available([field('id'), field('email')])},
  ]) {
    t.setResponse(bad);
    assert.deepEqual(Array.from((await scope()).lessons), [legacy]);
    assert.equal(t.ctx._tourStructuredLessonProved(lesson), false);
  }

  t.ctx._tourState = saved;
  t.setBranch(sandbox.name);
  t.setResponse({id: childReceipt.id, 'parent-ids': [template], 'structured-input': childInput});
  assert.strictEqual(await scope(), payload);
  assert.equal(t.reads.at(-1), '/api/graph/entities?scope=subtree&root-id=' + childReceipt.id);
  assert.equal(t.ctx._tourStructuredExtend({id: 'impostor'}), null);
  assert.equal(t.ctx._tourStructuredExtend({id: template}).name, childReceipt.name);

  const boundInput = {...available([field('id'), field('email')]),
    occupied: [{type: 'text', path: ['profile', 'name'], 'binding-id': 'binding', 'version-id': 'version'}]};
  t.setResponse({id: childReceipt.id, 'parent-ids': [template], 'structured-input': boundInput});
  assert.strictEqual(await scope(), payload, 'a fresh bound child can resume');
  t.setResponse({id: childReceipt.id, 'parent-ids': ['other'], 'structured-input': childInput});
  assert.deepEqual(Array.from((await scope()).lessons), [legacy], 'external reparent hides the sample');
  t.setResponse({id: childReceipt.id, 'parent-ids': [template], 'structured-input': childInput});
  t.ctx._tourState = {...saved, created: {}};
  assert.deepEqual(Array.from((await scope()).lessons), [legacy], 'a damaged receipt leaves other lessons available');
  t.ctx._tourState = saved;
  t.setExactBranch(false);
  assert.deepEqual(Array.from((await scope()).lessons), [legacy], 'same branch name cannot replace the receipt UUID');
  t.setExactBranch(true);
  t.setPrincipal(false);
  assert.deepEqual(Array.from((await scope()).lessons), [legacy]);
  t.setPrincipal(true);
  assert.deepEqual(Array.from((await scope(() => false)).lessons), [legacy], 'a stale catalogue load cannot advertise the lesson');

  const contactTemplate = 'contact-template';
  const contactLesson = {id: '44', 'template-id': contactTemplate};
  const contactFields = ['sender', 'recipient'].map(name => ({
    name, fields: [field('name'), {name: 'address', fields: [field('city')]}],
  }));
  const contactInput = {...templateInput, fields: contactFields};
  t.ctx._tourState = null;
  t.setBranch('main');
  t.setResponse({id: contactTemplate, 'structured-input': contactInput});
  const pairedPayload = {'structured-samples': samples, lessons: [legacy, contactLesson, lesson],
    'structured-templates': {'43': template, '44': contactTemplate}};
  assert.deepEqual(Array.from((await t.ctx._tourScopeStructuredLesson(pairedPayload, () => true)).lessons),
    [legacy, contactLesson], 'one template offer cannot authorize the other lesson');
  const impostor = {...contactLesson, 'template-id': template};
  t.setResponse({id: template, 'structured-input': contactInput});
  assert.deepEqual(Array.from((await t.ctx._tourScopeStructuredLesson({...pairedPayload, lessons: [legacy, impostor]}, () => true)).lessons),
    [legacy], 'a mismatched template cannot substitute for the known package owner');
  const occupied = side => ({type: 'text', path: [side, 'address', 'city'], 'binding-id': side, 'version-id': side});
  const boundContacts = {...contactInput, fields: contactFields.map(({name}) => ({name, fields: [field('name')]})),
    occupied: ['sender', 'recipient'].map(occupied)};
  assert.equal(t.ctx._tourStructuredMatches(samples['44'], boundContacts, true), true);
  assert.equal(t.ctx._tourStructuredMatches(samples['44'], {...boundContacts, occupied: [occupied('sender')]}, true), false);
  const optionalTemplate = 'optional-template';
  const optionalLesson = {id: '45', 'template-id': optionalTemplate};
  const optionalLabel = {...field('label'), type: ['union', 'null', 'text'],
    required: false, 'required-now?': false};
  const optionalInput = {...templateInput, fields: [optionalLabel]};
  const optionalPayload = {'structured-samples': samples, lessons: [contactLesson, optionalLesson], 'structured-templates': {'45': optionalTemplate}};
  const scopeOptional = data => t.ctx._tourScopeStructuredLesson(data, () => true);
  t.setResponse({id: optionalTemplate, 'structured-input': optionalInput});
  assert.deepEqual(Array.from((await scopeOptional(optionalPayload)).lessons), [optionalLesson]);
  const reads = t.reads.length;
  assert.deepEqual(Array.from((await scopeOptional({lessons: optionalPayload.lessons})).lessons), []);
  assert.deepEqual(Array.from((await scopeOptional({...optionalPayload, 'structured-templates': {'45': contactTemplate}})).lessons), []);
  assert.equal(t.reads.length, reads, 'missing and mismatched catalogue proofs fail before a subtree read');
  assert.equal(t.ctx._tourStructuredMatches(samples['45'], {...optionalInput, fields: [{...optionalLabel, required: true}]}, false), false);
  assert.equal(t.ctx._tourStructuredMatches(samples['45'], optionalInput, true), false, 'free label must retain its Bind offer');
  const childLabel = {...optionalLabel, 'bind-path': ['label']};
  assert.equal(t.ctx._tourStructuredMatches(samples['45'], {...optionalInput, fields: [childLabel]}, true), true);
  const boundLabel = {...optionalInput, fields: [], occupied: [
    {type: optionalLabel.type, path: ['label'], 'binding-id': 'binding', 'version-id': 'version'},
  ]};
  assert.equal(t.ctx._tourStructuredMatches(samples['45'], boundLabel, true), true, 'saved nil has an occupied field and can resume');
  assert.equal(t.ctx._tourStructuredMatches(samples['45'], boundLabel, false), false, 'the source template cannot start with a bound label');
  const optionalBranch = {...sandbox, name: 'tutorial-45-test'};
  const optionalChild = {...childReceipt, id: 'optional-child', name: 'tutorial-optional-label',
    'parent-id': optionalTemplate};
  t.ctx._tourState = {...saved, lessonId: '45', step: 7, sandboxBranch: optionalBranch.name,
    created: [optionalBranch, optionalChild]};
  t.ctx._tourLessons = optionalPayload;
  t.setBranch(optionalBranch.name);
  t.setResponse({id: optionalChild.id, 'parent-ids': [optionalTemplate], 'structured-input': boundLabel});
  assert.deepEqual(Array.from((await scopeOptional(optionalPayload)).lessons), [optionalLesson]);
  assert.equal(t.reads.at(-1), '/api/graph/entities?scope=subtree&root-id=' + optionalChild.id);
  assert.equal(t.ctx._tourStructuredChild(t.ctx._tourState, optionalTemplate), optionalChild);
  t.ctx._tourState.created[1] = {...optionalChild, 'parent-id': contactTemplate};
  assert.equal(t.ctx._tourStructuredChild(t.ctx._tourState, optionalTemplate), undefined);
  assert.deepEqual(Array.from((await scopeOptional(optionalPayload)).lessons), []);
  const wholeLesson = {id: '46', 'template-id': template};
  const wholePayload = {'structured-samples': samples, lessons: [lesson, wholeLesson], 'structured-templates': {'43': template, '46': template}};
  const boundWhole = {status: 'available', 'run-available': true, fields: [], occupied: [
    {type: {id: 'text', name: 'text', email: 'text'}, path: ['profile'], 'binding-id': 'whole', 'version-id': 'version'},
  ]};
  const wholeBranch = {...sandbox, name: 'tutorial-46-test'};
  const wholeChild = {...childReceipt, id: 'whole-child', name: 'tutorial-whole-profile'};
  t.ctx._tourState = {...saved, lessonId: '46', step: 5, sandboxBranch: wholeBranch.name, created: [wholeBranch, wholeChild]};
  t.ctx._tourLessons = wholePayload;
  t.setBranch(wholeBranch.name);
  t.setResponse({id: wholeChild.id, 'parent-ids': [template], 'structured-input': boundWhole});
  assert.deepEqual(Array.from((await t.ctx._tourScopeStructuredLesson(wholePayload, () => true)).lessons), [wholeLesson]);
  assert.equal(t.ctx._tourStructuredChild(t.ctx._tourState, template), wholeChild, 'a shared template still requires the exact lesson receipt');
  assert.equal(t.ctx._tourStructuredMatches(samples['46'], boundWhole, false), false, 'a new lesson cannot start from a prebound template');
  assert.equal(t.ctx._tourStructuredMatches(samples['46'], {...childInput, fields: [
    {...childInput.fields[0], 'bind-path': ['profile']},
  ]}, true), true);
  assert.equal(t.ctx._tourStructuredMatches(samples['46'], childInput, true), false, 'a free whole record needs its checked Bind offer');
  assert.equal(t.ctx._tourStructuredMatches(samples['46'], boundInput, true), true, 'the lesson can resume with only the name bound');
  const computedTemplate = 'computed-template';
  const computedLesson = {id: '47', 'template-id': computedTemplate};
  const computedPayload = {'structured-samples': samples, lessons: [computedLesson], 'structured-templates': {'47': computedTemplate},
    'structured-template-refs': {'47': {builder: 'builder', callback: 'callback'}}};
  const style = {name: 'style', fields: [field('suffix'),
    {...field('callback'), type: ['fn', {string: 'text'}, 'text', []], 'bind-path': ['style', 'callback']} ]};
  const profile = {name: 'profile', fields: [field('name')], 'bind-path': ['profile']};
  const initial = {status: 'available', 'extend-available': true, 'extend-namespace-id': null,
    fields: [profile, style], occupied: []};
  t.ctx._tourState = null;
  t.setBranch('main');
  t.setResponse({id: computedTemplate, 'structured-input': initial});
  assert.deepEqual(Array.from((await t.ctx._tourScopeStructuredLesson(computedPayload, () => true)).lessons), [computedLesson]);
  const noReferences = {...computedPayload, 'structured-template-refs': undefined};
  assert.deepEqual(Array.from((await t.ctx._tourScopeStructuredLesson(noReferences, () => true)).lessons), []);
  const computed = {...initial, 'run-available': true, fields: [
    {name: 'profile', kind: 'reference-inputs', fields: [profile]},
    {...style, fields: [field('suffix'), {name: 'callback', kind: 'reference-inputs',
      fields: [{...field('mark'), kind: 'input-field', required: true}]}]},
  ], occupied: [
    {path: ['profile'], 'binding-id': 'profile-binding', 'version-id': 'profile-version'},
    {path: ['style', 'callback'], 'binding-id': 'callback-binding', 'version-id': 'callback-version'},
  ]};
  const callbackBound = {...computed, fields: [profile, computed.fields[1]], occupied: [computed.occupied[1]]};
  assert.equal(t.ctx._tourStructuredMatches(samples['47'], callbackBound, true), true,
    'the callback opens Run while the plain profile can still receive its builder');
  assert.equal(t.ctx._tourStructuredMatches(samples['47'], computed, true), true);
  assert.equal(t.ctx._tourStructuredMatches(samples['47'], {...computed, fields: [
    computed.fields[0], {...style, fields: [field('suffix')]},
  ]}, true), false, 'an occupied callback must expose the expected mark');
  assert.equal(t.ctx._tourStructuredMatches(samples['47'], {...computed, 'run-available': false}, true), false);
  console.log('✓ structured tutorials: exact templates, sandbox ownership, independent and optional fields, and resume');
}

run().catch(error => { console.error(error); process.exitCode = 1; });
