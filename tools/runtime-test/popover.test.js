// `graphden-popover.js` — placement and dismissal, the two pieces every
// popover in the editor AND in a graph-composed user page is built from.
//
// Both are pure decision logic wearing DOM clothes: `anchorBelowClamped` is
// arithmetic over a rect and a viewport, `installPopoverDismiss` is a set of
// rules about which pointerdown counts as "outside". Neither had a test —
// the first was covered only incidentally by whatever e2e specs happened to
// open a popover near an edge (none reliably do), and the second's rules are
// the kind that regress silently: the popover simply stops closing, or
// closes when you click its own trigger.
//
// Run:  node tools/runtime-test/popover.test.js
// Exit: 0 on pass, 1 on failure.

'use strict';

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { createDocument } = require('./mini-dom');

const RUNTIME = path.join(__dirname, '..', '..', 'resources', 'packages', 'web', 'runtime');

let failures = 0;
let passes = 0;

function assert(cond, msg) {
  if (cond) { passes += 1; return; }
  failures += 1;
  console.error('  ✗ ' + msg);
}

function test(name, fn) {
  console.log(' ' + name);
  try { fn(); } catch (e) { failures += 1; console.error('  ✗ threw: ' + e.message); }
}

// A viewport plus a document whose listeners we can fire by hand.
function makeCtx(viewport) {
  const document = createDocument();
  const listeners = {};
  const doc = Object.assign(document, {
    addEventListener(type, fn) { (listeners[type] = listeners[type] || []).push(fn); },
  });
  const ctx = vm.createContext({
    console,
    document: doc,
    window: { innerWidth: viewport.w, innerHeight: viewport.h },
  });
  vm.runInContext(fs.readFileSync(path.join(RUNTIME, 'graphden-popover.js'), 'utf8'),
                  ctx, { filename: 'graphden-popover.js' });
  return { ctx, document, fire: (type, event) => {
    for (const fn of listeners[type] || []) fn(event);
  } };
}

// A popover of a fixed size, and an anchor at a fixed place.
function sized(document, w, h) {
  const el = document.createElement('div');
  el.offsetWidth = w;
  el.offsetHeight = h;
  return el;
}

function anchoredAt(document, rect) {
  const el = document.createElement('button');
  el.getBoundingClientRect = () => rect;
  return el;
}

const px = (s) => parseInt(String(s).replace('px', ''), 10);


test('a popover with room below is placed below, aligned to the anchor', () => {
  const { ctx, document } = makeCtx({ w: 1000, h: 800 });
  const el = sized(document, 280, 120);
  ctx.anchorBelowClamped(el, anchoredAt(document, { left: 100, top: 40, bottom: 60 }));
  assert(px(el.style.left) === 100, 'left edge follows the anchor, got ' + el.style.left);
  assert(px(el.style.top) === 68, 'top is anchor bottom + 8px margin, got ' + el.style.top);
  assert(el.style.display === 'block', 'the popover is shown');
});


test('keyboard menus stay visible when the trigger has scrolled out of view', () => {
  const { ctx, document } = makeCtx({ w: 1024, h: 768 });
  const viewport = { offsetTop: 40, width: 1024, height: 600 };
  for (const constrainHeight of [false, true]) {
    const el = sized(document, 320, 351);
    const opts = { viewport, constrainHeight };
    ctx.anchorBelowClamped(el, anchoredAt(document, { left: 20, top: -337, bottom: -315 }), opts);
    assert(px(el.style.top) === 48, 'menu starts inside the visible top edge');
    ctx.anchorBelowClamped(el, anchoredAt(document, { left: 20, top: 991, bottom: 1013 }), opts);
    assert(px(el.style.top) === 281, 'menu ends inside the visible bottom edge');
    if (constrainHeight) assert(px(el.style.maxHeight) === 584, 'height fits the viewport');
  }
});


test('no room below → it flips above the anchor', () => {
  const { ctx, document } = makeCtx({ w: 1000, h: 400 });
  const el = sized(document, 280, 120);
  // Anchor near the bottom: 380 + 8 + 120 > 400, so below does not fit.
  ctx.anchorBelowClamped(el, anchoredAt(document, { left: 100, top: 360, bottom: 380 }));
  assert(px(el.style.top) === 232,
         'flipped to anchor top − height − margin (360-120-8), got ' + el.style.top);
});


test('no room either way → it clamps to the top margin rather than off-screen', () => {
  const { ctx, document } = makeCtx({ w: 1000, h: 200 });
  const el = sized(document, 280, 300);
  ctx.anchorBelowClamped(el, anchoredAt(document, { left: 100, top: 150, bottom: 170 }));
  assert(px(el.style.top) === 8,
         'a popover taller than the viewport starts at the margin, not at a '
         + 'negative offset — got ' + el.style.top);
});


test('an anchor near the right edge pulls the popover back on-screen', () => {
  const { ctx, document } = makeCtx({ w: 1000, h: 800 });
  const el = sized(document, 280, 120);
  ctx.anchorBelowClamped(el, anchoredAt(document, { left: 900, top: 40, bottom: 60 }));
  assert(px(el.style.left) === 712,
         'clamped to viewport width − width − margin (1000-280-8), got ' + el.style.left);
});


test('a viewport narrower than the popover clamps to the left margin', () => {
  const { ctx, document } = makeCtx({ w: 200, h: 800 });
  const el = sized(document, 280, 120);
  ctx.anchorBelowClamped(el, anchoredAt(document, { left: 150, top: 40, bottom: 60 }));
  assert(px(el.style.left) === 8,
         'a phone-width viewport still puts the popover on screen, got ' + el.style.left);
});


test('an unmeasurable popover falls back to the caller\'s guess', () => {
  // offsetWidth/Height are 0 before layout. Without the fallback the clamp
  // maths would treat the popover as a point and let it hang off-screen.
  const { ctx, document } = makeCtx({ w: 1000, h: 800 });
  const el = document.createElement('div');
  el.offsetWidth = 0;
  el.offsetHeight = 0;
  ctx.anchorBelowClamped(el, anchoredAt(document, { left: 900, top: 40, bottom: 60 }),
                         { fallbackW: 400, fallbackH: 100 });
  assert(px(el.style.left) === 592,
         'clamped using fallbackW (1000-400-8), got ' + el.style.left);
});

test('an async form grows and moves above its anchor after a constrained first layout', () => {
  const { ctx, document } = makeCtx({ w: 1000, h: 400 });
  const el = sized(document, 280, 80);
  let naturalHeight = 80;
  Object.defineProperty(el, 'offsetHeight', {get() {
    return Math.min(naturalHeight, parseInt(el.style.maxHeight || naturalHeight, 10));
  }});
  const anchor = anchoredAt(document, {left: 100, top: 180, bottom: 290});
  ctx.anchorBelowClamped(el, anchor, {constrainHeight: true, display: 'flex'});
  assert(px(el.style.top) === 298 && el.style.display === 'flex',
    'small loading form stays below with its flex layout');
  naturalHeight = 150;
  ctx.anchorBelowClamped(el, anchor, {constrainHeight: true, display: 'flex'});
  assert(px(el.style.top) === 22 && px(el.style.maxHeight) === 164,
    'grown form is remeasured and moves into the larger space above');
});


// --- dismissal ---------------------------------------------------------------

function popoverUnderTest(viewport) {
  const { ctx, document, fire } = makeCtx(viewport || { w: 1000, h: 800 });
  const el = document.createElement('div');
  const inside = document.createElement('span');
  el.appendChild(inside);
  const anchor = document.createElement('button');
  const anchorChild = document.createElement('span');
  anchor.appendChild(anchorChild);
  const outside = document.createElement('div');
  const state = { visible: true, dismissed: 0 };
  ctx.installPopoverDismiss({
    getEl: () => el,
    getAnchor: () => anchor,
    isVisible: () => state.visible,
    onDismiss: () => { state.dismissed += 1; },
  });
  return { ctx, fire, document, el, inside, anchor, anchorChild, outside, state };
}


test('a pointerdown outside closes the popover', () => {
  const p = popoverUnderTest();
  p.fire('pointerdown', { target: p.outside });
  assert(p.state.dismissed === 1, 'dismissed once, got ' + p.state.dismissed);
});


test('a pointerdown inside does not', () => {
  const p = popoverUnderTest();
  p.fire('pointerdown', { target: p.inside });
  assert(p.state.dismissed === 0, 'clicking your own content must not close you');
});


test('a pointerdown inside the tutorial popover does not', () => {
  // Mid-lesson the reader clicks the tour's copy-chips while the popover the
  // step opened (Run, a picker) waits for the value — that click must not be
  // "outside". The tour surface is identified by its #gd-tour-pop id.
  const p = popoverUnderTest();
  const tour = p.document.createElement('div');
  tour.setAttribute('id', 'gd-tour-pop');
  const chip = p.document.createElement('button');
  tour.appendChild(chip);
  p.fire('pointerdown', { target: chip });
  assert(p.state.dismissed === 0, 'the tutorial popover subtree is exempt');
});


test('a pointerdown on the trigger does not — it re-opens instead', () => {
  // Without the anchor exemption, clicking the trigger of an open popover
  // dismisses it here and re-opens it in the trigger's own handler, so the
  // popover flickers instead of toggling.
  const p = popoverUnderTest();
  p.fire('pointerdown', { target: p.anchorChild });
  assert(p.state.dismissed === 0, 'the anchor subtree is exempt');
});


test('a hidden popover ignores everything', () => {
  const p = popoverUnderTest();
  p.state.visible = false;
  p.fire('pointerdown', { target: p.outside });
  p.fire('keydown', { key: 'Escape', preventDefault() {} });
  assert(p.state.dismissed === 0,
         'handlers are inert while hidden — they are installed once at module '
         + 'load and must cost nothing until the popover opens');
});


test('inline panels can defer Escape while a registered popover is visible', () => {
  const p = popoverUnderTest();
  assert(p.ctx.hasVisiblePopover(), 'visible dialog gets Escape first');
  p.state.visible = false;
  assert(!p.ctx.hasVisiblePopover(), 'a hidden dialog does not block the next Escape');
});

test('Escape closes it, and is marked as consumed', () => {
  const p = popoverUnderTest();
  let prevented = 0;
  p.fire('keydown', { key: 'Escape', preventDefault() { prevented += 1; } });
  assert(p.state.dismissed === 1, 'Escape dismisses');
  assert(prevented === 1,
         'preventDefault marks the key consumed — the interactive tutorial reads '
         + 'an unconsumed Escape as "the reader quit"');
});


test('other keys are left alone', () => {
  const p = popoverUnderTest();
  let prevented = 0;
  for (const key of ['Enter', 'Tab', 'a', 'ArrowDown']) {
    p.fire('keydown', { key, preventDefault() { prevented += 1; } });
  }
  assert(p.state.dismissed === 0, 'no other key dismisses');
  assert(prevented === 0, 'and no other key is swallowed');
});


test('gdEscapeHtml escapes text and quoted attributes; nullish is empty', () => {
  const { ctx } = makeCtx({ w: 800, h: 600 });
  const esc = ctx.gdEscapeHtml;
  assert(esc('<a href="x">T&C\'s</a>') === '&lt;a href=&quot;x&quot;&gt;T&amp;C&#39;s&lt;/a&gt;',
    'all five characters escaped: ' + esc('<a href="x">T&C\'s</a>'));
  assert(esc(null) === '' && esc(undefined) === '', 'nullish → empty string');
  assert(esc(0) === '0' && esc(false) === 'false', 'falsy non-nullish values are kept');
});

console.log(failures === 0
  ? '✓ popover — ' + passes + ' assertions'
  : '✗ popover — ' + failures + ' failed of ' + (passes + failures));
process.exit(failures === 0 ? 0 : 1);
