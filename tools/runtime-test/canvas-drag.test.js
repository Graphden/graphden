'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const listeners = new Map();
const handle = {style: {}, addEventListener: (event, fn) => listeners.set(event, fn)};
const document = {
  createElement: () => handle,
  addEventListener: handle.addEventListener,
  removeEventListener: event => listeners.delete(event),
};
let panning = true;
function row(x, y) {
  let pos = {x, y};
  return {id: () => 'card', position: next => next ? (pos = next) : pos};
}
const original = row(0, 0);
let live = row(10, 20);
const gv = {
  node: id => id === 'card' ? live : null,
  userPanningEnabled: value => value === undefined ? panning : (panning = value),
  zoom: () => 0.5,
};
const ctx = vm.createContext({document, gv, userMovedNodes: new Set(), isGrabbing: false,
  updateOverlayPositions() {}});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../../resources/packages/app/editor/editor-drag.js'), 'utf8'), ctx);
ctx.createDragHandle({appendChild() {}}, original);
listeners.get('mousedown')({clientX: 2, clientY: 4, stopPropagation() {}, preventDefault() {}});
assert.equal(panning, false);
assert.ok(ctx.userMovedNodes.has('card'));
listeners.get('mousemove')({clientX: 26, clientY: 22});
assert.deepEqual({...live.position()}, {x: 58, y: 56});
assert.deepEqual(original.position(), {x: 0, y: 0});
live = null;
listeners.get('mousemove')({clientX: 27, clientY: 23});
assert.equal(panning, true);
assert.equal(ctx.isGrabbing, false);
assert.ok(!listeners.has('mousemove') && !listeners.has('mouseup'));
console.log('PASS retained drag handle follows the current node and releases a removed node');
