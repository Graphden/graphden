'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(require.resolve('../browser-test/tutorial-tour-helpers.js'), 'utf8');
const body = source.slice(source.indexOf('async function finishAndDelete('), source.indexOf('// Bind the currently-shown placeholder', source.indexOf('async function finishAndDelete(')));
for (const title of ['Clean up tutorial items?', 'Delete the tutorial branch?']) {
  test('Finish accepts exact cleanup title: ' + title, async () => {
    const label = title === 'Delete the tutorial branch?' ? 'Delete branch & return' : 'Delete them';
    const events = [];
    let closed = false;
    let navigationRegistered = false;
    let navigationResolved = false;
    let resolveNavigation;

    const sandbox = {assert: assert.ok, clickTourButton: async (_page, label) => {
      events.push(label);
      if (label !== 'Finish') {
        closed = true;
        if (title === 'Delete the tutorial branch?') {
          assert.equal(navigationRegistered, true, 'navigation is registered before deleting');
          queueMicrotask(() => {
            sandbox.selectedFnId = null;
            sandbox.graph.nodes.clear();
            navigationResolved = true;
            resolveNavigation();
          });
        }
      }
      return true;
    }, document: {
      querySelector: selector => selector.endsWith('.gd-tour-title') ? {textContent: title} : closed ? null : {},
      querySelectorAll: () => [{textContent: label}],
    }};
    Object.assign(sandbox, {getCurrentBranchName: () => navigationResolved ? 'main' : 'sandbox',
      graphData: {fns: []}, selectedFnId: 'old-selection', graph: {nodes: new Map([['old', {}]])}});
    const finish = vm.runInNewContext(body + '\nfinishAndDelete', sandbox);
    let closureChecked = false;
    const page = {evaluate: async fn => fn(), waitForNavigation: async () => {
      navigationRegistered = true;
      return new Promise(resolve => {resolveNavigation = resolve;});
    }, waitForFunction: async fn => {
      assert.equal(fn(), true);
      if (closed) closureChecked = true;
    }};
    await finish(page);
    assert.deepEqual(events, ['Finish', label]);
    assert.equal(closureChecked, true, 'cleanup requires the dialog to close');
    assert.equal(navigationResolved, title === 'Delete the tutorial branch?',
      'branch cleanup waits for the returned document; in-place cleanup does not navigate');
    sandbox.document.querySelector = () => ({textContent: 'Lesson finished'});
    await assert.rejects(finish(page));
  });
}

test('owned branch cleanup leaves the lesson without booting another editor', async () => {
  const events = [];
  const branch = {type: 'branch', id: 'fixture', name: 'lesson', 'base-branch-id': 'base'};
  const page = {evaluate: async () => [branch], goto: async url => events.push(url)};
  const api = async (_, method, path) => {
    events.push(method + ' ' + path);
    return method === 'GET' ? [branch] : {ok: true};
  };
  const helper = source.slice(source.indexOf('async function cleanupRecordedTutorialBranches('),
    source.indexOf('async function compareBranchViaChip('));
  const cleanup = vm.runInNewContext(helper + '\ncleanupRecordedTutorialBranches', {api, assert: assert.ok});
  await cleanup(page, [branch]);
  assert.deepEqual(events, ['about:blank', 'GET /api/branches', 'DELETE /api/branches/fixture']);
  events.length = 0;
  page.evaluate = async () => [{...branch, name: 'replaced'}];
  await assert.rejects(cleanup(page), /identity unchanged/);
  assert.deepEqual(events, ['about:blank', 'GET /api/branches']);
});
