'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.join(__dirname, '../../resources/packages/app/editor/editor-branches.js'), 'utf8');

function fixture() {
  const calls = [];
  const popover = {classList: {remove() {}, add() {}}, contains: () => false,
    replaceChildren(message) { this.error = message.textContent; }};
  const ctx = vm.createContext({AbortController, getCurrentBranchName: () => 'main',
    document: {getElementById: () => popover, createElement: () => ({}), querySelectorAll: () => []},
    closeProtectionMenu() {}, window: {authFetch(url, options) {
      assert.equal(url, '/partials/branch-popover');
      return new Promise((resolve, reject) => calls.push({resolve, reject, signal: options.signal}));
    }}});
  vm.runInContext(source, ctx);
  ctx.positionBranchPopover = () => {};
  ctx.wireBranchPopoverHandlers = () => {};
  return {calls, popover, ctx};
}

(async () => {
  const ok = text => ({status: 200, ok: true, text: async () => text});
  {
    const {calls, popover, ctx} = fixture();
    const loading = ctx.openBranchPopover();
    calls[0].reject(new TypeError('Failed to fetch'));
    await new Promise(resolve => setImmediate(resolve));
    calls[1].resolve(ok('branches'));
    await loading;
    assert.equal(popover.innerHTML, 'branches');
    assert.equal(calls.length, 2);
  }
  for (const status of [401, 403, 500]) {
    const {calls, popover, ctx} = fixture();
    const loading = ctx.openBranchPopover();
    calls[0].resolve({status, ok: false});
    await loading;
    assert.match(popover.error, /Failed to load branches/);
    assert.equal(calls.length, 1);
  }
  {
    const {calls, popover, ctx} = fixture();
    const stale = ctx.openBranchPopover();
    const fresh = ctx.openBranchPopover();
    assert(calls[0].signal.aborted);
    calls[1].resolve(ok('current'));
    await fresh;
    calls[0].resolve(ok('obsolete'));
    await stale;
    assert.equal(popover.innerHTML, 'current');
    const closed = ctx.openBranchPopover();
    ctx.closeBranchPopover();
    calls[2].reject(new TypeError('Failed to fetch'));
    await closed;
    assert.equal(calls.length, 3);
    assert.equal(popover.error, undefined);
  }
  console.log('PASS branch reads recover once, respect HTTP errors and discard stale results');
})().catch(error => { console.error(error); process.exitCode = 1; });
