'use strict';

// The graph-to-DOM boundary rejects executable markup before DOM mutation.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const packages = path.join(__dirname, '../../resources/packages');
const ctx = vm.createContext({Map, Set, WeakSet, Symbol, console, CSS: {supports: () => true}});
ctx.window = ctx;
for (const file of ['web/vendor/preact.min.js', 'app/ui-preview/browser-runtime.js',
  'app/ui-preview/graph-styles.js', 'app/ui-preview/graph-renderer.js']) {
  vm.runInContext(fs.readFileSync(path.join(packages, file), 'utf8'), ctx, {filename: file});
}
const api = ctx.GraphdenBrowser;
const k = api.keyword;
const attrs = (value) => new Map(Object.entries(value).map(([name, item]) => [k(name), item]));
{
  const checks = [];
  const supports = ctx.CSS.supports;
  ctx.CSS.supports = (...args) => { checks.push(args); return !args.includes('invalid'); };
  const declarations = attrs({color: 'red'});
  const rules = [attrs({selector: '&:hover', declarations})];
  ctx.GraphdenStyles.normalize(rules);
  ctx.GraphdenStyles.normalize(rules);
  assert.equal(checks.length, 2);
  declarations.set(k('color'), 'invalid');
  assert.throws(() => ctx.GraphdenStyles.normalize(rules), /Unsupported component declaration/);
  declarations.set(k('color'), 'red');
  declarations.set(k('position'), 'red');
  assert.throws(() => ctx.GraphdenStyles.normalize(rules), /Unsupported component declaration/);
  declarations.delete(k('position'));
  rules[0].set(k('selector'), '& + body');
  assert.throws(() => ctx.GraphdenStyles.normalize(rules), /Unsupported component selector/);
  ctx.CSS.supports = supports;
}
const button = (id) => [k('button'), attrs({key: id, type: 'button'}), id];
const tree = ctx.GraphdenRenderer.vnode([k('div'), attrs({class: 'rows'}), button('a'), button('b')]);
assert.equal(tree.type, 'div');
for (const limit of [0, 10001, NaN]) assert.throws(() => ctx.GraphdenRenderer.vnode([k('div')], null, limit));
assert.throws(() => ctx.GraphdenRenderer.vnode([k('div'), 'child'], null, 1));
assert.equal(ctx.GraphdenRenderer.vnode([k('div'), attrs({id: 'gd-test-option'})], 'gd-test').props.id, 'gd-test-option');
assert.equal(ctx.GraphdenRenderer.vnode([k('pre'), 'read-only error detail']).type, 'pre');
assert.equal(ctx.GraphdenRenderer.vnode([k('h5'), 'Publish namespace']).type, 'h5');
assert.equal(ctx.GraphdenRenderer.vnode([k('label'), attrs({for: 'gd-form-name'}), 'Name'], 'gd').props.htmlFor,
  'gd-form-name');
assert.throws(() => ctx.GraphdenRenderer.vnode([k('label'), attrs({for: 'auth-secret'}), 'Name'], 'gd'));
const form = ctx.GraphdenRenderer.vnode([k('label'),
  [k('select'), [k('option'), attrs({value: 'bug'}), 'Bug']],
  [k('textarea'), attrs({rows: 5, maxlength: 10000})]]);
assert.equal(form.props.children[0].type, 'select');
assert.equal(form.props.children[1].props.maxLength, 10000);
const keyboardTable = ctx.GraphdenRenderer.vnode([k('table'),
  [k('thead'), [k('tr'), [k('th'), 'Action']]],
  [k('tbody'), [k('tr'), [k('td'), [k('kbd'), 'Space']]]]]);
assert.equal(keyboardTable.type, 'table');
assert.equal(keyboardTable.props.children[1].props.children.type, 'tr');
const appearance = ctx.GraphdenRenderer.vnode([k('details'), attrs({open: true}),
  [k('summary'), 'Ink'], [k('code'), '--gd-ink'],
  [k('input'), attrs({type: 'range', min: '80', max: '150', step: '5', value: '100'})],
  [k('select'), [k('optgroup'), attrs({label: 'Personal'}),
    [k('option'), attrs({value: 'dark', selected: true}), 'Dark']]]]);
assert.equal(appearance.type, 'details');
assert.equal(appearance.props.children[2].props.min, '80');
assert.throws(() => ctx.GraphdenRenderer.vnode([k('input'), attrs({min: '-1'})]));
assert.throws(() => ctx.GraphdenRenderer.vnode([k('textarea'), attrs({maxlength: 10001})]));
assert.throws(() => ctx.GraphdenRenderer.vnode([k('div'), attrs({id: 'auth-lock-btn'})], 'gd-test'));
assert.throws(() => ctx.GraphdenRenderer.vnode([k('div'), attrs({id: 'gd-test-option'})]));
assert.equal(tree.props.children[0].key, 'a');
assert.equal(tree.props.children[1].key, 'b');
for (const unsafe of [
  [k('script'), 'alert(1)'],
  [k('div'), attrs({onclick: 'alert(1)'})],
  [k('div'), attrs({style: 'position:fixed'})],
  [k('div'), attrs({'data-gd-ui-style': 'other-owner'})],
  [k('input'), attrs({type: 'text'}), 'unexpected child'],
  [k('div'), button('same'), button('same')],
  [k('div'), button(1), button('1')],
]) assert.throws(() => ctx.GraphdenRenderer.vnode(unsafe));
assert.throws(() => ctx.GraphdenRenderer.vnode([k('other/div'), 'namespaced tag']));
const rule = (selector, declarations) => attrs({selector, declarations: new Map(Object.entries(declarations))});
assert.equal(ctx.GraphdenStyles.normalize([rule('& .row:hover', {'background-color': 'var(--hover-bg)'})]).length, 1);
assert.equal(ctx.GraphdenStyles.normalize([rule('& .row:focus-within .pin', {
  flex: 'none', 'font-family': 'var(--gd-mono)', 'letter-spacing': '0.06em', 'text-transform': 'uppercase',
})]).length, 1);
assert.equal(ctx.GraphdenStyles.normalize([rule('& .header', {
  position: 'relative', 'border-bottom': '1px solid var(--gd-line)',
}), rule('& .close', {position: 'absolute', top: '8px', right: '10px'})]).length, 2);
for (const unsafe of [
  rule('body', {color: 'red'}),
  rule('& + .neighbor', {color: 'red'}),
  rule('&', {'background-color': 'url(https://example.com/private)'}),
  rule('&', {color: 'red;display:none'}),
  rule('&', {position: 'fixed'}),
  rule('&', {position: 'sticky'}),
  rule('&', {cursor: String.raw`\75rl(https://example.com/private), pointer`}),
]) assert.throws(() => ctx.GraphdenStyles.normalize([unsafe]));
console.log('PASS graph renderer markup and scoped-style boundary');
