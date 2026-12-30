'use strict';
// The authorized input record omits secret fields. Neither Run nor a
// filtered history panel may recover them from an execution row.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {createDocument, MiniElement} = require('./mini-dom');
const {installHtmlParser} = require('./inspector-graph-fixture');

const shell = '<div class="execute-popover-body"></div><button class="execute-run-btn"></button>'
  + '<button class="execute-cancel-btn"></button><input class="execute-persist-checkbox"></input>'
  + '<div class="execute-result-host"></div>';
const history = '<button class="execute-history-repeat-btn" data-execution-id="run"></button>'
  + '<button class="execute-history-hash" data-graph-hash="source"></button>'
  + '<button class="execute-history-secrets-toggle" data-secrets="0"></button>';
const basis = {'branch-id': 'branch', 'graph-hash': 'source', slots: {label: 'visible'}};
const row = {id: 'run', 'fn-id': 'owner', 'branch-id': 'branch', 'graph-hash': 'source', status: 'succeeded',
  args: [{'slot-id': 'visible', value: 'restored', items: []}]};
const flush = () => new Promise(resolve => setImmediate(resolve));

async function mount(descriptor) {
  const doc = createDocument();
  installHtmlParser(doc);
  MiniElement.prototype.append = function(...children) {
    for (const child of children) this.appendChild(child);
  };
  MiniElement.prototype.replaceWith = function(next) {
    this.parentNode.insertBefore(next, this);
    this.remove();
  };
  for (const id of ['gd-insp-run-host', 'gd-insp-runs']) {
    const host = doc.createElement('div');
    host.id = id;
    doc.body.appendChild(host);
  }
  const requests = [];
  let saved = row;
  let current = true;
  const ctx = vm.createContext({
    document: doc, Event, requestAnimationFrame() {},
    isAuthenticated: () => true,
    dereferenceType: type => type,
    renderSubmitSpinner: () => doc.createElement('div'),
    lookups: {fnMap: new Map([['owner', {id: 'owner'}]])},
    API: {api_execute_id: id => '/api/execute/' + id, api_graph_entities: '/api/graph/entities'},
    gdStructuredInputFor: id => id === 'owner' ? descriptor : null,
    openFnPicker: options => { ctx.picker = options; },
    async authFetch(url) {
      requests.push(url);
      if (url.startsWith('/partials/execute-popover?')) return {ok: true, text: async () => shell};
      if (url.startsWith('/partials/execute-history?')) return {ok: true, text: async () => history};
      if (url === '/api/execute/run') return {ok: true, json: async () => saved};
      if (url === '/api/graph/entities?scope=subtree&root-id=owner') {
        return {ok: true, json: async () => ({fns: [{id: 'owner', 'structured-input': descriptor}]})};
      }
      throw new Error('Unexpected request: ' + url);
    },
  });
  ctx.window = ctx;
  for (const file of ['editor-execute-inputs.js', 'editor-execute-history.js', 'editor-execute.js']) {
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../../resources/packages/app/editor', file), 'utf8'), ctx);
  }
  await ctx.gdMountRunPane('owner', {isCurrent: () => current});
  await flush();
  const find = selector => doc.querySelector(selector);
  return {ctx, find, requests, setRow(value) { saved = value; }, invalidate() { current = false; },
    async click(selector) { find(selector).click(); await flush(); }};
}

(async () => {
  const record = {kind: 'input-record', status: 'available', fields: []};
  const repeat = '.execute-history-repeat-btn';
  const hash = '.execute-history-hash';
  const secrets = '.execute-history-secrets-toggle';
  {
    const t = await mount(record);
    const body = t.find('.execute-popover-body');
    assert.match(body.textContent, /unavailable/i);
    assert.doesNotMatch(body.textContent, /secret|token|function picker/i);
    for (const tag of ['input', 'textarea', 'button', 'select']) assert.equal(body.querySelector(tag), null);
    assert.equal(t.find('.execute-run-btn').disabled, true, 'concealed inputs cannot be submitted');
    await t.click('.execute-run-btn');
    assert.equal(t.find(repeat), null, 'no authorized Repeat basis');
    await t.click(hash);
    await t.click(secrets);
    assert.equal(t.find(repeat), null, 'filters cannot make missing Repeat authority appear');
    assert.equal(t.requests.length, 4, 'only a shell and three history reads');
    assert(t.requests.every(url => url.startsWith('/partials/execute-')));
  }
  {
    const t = await mount({...record, 'run-reference-paths': [['callback']],
      fields: [{kind: 'input-field', name: 'callback', type: ['fn', ['text'], 'text'], required: true}]});
    assert.equal(t.find('.execute-run-btn').disabled, false);
    const picker = t.find('.execute-popover-body button');
    assert.equal(picker.getAttribute('aria-label'), 'Choose function for callback');
    picker.click();
    assert.deepEqual([...t.ctx.picker.excludeIds], ['owner']);
    t.ctx.picker.onPick({id: 'other', name: 'formatter'});
    assert.equal(t.find('.execute-popover-body button').textContent, 'formatter');
    assert.equal(t.find('.execute-popover-body textarea'), null, 'a callable uses a picker, never a secret text field');
  }
  {
    const t = await mount({...record, 'run-available': true, 'run-repeat': basis,
      fields: [{kind: 'input-field', name: 'label', type: 'text', required: true}]});
    const draft = t.find('textarea');
    for (const filter of [hash, secrets]) {
      const previous = t.find(repeat);
      await t.click(filter);
      assert.equal(previous.isConnected, false, 'filter replaces the old history panel');
      assert(t.requests.at(-1).includes('graph-hash=source'));
      if (filter === secrets) assert(t.requests.at(-1).includes('secrets=1'));
      draft.value = 'draft';
      await t.click(repeat);
      assert.equal(draft.value, 'restored', 'rebuilt panel restores through the current authorized form');
    }
    for (const invalid of [{...row, 'tainted?': true},
      {...row, args: [...row.args, {'slot-id': 'concealed', value: 'private', items: []}]}]) {
      t.setRow(invalid);
      draft.value = 'keep this';
      await t.click(repeat);
      assert.equal(draft.value, 'keep this', 'tainted or hidden values cannot even partially replace a draft');
      assert.doesNotMatch(t.find('.execute-popover-body').textContent, /private|concealed/);
    }
    const panel = t.find('.execute-history-host-wrap');
    t.invalidate();
    await t.click(hash);
    assert.equal(t.find('.execute-history-host-wrap'), panel, 'an obsolete filter cannot replace the panel');
    const before = t.requests.length;
    await t.click(repeat);
    assert.equal(t.requests.length, before, 'a detached owner cannot fetch saved inputs');
  }
  console.log('Run controls, concealed inputs and authorized Repeat after history filters PASS');
})().catch(error => { console.error(error); process.exitCode = 1; });
