// Tutorial creation receipts survive branch reloads and lost mutation replies.
// graph-first-exception: local lesson ownership/persistence; mutations remain
// the ordinary editor actions. A matching name is never a creation receipt.

function _tourReceiptBranch() {
  const name = _tourSessionBranch();
  return _tourState?.created?.find(row => row.type === 'branch' && row.name === name && row.id)?.id
    || (_tourState?.sandboxBranch === name ? _tourState.sandboxBranchId : null) || null;
}

function _tourReceiptTicket(type, name, fields = {}) {
  const step = _tourStep();
  if (!_tourState || !_tourPrincipalMatches(_tourState)
      || step?.creates?.type !== type || step.creates.name !== name
      || (step.creates.version && step.creates.version !== fields.version)) return null;
  if (step.creates['parent-id'] && (fields['parent-id'] !== step.creates['parent-id']
      || fields['namespace-id'] !== step.creates['namespace-id']
      || typeof _tourStructuredBranchMatches !== 'function' || !_tourStructuredBranchMatches(_tourState))) return null;
  const token = 'receipt-' + Date.now() + '-' + Math.random().toString(36).slice(2);
  const branchId = (type === 'fn' || type === 'ns') ? _tourReceiptBranch() : null;
  const entry = {type, name, ...fields, ...(branchId ? {'branch-id': branchId} : {}),
    receipt: 'pending', token};
  _tourState.created.push(entry);
  _tourSaveState();
  return {token, lessonId: _tourState.lessonId, principal: {..._tourState.principal}};
}

function _tourReceiptEntry(ticket) {
  if (!ticket || !_tourState || _tourState.lessonId !== ticket.lessonId
      || !_tourPrincipalMatches(_tourState) || !_tourPrincipalMatches(ticket)) return null;
  return _tourState.created.find(row => row.token === ticket.token) || null;
}

function gdTourBeginEntityCreation(type, name, fields) {
  return _tourReceiptTicket(type, name, fields);
}

function gdTourRecordEntityCreation(ticket, response) {
  return !!response?.ok && gdTourRecordCreatedId(ticket, response.headers?.get('X-Graphden-Created-Id'));
}

function gdTourRecordCreatedId(ticket, id) {
  const entry = _tourReceiptEntry(ticket);
  if (entry?.receipt !== 'pending' || typeof id !== 'string' || !id) return false;
  Object.assign(entry, {id, receipt: 'created'});
  _tourSaveState();
  return true;
}

async function _tourReadBranchBase(baseRef) {
  const response = await authFetch(API.api_branches);
  if (!response.ok) throw new Error('Branch creation context unavailable');
  const body = await response.json();
  const rows = Array.isArray(body) ? body : body?.branches;
  const base = rows?.find(row => row.id === baseRef || row.name === baseRef);
  if (!base?.id || !base.name) throw new Error('Base branch unavailable');
  return base;
}

async function gdTourBeginBranchCreation(name, baseRef, baseId) {
  const state = _tourState;
  const step = _tourStep();
  if (!state || !_tourPrincipalMatches(state) || step?.creates?.type !== 'branch'
      || step.creates.name !== name) return null;
  const base = baseId ? {id: baseId, name: baseRef} : await _tourReadBranchBase(baseRef);
  if (_tourState !== state || !_tourPrincipalMatches(state)) throw new Error('Branch creation context changed');
  const id = window.crypto.randomUUID();
  const ticket = _tourReceiptTicket('branch', name, {id, 'base-branch-id': base.id,
    'base-branch-name': base.name});
  if (!ticket) throw new Error('Branch creation step changed');
  return {...ticket, branchId: id, baseBranchId: base.id};
}

function gdTourRejectBranchCreation(ticket, response, body) {
  const entry = _tourReceiptEntry(ticket);
  if (entry?.type !== 'branch' || entry.receipt !== 'pending'
      || !((response?.status >= 400 && response.status < 500) || (response?.ok && body?.ok === false))) return;
  // A definite pre-write rejection gives no ownership; a transport/500 failure
  // can follow a commit, so its exact pending UUID must remain recoverable.
  _tourState.created = _tourState.created.filter(row => row !== entry);
  _tourSaveState();
}

function gdTourRecordBranchReceipt(ticket, branch) {
  const entry = _tourReceiptEntry(ticket);
  if (entry?.type !== 'branch' || !branch?.id || !branch['base-branch-id']
      || entry.id !== branch.id || entry['base-branch-id'] !== branch['base-branch-id']
      || entry.name !== branch.name) return false;
  Object.assign(entry, {id: branch.id, 'base-branch-id': branch['base-branch-id'], receipt: 'created'});
  _tourSaveState();
  return true;
}

function gdTourBeginPackagePublish(command) {
  const source = command['ns-root'];
  const namespace = source ? _tourState?.created?.find(row => row.type === 'ns'
    && row.name === source && row.id && row.receipt === 'created') : null;
  if (source && !namespace) return null;
  return _tourReceiptTicket('package-version', command.name, {version: command.version,
    ...(source ? {'ns-root': source, 'source-namespace-id': namespace.id} : {})});
}

function gdTourRecordPackagePublish(ticket, body) {
  const entry = _tourReceiptEntry(ticket);
  if (!entry || body?.ok !== true || !body.id || !body['content-hash']
      || body.name !== entry.name || body.version !== entry.version) return false;
  Object.assign(entry, {id: body.id, 'content-hash': body['content-hash'], receipt: 'created'});
  _tourSaveState();
  return true;
}

function _tourOwnedPublishedVersion(name, version, id, hash) {
  return _tourState?.created?.find(row => row.type === 'package-version'
    && row.name === name && row.version === version && row.id === id
    && row['content-hash'] === hash && row.receipt === 'created') || null;
}

function gdTourBeginPackageInstall(command) {
  if (!_tourState || !_tourPrincipalMatches(_tourState)) return null;
  const branchId = _tourReceiptBranch();
  // Only the tutorial's own fresh branch can grant pin cleanup ownership.
  if (!branchId || !_tourState.created.some(row => row.type === 'package-version'
    && row.name === command.name && row.version === command.version && row.receipt === 'created')) return null;
  const token = 'install-' + Date.now() + '-' + Math.random().toString(36).slice(2);
  _tourState.created.push({type: 'package-install', name: command.name, version: command.version,
    'branch-id': branchId, 'branch-name': _tourSessionBranch(), receipt: 'pending', token});
  _tourSaveState();
  return {token, lessonId: _tourState.lessonId, principal: {..._tourState.principal}};
}

function gdTourRecordPackageInstall(ticket, body) {
  const entry = _tourReceiptEntry(ticket);
  const pin = body?.pin;
  const version = body?.version || body?.to;
  if (!entry || body?.ok !== true || pin?.['branch-id'] !== entry['branch-id']
      || pin['package-name'] !== entry.name || pin.version !== version || !pin.id
      || version !== entry.version || !_tourOwnedPublishedVersion(entry.name, version,
        body['package-version-id'], body['content-hash'])) return false;
  const namespaces = body['created-namespaces'];
  if (!Array.isArray(namespaces) || namespaces.some(row => !row?.id || !row.name
      || !Object.hasOwn(row, 'parent-id'))) return false;
  Object.assign(entry, {id: pin.id, receipt: 'created',
    'package-version-id': body['package-version-id'], 'content-hash': body['content-hash']});
  for (const row of namespaces) {
    if (!_tourState.created.some(existing => existing.type === 'ns' && existing.id === row.id)) {
      _tourState.created.push({type: 'ns', ...row, receipt: 'created',
        'branch-id': entry['branch-id'], materialized: true,
        'package-name': entry.name, version: entry.version});
    }
  }
  // Pin updates preserve their UUID; retain one current receipt, alongside all
  // independently owned releases and namespace creations.
  _tourState.created = _tourState.created.filter(row => row === entry || row.type !== 'package-install'
    || row.id !== entry.id || row['branch-id'] !== entry['branch-id']);
  _tourSaveState();
  return true;
}

function _tourPackageRequest(event) {
  const config = event.detail?.requestConfig;
  if (!config) return null;
  const path = config.path || event.detail?.pathInfo?.requestPath || '';
  const url = new URL(path, location.href);
  if (![API.api_packages_panel_install, API.api_packages_panel_update].includes(url.pathname)) return null;
  const parameters = config.parameters || {};
  return {name: url.searchParams.get('name') || parameters.name,
    version: url.searchParams.get('version') || parameters.version};
}

// A panel may contain entries from before the lesson. Only a successful
// submission and one new matching row can identify the lesson's own entry.
const _tourOrganizationPanels = {
  invite: '[data-users-panel]',
  grant: '[data-grants-panel]',
  role: '[data-roles-panel]',
};

function _tourOrgRows(resource, root = document) {
  const panel = root.querySelector(_tourOrganizationPanels[resource]);
  if (!panel) return null;
  const rows = new Map();
  for (const row of panel.querySelectorAll(resource === 'invite' ? '[data-invite-row]' : 'tbody tr')) {
    const id = resource === 'invite' ? row.querySelector('[name="invite-id"]')?.value
      : row.querySelector('.grant-delete[hx-delete]')?.getAttribute('hx-delete');
    if (id) rows.set(id, row);
  }
  return rows;
}

function _tourOrgRequest(event) {
  const check = typeof _tourState !== 'undefined' && _tourState && _tourStep()?.check;
  if (check?.kind !== 'organization-change' || !_tourPrincipalMatches(_tourState)) return;
  const {resource, state} = check;
  const {elt, xhr} = event.detail;
  if (!xhr || !elt?.closest(_tourOrganizationPanels[resource])) return;
  const rows = _tourOrgRows(resource);
  if (!rows) return;
  const form = elt.closest('form');
  const get = name => form?.elements.namedItem(name)?.value?.trim() || '';
  if (state === 'created' && check.capability) {
    const valid = resource === 'role'
      ? event.detail.requestConfig?.parameters?.capabilities === check.capability
      : get('capability') === check.capability && !!window.gdAccount?.email
        && get('subject').toLowerCase() === window.gdAccount.email.toLowerCase();
    if (!valid) {
      event.preventDefault();
      if (typeof gdToast === 'function') gdToast('Use the account and capability shown in this exercise.');
      return;
    }
  }
  const row = elt.closest('tr');
  const receipt = _tourState.organizationChange;
  const removing = elt.matches('[hx-delete]') || !!get('invite-id');
  // Never authorize an unrelated destructive operation from a guided step.
  if (removing || get('usernames') || form?.elements.namedItem('usernames')) {
    if (receipt?.resource !== resource || !row || rows.get(receipt.id) !== row
        || (removing && state !== 'revoked')
        || (!removing && (state === 'assigned' ? !window.gdAccount?.email
          || get('usernames').toLowerCase() !== window.gdAccount.email.toLowerCase()
          : state !== 'unassigned' || !!get('usernames')))) {
      event.preventDefault();
      return;
    }
  } else if (state !== 'created' || !form) return;
  const values = resource === 'grant' ? [get('subject'), get('capability'), get('namespace')]
    : [get(resource === 'role' ? 'role-name' : 'email')];
  if (state === 'created' && values.some(value => !value)) return;
  xhr.gdTourOrganization = {check, session: _tourState, existing: new Set(rows.keys()), values};
}

function _tourOrgResponse(xhr) {
  const request = xhr?.gdTourOrganization;
  if (!request || xhr.status < 200 || xhr.status >= 300 || _tourState !== request.session
      || !_tourPrincipalMatches(_tourState) || _tourStep()?.check !== request.check) return;
  const {resource, state} = request.check;
  let id = _tourState.organizationChange?.id;
  if (state === 'created') {
    const rows = _tourOrgRows(resource, new DOMParser().parseFromString(xhr.responseText, 'text/html'));
    if (!rows) return;
    const matches = [...rows].filter(([key, row]) => !request.existing.has(key)
      && request.values.every((value, i) => row.cells[i]?.textContent.trim().toLowerCase() === value.toLowerCase()));
    if (matches.length !== 1) return;
    id = matches[0][0];
  }
  if (!id) return;
  _tourState.organizationChange = {resource, state, id};
  _tourSaveState();
}

function _tourOrgPasses(check) {
  const receipt = _tourState?.organizationChange;
  if (!receipt || receipt.resource !== check.resource || !_tourPrincipalMatches(_tourState)) return false;
  const rows = _tourOrgRows(check.resource);
  if (!rows) return false;
  const row = rows.get(receipt.id);
  if (row) row.dataset.tourOwned = check.resource;
  if (receipt.state !== check.state) return false;
  if (check.state === 'revoked') return !row;
  if (!row) return false;
  const members = row.querySelector('[name="usernames"]')?.defaultValue?.trim();
  if (check.state === 'assigned') return !!members && members.toLowerCase() === window.gdAccount?.email?.toLowerCase();
  if (check.state === 'unassigned') return members === '';
  return check.state === 'created';
}

if (typeof document !== 'undefined') {
  document.addEventListener('htmx:configRequest', _tourGuardUninstall);
  document.addEventListener('htmx:beforeRequest', _tourOrgRequest);
  document.addEventListener('htmx:afterRequest', event => _tourOrgResponse(event.detail?.xhr));
  document.addEventListener('htmx:beforeRequest', event => {
    try {
      const command = _tourPackageRequest(event);
      if (command && event.detail?.xhr) event.detail.xhr.gdTourReceipt = gdTourBeginPackageInstall(command);
    } catch (_) { /* An unrelated/invalid request cannot grant ownership. */ }
  });
  document.addEventListener('htmx:afterRequest', event => {
    const xhr = event.detail?.xhr;
    if (!xhr?.gdTourReceipt || xhr.status < 200 || xhr.status >= 300) return;
    try {
      const encoded = xhr.getResponseHeader('X-Graphden-Package-Receipt');
      const recorded = gdTourRecordPackageInstall(xhr.gdTourReceipt,
        JSON.parse(decodeURIComponent(encoded.replace(/\+/g, ' '))));
      if (recorded && typeof initGraph === 'function') void initGraph().catch(() => {});
    } catch (_) { /* Keep the pending receipt visible for explicit recovery. */ }
  });
}

Object.assign(window, {gdTourBeginEntityCreation, gdTourRecordEntityCreation, gdTourRecordCreatedId,
  gdTourBeginBranchCreation, gdTourRecordBranchReceipt, gdTourRejectBranchCreation,
  gdTourBeginPackagePublish, gdTourRecordPackagePublish,
  gdTourBeginPackageInstall, gdTourRecordPackageInstall});

// Checks read the persisted exact receipts. Installed state is refreshed from
// the branch-scoped API; a typed version input or an earlier success is not a pin.
let _tourPinCheck = null;
function _tourInstalledEntry(check) {
  return _tourState?.created?.find(row => row.type === 'package-install'
    && row.name === check.name && row.version === check.version && row.receipt === 'created'
    && row['branch-name'] === _tourSessionBranch());
}

// Bind a guided uninstall to the pin produced by this session, even if a
// concurrent update replaces it between rendering the panel and clicking.
function _tourGuardUninstall(event) {
  const request = event.detail;
  if (request?.verb !== 'delete' || typeof _tourState === 'undefined' || !_tourState) return;
  const check = _tourStep()?.check;
  if (check?.kind !== 'package-pin' || !check['absent?']) return;
  const url = new URL(request.path, location.href);
  if (url.pathname !== API.api_packages_uninstall) return;
  const entry = _tourInstalledEntry(check);
  if (!entry?.id || !_tourPrincipalMatches(_tourState) || url.searchParams.get('name') !== entry.name) {
    event.preventDefault();
    return;
  }
  url.searchParams.set('expected-id', entry.id);
  request.path = url.pathname + url.search;
}

function _tourPackagePinPasses(check) {
  const entry = _tourInstalledEntry(check);
  if (!entry || !_tourPrincipalMatches(_tourState)) return false;
  const key = JSON.stringify([_tourState.lessonId, _tourState.step, entry.id, entry.version,
    entry['branch-id'], _tourState.principal, !!check['absent?']]);
  if (_tourPinCheck?.key === key && Date.now() - _tourPinCheck.at < 1000) return _tourPinCheck.allowed;
  if (_tourPinCheck?.key === key && _tourPinCheck.pending) return false;
  const snapshot = {_state: _tourState, key, at: Date.now(), pending: true, allowed: false};
  _tourPinCheck = snapshot;
  authFetch(API.api_packages_installed, {headers: {'X-Graphden-Branch': entry['branch-id']}})
    .then(async response => {
      if (!response.ok) throw new Error('Installed packages unavailable');
      const rows = await response.json();
      if (_tourPinCheck !== snapshot || _tourState !== snapshot._state || !_tourPrincipalMatches(_tourState)
          || _tourSessionBranch() !== entry['branch-name']) return;
      if (!Array.isArray(rows)) return;
      if (check['absent?']) {
        snapshot.allowed = rows.every(row => row.id !== entry.id && row['package-name'] !== entry.name);
        return;
      }
      snapshot.allowed = rows.some(row => row.id === entry.id
        && row['branch-id'] === entry['branch-id'] && row['package-name'] === entry.name && row.version === entry.version);
    }).catch(() => { snapshot.allowed = false; })
    .finally(() => { snapshot.pending = false; snapshot.at = Date.now(); });
  return false;
}

function _tourPackageReferencePasses(check) {
  const owner = _tourState?.created?.find(row => row.type === 'fn' && row.name === check.owner
    && row.id && row.receipt === 'created');
  const namespaces = _tourState?.created?.filter(row => row.type === 'ns' && row.materialized
    && row['package-name'] === check.name && row.version === check.version && row.receipt === 'created') || [];
  if (!owner || !_tourPrincipalMatches(_tourState) || !namespaces.length || typeof lookups === 'undefined' || !lookups) return false;
  const input = window.gdStructuredInputFor?.(owner.id);
  if (input?.status !== 'available' || !Array.isArray(input.occupied)
    || !Array.isArray(check.path) || !check.path.length) return false;
  const matches = input.occupied.filter(field => _tourJsonEquals(field.path, check.path));
  if (matches.length !== 1 || !matches[0]['binding-id'] || !matches[0]['version-id']) return false;
  const referenced = lookups.fnMap?.get(matches[0]['edit-ref']?.id);
  return referenced?.name === check.fn
    && namespaces.some(namespace => namespace.id === referenced['namespace-id']);
}

function _tourOwnedEntityPasses(check) {
  const entry = _tourState?.created?.find(row => row.type === check.type && row.name === check.name
    && row.id && row.receipt === 'created');
  if (!entry || !_tourPrincipalMatches(_tourState)) return false;
  return check.type === 'ns' ? !!graphData?.namespaces?.some(row => row.id === entry.id && row.name === entry.name)
    : !!lookups?.fnMap?.get(entry.id) && (!check['selected?'] || selectedFnId === entry.id);
}

function _tourPackagePublishedPasses(check) {
  return !!_tourState?.created?.some(row => row.type === 'package-version'
    && row.name === check.name && row.version === check.version && row.id && row['content-hash']
    && row.receipt === 'created') && _tourPrincipalMatches(_tourState);
}
