const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const test = require('node:test');
const source = fs.readFileSync(path.join(__dirname,
  '../../resources/packages/app/editor/editor-tour-receipts.js'), 'utf8');

function fixture(resource) {
  const panel = {rows: [], querySelectorAll() { return this.rows; }};
  const dom = {querySelector: () => panel, addEventListener() {}};
  const check = {kind: 'organization-change', resource, state: 'created'};
  const values = {email: 'person@example.test', 'role-name': 'example',
    namespace: 'tutorial', subject: 'person@example.test', capability: 'read'};
  function item(id) {
    const cells = resource === 'grant' ? [values.subject, values.capability, values.namespace]
      : [resource === 'invite' ? values.email : values['role-name']];
    const members = {value: ''};
    return {dataset: {}, cells: cells.map(textContent => ({textContent})),
      querySelector: sel => sel.includes('usernames') ? members : {value: id, getAttribute: () => id}};
  }
  const xhr = {status: 200};
  const ctx = vm.createContext({document: dom, window: {gdAccount: {email: values.email}},
    DOMParser: class { parseFromString() { return dom; } },
    _tourState: {}, _tourPrincipalMatches: () => true, _tourStep: () => ({check}), _tourSaveState() {}});
  vm.runInContext(source, ctx);
  function request(row, fields, remove = false) {
    let blocked = false;
    const form = {elements: {namedItem: k => Object.hasOwn(fields, k) ? {value: fields[k]} : null}};
    const elt = {matches: () => remove, closest: sel => sel === 'form' ? form : sel === 'tr' ? row : panel};
    const event = {detail: {elt, xhr: {...xhr}, requestConfig: {parameters: fields}}, preventDefault() { blocked = true; }};
    ctx._tourOrgRequest(event);
    return {blocked, finish: () => ctx._tourOrgResponse(event.detail.xhr)};
  }
  return {ctx, check, panel, item, values, request, passes: () => ctx._tourOrgPasses(check)};
}

for (const resource of ['invite', 'role', 'grant']) {
  test(resource + ' requires a new matching row and only permits its exact removal', () => {
    const {check, panel, item, values, request, passes} = fixture(resource);
    const previous = item('previous');
    const fresh = item('new');
    panel.rows.push(previous);
    assert(!passes());
    const create = request(null, values);
    panel.rows.push(fresh);
    create.finish();
    assert(passes());
    assert.equal(fresh.dataset.tourOwned, resource);
    assert.equal(previous.dataset.tourOwned, undefined);
    if (resource === 'role') {
      check.state = 'assigned';
      const members = fresh.querySelector('[name="usernames"]');
      assert(request(fresh, {usernames: 'other@example.test'}).blocked);
      members.defaultValue = values.email;
      members.value = values.email;
      request(fresh, {usernames: members.value}).finish();
      assert(passes());
      check.state = 'unassigned';
      assert(!passes());
      members.value = '';
      members.defaultValue = '';
      request(fresh, {usernames: ''}).finish();
      assert(passes());
    }
    check.state = 'revoked';
    assert(request(previous, {}, true).blocked);
    request(fresh, {}, true).finish();
    assert(!passes());
    panel.rows.pop();
    assert(passes());
  });
}

test('ambiguous, stale and rejected replies cannot grant ownership', () => {
  for (const reason of ['ambiguous', 'stale', 'rejected']) {
    const {ctx, panel, item, values, request, passes} = fixture('invite');
    const submission = request(null, values);
    panel.rows.push(item('first'));
    if (reason === 'ambiguous') panel.rows.push(item('second'));
    if (reason === 'stale') ctx._tourState = {};
    if (reason === 'rejected') ctx._tourPrincipalMatches = () => false;
    submission.finish();
    assert(!passes());
    assert(!ctx._tourState.organizationChange);
  }
});

test('role validation uses the serialized checkbox selection, not the empty hidden input', () => {
  const {check, request, values} = fixture('role');
  check.capability = 'read';
  assert(request(null, {...values, capabilities: 'read,write'}).blocked);
  assert(!request(null, {...values, capabilities: 'read'}).blocked);
});
