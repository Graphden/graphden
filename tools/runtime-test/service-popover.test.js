'use strict';

// editor-service-popover.js — the ⚙ Service settings dialog. Pinned:
//   * every open re-fetches the partial: its body carries live status and
//     the "Running copies" heartbeats, which a per-fn HTML cache froze at the
//     first open for the rest of the session;
//   * focus moves INTO the dialog on open (it traps Tab), on the form and on
//     the load-error body alike;
//   * a load error still gets a visible ×, and × hands focus back to ⚙;
//   * a finished save / delete rebuilds the cards (replacing ⚙) and hands
//     focus to the fn's rebuilt badge — or its root-row ⋯ when delete
//     removed the badge — never to a detached node (focus would fall to
//     <body>).
// Runs under node's vm over mini-dom; no browser, no stack.

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { createDocument, MiniElement } = require('./mini-dom');

const SRC = fs.readFileSync(path.join(__dirname, '..', '..', 'resources', 'packages',
  'app', 'editor', 'editor-service-popover.js'), 'utf8');

let fails = 0;
let passes = 0;
function assert(cond, msg) {
  if (cond) { passes += 1; return; }
  fails += 1;
  console.error('  ✗ ' + msg);
}

function boot() {
  const doc = createDocument();
  const seen = { fetches: 0, focusedInto: 0, returned: [], xButtons: 0, rebuilds: 0 };
  let reply = () => ({ ok: true, status: 200, text: async () => 'FORM heartbeat-' + seen.fetches });
  const ctx = vm.createContext({
    console, Promise, URLSearchParams,
    setTimeout: () => 1, clearTimeout() {},
    addEventListener: (name, handler) => { seen[name] = handler; },
    getCurrentBranchName: () => seen.branch || 'lesson-queue',
    gdAccount: {id: 'owner'}, graphdenCurrentOrg: 'org-a',
    document: doc,
    API: { api_entities_type_id: (t, id) => '/api/entities/' + t + '/' + id,
           api_services_reconcile: '/api/services/reconcile', api_services: '/api/services',
           api_branches: '/api/branches', api_orgs_services: '/api/orgs/services',
           api_orgs_services_create: '/api/orgs/services/create', api_orgs_services_update: '/api/orgs/services/update' },
    installPopoverDismiss() {},
    anchorBelowClamped() {},
    gdEscapeHtml: (s) => s,
    focusIntoDialog: () => { seen.focusedInto += 1; return true; },
    // Like focusSafely: a node no longer in the document cannot take focus.
    returnFocusTo: (el) => { seen.returned.push(el); return !!el.isConnected; },
    confirm: () => true,
    alert() {},
    // The canvas rebuild after a save / delete: the ⚙ badge focus came from
    // is replaced by a fresh one (or, when `badgeGone`, by the row's ⋯ only).
    createNodeOverlays: () => {
      seen.rebuilds += 1;
      for (const n of doc.querySelectorAll('.card')) n.remove();
      const card = doc.createElement('div');
      card.className = 'card';
      const kind = seen.badgeGone ? 'more-actions-trigger' : 'service-badge';
      const rebuilt = doc.createElement('span');
      rebuilt.className = kind;
      rebuilt.dataset.rootFnId = 'f1';
      card.appendChild(rebuilt);
      doc.body.appendChild(card);
      seen.rebuilt = rebuilt;
    },
    ensurePopoverClose: (el, onClose) => {
      seen.xButtons += 1;
      const b = doc.createElement('button');
      b.className = 'gd-pop-x';
      b.addEventListener('click', () => onClose());
      el.insertBefore(b, el.firstChild);
      return b;
    },
    authFetch: async (url) => {
      if (url.startsWith('/partials/service-popover')) { seen.fetches += 1; return reply(); }
      if (url.startsWith('/api/')) return { ok: true, status: 200, json: async () => ({ services: [] }) };
      return { ok: false, status: 404 };
    },
  });
  ctx.window = ctx;
  // mini-dom does not parse HTML: the partial's body is a marker string, and
  // `FORM …` becomes a header × plus a text node carrying the rest.
  Object.defineProperty(MiniElement.prototype, 'innerHTML', {
    configurable: true,
    get() { return this.textContent; },
    set(v) {
      this.textContent = '';
      if (String(v).startsWith('FORM') || String(v).includes('service-popover-save-btn')) {
        const x = doc.createElement('button');
        x.className = 'service-popover-close';
        this.appendChild(x);
        // An existing service's form: Save & reconcile + Delete service.
        for (const cls of ['service-popover-save-btn', 'service-popover-delete-btn']) {
          const b = doc.createElement('button');
          b.className = cls;
          b.dataset.existingServiceId = String(v).startsWith('FORM') ? 's1'
            : (String(v).match(/data-existing-service-id="([^"]*)"/)?.[1] || '');
          this.appendChild(b);
        }
        this.appendChild(doc.createTextNode(String(v)));
      }
    },
  });
  // `:checked` is beyond mini-dom's selectors — the save reads the restart
  // policy / cardinality radios through it; none ticked → the defaults.
  if (!MiniElement.prototype.__checkedShim) {
    const qs = MiniElement.prototype.querySelector;
    MiniElement.prototype.querySelector = function (sel) {
      return String(sel).includes(':checked') ? null : qs.call(this, sel);
    };
    MiniElement.prototype.__checkedShim = true;
  }
  vm.runInContext(SRC, ctx);
  vm.runInContext('_tenantPlanTier = null; _tenantPlanSession = serviceSessionKey()', ctx);
  // The ⚙ trigger lives on a canvas card, which a rebuild replaces.
  const card = doc.createElement('div');
  card.className = 'card';
  const anchor = doc.createElement('button');
  card.appendChild(anchor);
  doc.body.appendChild(card);
  return { ctx, doc, seen, anchor, setReply: (f) => { reply = f; } };
}

const popover = (doc) => doc.querySelector('.service-popover');

(async () => {
  console.log(' every open re-fetches the live body; focus enters each time');
  {
    const t = boot();
    const fn = { id: 'f1', name: 'svc' };
    await t.ctx.showServicePopover(fn, t.anchor);
    assert(popover(t.doc).textContent.includes('heartbeat-1'), 'first body shown');
    t.ctx.hideServicePopover();
    await t.ctx.showServicePopover(fn, t.anchor);
    assert(t.seen.fetches === 2, 'fetched on each open, got ' + t.seen.fetches);
    assert(popover(t.doc).textContent.includes('heartbeat-2'), 'second open shows the fresh heartbeat');
    assert(t.seen.focusedInto === 2, 'focus moved into the dialog on both opens, got ' + t.seen.focusedInto);
  }

  console.log(' × on the form returns focus to the ⚙ trigger');
  {
    const t = boot();
    await t.ctx.showServicePopover({ id: 'f1', name: 'svc' }, t.anchor);
    popover(t.doc).querySelector('.service-popover-close').click();
    assert(!popover(t.doc).classList.contains('visible'), 'closed');
    assert(t.seen.returned[0] === t.anchor, 'focus handed back to the anchor');
  }

  console.log(' a load error still has a visible × and takes focus');
  {
    const t = boot();
    t.setReply(() => ({ ok: false, status: 500, text: async () => '' }));
    await t.ctx.showServicePopover({ id: 'f1', name: 'svc' }, t.anchor);
    const el = popover(t.doc);
    assert(el.textContent.includes('HTTP 500'), 'error shown');
    const x = el.querySelector('.gd-pop-x');
    assert(!!x, 'error body carries a ×');
    assert(t.seen.focusedInto === 1, 'focus moved into the error dialog');
    x?.click();
    assert(!el.classList.contains('visible') && t.seen.returned[0] === t.anchor, '× closes and returns focus');
  }

  console.log(' after save / delete rebuilds the cards, focus lands on the rebuilt trigger');
  for (const [action, gone] of [['save', false], ['delete', false], ['delete', true]]) {
    const t = boot();
    t.seen.badgeGone = gone;
    await t.ctx.showServicePopover({ id: 'f1', name: 'svc' }, t.anchor);
    popover(t.doc).querySelector('.service-popover-' + action + '-btn').click();
    for (let i = 0; i < 30; i++) await Promise.resolve();
    const label = action + (gone ? ' (badge removed)' : '');
    assert(t.seen.rebuilds === 1, label + ': cards rebuilt once, got ' + t.seen.rebuilds);
    assert(!popover(t.doc).classList.contains('visible'), label + ': closed');
    const last = t.seen.returned[t.seen.returned.length - 1];
    assert(last === t.seen.rebuilt && last?.isConnected,
      label + ': focus handed to the rebuilt ' + (gone ? '⋯' : 'badge'));
  }

  console.log(' dedicated services preserve exact branches and fail closed on lookup errors');
  const branchId = 'a1111111-1111-1111-1111-111111111111';
  const otherBranchId = 'b2222222-2222-2222-2222-222222222222';
  function tenant(t, rows = []) {
    vm.runInContext("_tenantPlanTier = 'dedicated'", t.ctx);
    const requests = [];
    t.ctx.authFetch = async (url, options = {}) => {
      requests.push({url, options});
      return {ok: true, status: 200, json: async () => url === '/api/branches'
        ? [{id: branchId, name: 'lesson-queue'}, {id: otherBranchId, name: 'prod'}] : rows};
    };
    return requests;
  }
  for (const existing of [false, true]) {
    const t = boot();
    const requests = tenant(t, existing ? [{id: 's1', 'fn-id': 'f1', 'branch-id': otherBranchId}] : []);
    await t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    popover(t.doc).querySelector('.service-popover-save-btn').click();
    for (let i = 0; i < 30; i++) await Promise.resolve();
    const write = requests.find(row => row.options.method === 'POST');
    assert(new URLSearchParams(write?.options.body).get('branch-id') === (existing ? otherBranchId : branchId),
      existing ? 'editing preserves original service branch' : 'new service uses exact active branch UUID');
  }
  for (const failedUrl of ['/api/orgs/services', '/api/branches']) {
    const t = boot();
    tenant(t);
    const fetch = t.ctx.authFetch;
    t.ctx.authFetch = async (url, opts) => url === failedUrl ? {ok: false, status: 503} : fetch(url, opts);
    await t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    assert(!popover(t.doc).querySelector('.service-popover-save-btn'), failedUrl + ' failure cannot create on main');
    assert(!!popover(t.doc).querySelector('.service-popover-error'), failedUrl + ' failure is visible');
  }
  for (const changed of ['branch', 'principal', 'authorization']) {
    const t = boot();
    tenant(t);
    let release;
    t.ctx.authFetch = () => new Promise(resolve => { release = resolve; });
    const opening = t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    if (changed === 'branch') t.seen.branch = 'prod';
    if (changed === 'principal') t.ctx.gdAccount = {id: 'other'};
    if (changed === 'authorization') t.seen['gd-auth-changed']();
    release({ok: true, json: async () => []});
    await opening;
    assert(!popover(t.doc).querySelector('.service-popover-save-btn'), changed + ' discards late form');
  }
  {
    const t = boot();
    let first;
    t.setReply(() => new Promise(resolve => { first = resolve; }));
    const opening = t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    t.setReply(() => ({ok: true, text: async () => 'FORM latest'}));
    await t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    first({ok: true, text: async () => 'FORM stale'});
    await opening;
    assert(popover(t.doc).textContent.includes('latest'), 'reopening same UUID ignores old response');
  }

  console.log(' service consumers wait for their shared tenant plan without platform fallback');
  {
    const t = boot();
    vm.runInContext('_tenantPlanTier = undefined', t.ctx);
    t.ctx.API.api_orgs_quota = '/api/orgs/quota';
    t.ctx.graphdenTenancyActive = () => false;
    const fetch = t.ctx.authFetch;
    const urls = [];
    t.ctx.authFetch = (url, opts) => { urls.push(url); return fetch(url, opts); };
    await t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    assert(!urls.includes('/api/orgs/quota') && urls.some(url => url.startsWith('/partials/service-popover')),
      'explicit self-host capability skips an addon quota URL and opens platform services');
    assert(t.ctx.gdServicesManageable(), 'self-host services remain available');
  }
  {
    const t = boot();
    tenant(t);
    const ctx = t.ctx;
    ctx.API.api_orgs_quota = '/api/orgs/quota';
    ctx.isAuthenticated = () => true;
    const badge = ctx.document.createElement('div');
    badge.id = 'quota-usage-badge';
    ctx.document.body.appendChild(badge);
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../../resources/packages/app/editor/editor-quota.js'), 'utf8'), ctx);
    vm.runInContext('_tenantPlanTier = undefined', ctx);
    const requests = [];
    let generation = 1;
    ctx.graphTypeGeneration = () => generation;
    ctx.authFetch = () => new Promise(resolve => requests.push(resolve));
    const first = Promise.all([ctx.primeTenantPlan(), ctx.refreshQuotaBadge()]);
    assert(requests.length === 1, 'quota badge shares startup plan request');
    generation++;
    const second = ctx.refreshQuotaBadge();
    assert(requests.length === 2, 'graph mutation needs fresh quota');
    requests[1]({ok: true, json: async () => ({plan: 'dedicated', fns: {used: 3, max: 5}})});
    await second;
    requests[0]({ok: true, json: async () => ({plan: 'dedicated', fns: {used: 1, max: 5}})});
    await first;
    assert(badge.textContent === 'fns: 3 / 5', 'late startup usage cannot replace newer count');
  }
  for (const consumer of ['dialog', 'list']) {
    const t = boot();
    const requests = tenant(t);
    vm.runInContext('_tenantPlanTier = undefined', t.ctx);
    t.ctx.API.api_orgs_quota = '/api/orgs/quota';
    const fetch = t.ctx.authFetch;
    let release;
    t.ctx.authFetch = (url, options) => url === '/api/orgs/quota'
      ? (requests.push({url}), new Promise(resolve => { release = resolve; })) : fetch(url, options);
    const eager = t.ctx.loadServicesEager();
    const opening = consumer === 'dialog'
      ? t.ctx.showServicePopover({id: 'f1'}, t.anchor) : t.ctx.loadAllServiceFnIds();
    assert(requests.length === 1, consumer + ' coalesces the pending plan and issues no premature service request');
    assert(!t.ctx.gdServicesManageable(), 'unknown plan cannot certify service management');
    release({ok: true, json: async () => ({plan: 'dedicated'})});
    await Promise.all([eager, opening]);
    assert(requests.some(row => row.url === '/api/orgs/services'), consumer + ' uses tenant service route after plan readiness');
    assert(!requests.some(row => row.url === '/api/services' || row.url.startsWith('/partials/service-popover')),
      consumer + ' never requests the platform route');
    if (consumer === 'list') assert(requests.filter(row => row.url === '/api/orgs/services').length === 1,
      'sidebar and startup badges share one service list request');
    if (consumer === 'dialog') assert(!!popover(t.doc).querySelector('.service-popover-save-btn'), 'delayed plan still opens tenant form');
  }
  {
    const t = boot();
    vm.runInContext('_tenantPlanTier = undefined', t.ctx);
    t.ctx.API.api_orgs_quota = '/api/orgs/quota';
    const urls = [];
    t.ctx.authFetch = async url => { urls.push(url); return {ok: false, status: 503}; };
    await t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    assert(urls.length === 1 && !!popover(t.doc).querySelector('.service-popover-error'),
      'failed quota shows a local error without guessing the platform route');
  }

  console.log(' background service metadata stays within its session and latest request');
  {
    const t = boot();
    tenant(t);
    const fetch = t.ctx.authFetch;
    let release;
    t.ctx.authFetch = url => new Promise(resolve => { release = resolve; });
    const old = t.ctx.refreshServicesCache();
    t.ctx.authFetch = (url, opts) => url === '/api/orgs/services'
      ? Promise.resolve({ok: true, json: async () => [{id: 'fresh', 'fn-id': 'other'}]}) : fetch(url, opts);
    await t.ctx.showServicePopover({id: 'f1'}, t.anchor);
    release({ok: true, json: async () => [{id: 'obsolete'}]});
    await old;
    assert(vm.runInContext('servicesCache.services[0].id === "fresh"', t.ctx),
      'old background response cannot overwrite the newer tenant dialog cache');
  }
  {
    const t = boot();
    let release;
    t.ctx.authFetch = () => new Promise(resolve => { release = resolve; });
    const old = t.ctx.refreshServicesCache();
    t.seen['gd-auth-changed']();
    release({ok: true, json: async () => ({services: [{id: 'old-org'}]})});
    await old;
    assert(vm.runInContext('servicesCache === null', t.ctx), 'auth invalidation rejects an old background service cache');
  }
  {
    const t = boot();
    const releases = [];
    t.ctx.authFetch = () => new Promise(resolve => releases.push(resolve));
    const old = t.ctx.refreshServicesCache();
    const latest = t.ctx.refreshServicesCache();
    releases[1]({ok: true, json: async () => ({services: [{id: 'latest'}]})});
    await latest;
    releases[0]({ok: true, json: async () => ({services: [{id: 'old'}]})});
    await old;
    assert(vm.runInContext('servicesCache.services[0].id === "latest"', t.ctx), 'late prior refresh cannot replace latest services');
  }
  for (const change of ['authorization', 'org', 'branch']) {
    const t = boot();
    vm.runInContext('_tenantPlanTier = undefined', t.ctx);
    t.ctx.API.api_orgs_quota = '/api/orgs/quota';
    let release;
    const urls = [];
    t.ctx.authFetch = url => { urls.push(url); return new Promise(resolve => { release = resolve; }); };
    const loading = t.ctx.loadServicesEager();
    if (change === 'authorization') t.seen['gd-auth-changed']();
    if (change === 'org') t.ctx.graphdenCurrentOrg = 'org-b';
    if (change === 'branch') t.seen.branch = 'prod';
    release({ok: true, json: async () => ({plan: 'dedicated'})});
    await loading;
    assert(vm.runInContext('_tenantPlanTier === undefined', t.ctx), change + ' rejects obsolete tenant plan');
    assert(urls.length === 1, change + ' cannot continue into a service request using obsolete tier');
  }

  if (fails) { console.error(`✗ ${fails} failed, ${passes} passed`); process.exit(1); }
  console.log(`✓ ${passes} passed`);
})();
