'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const {selectedBranchCard} = require('../browser-test/tutorial-card-readers');

test('later edits require the selected source branch and the original painted card', () => {
  let card = 'owned';
  const ctx = {selectedFnId: 'owned', getCurrentBranchName: () => 'source',
    document: {querySelector: selector => selector ===
      '.node-overlay[data-node-id="fn-' + card + '"][data-original-fn-id="' + card + '"]' ? {} : null}};
  const matches = vm.runInNewContext('(' + selectedBranchCard.toString() + ')', ctx);
  const target = {id: 'owned', name: 'source'};
  assert.equal(matches(target), true);
  assert.equal(matches({...target, name: 'other'}), false);
  ctx.selectedFnId = 'other';
  assert.equal(matches(target), false);
  ctx.selectedFnId = 'owned';
  card = 'other';
  assert.equal(matches(target), false);
});
