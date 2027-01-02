// Service settings popover — anchored to the ⚙ button in a root
// fn-card's row-actions popover. Lets the admin declare / edit /
// delete a :service row for the fn, and trigger reconciliation.
//
// Phase 1 contract: a service is a no-arg fn (every slot bound via
// the fn-graph). If the fn has free args the button is disabled
// upstream — we never reach this module for those.
//
// One popover at a time — same dismiss scaffold the execute /
// mismatch / provenance popovers use.

let servicePopoverEl = null;
let servicePopoverAnchor = null;
// One opening owns every callback, including a second opening of the same fn.
let servicePopoverContext = null;
let serviceInstanceTimer = null;

function serviceSessionKey() {
  return JSON.stringify([window.gdAccount?.id || null,
    typeof graphdenCurrentOrg === 'undefined' ? null : graphdenCurrentOrg,
    typeof getCurrentBranchName === 'function' ? getCurrentBranchName() : null]);
}

function serviceContextCurrent(context) {
  return !!context && servicePopoverContext === context && context.session === serviceSessionKey();
}

function showServiceError(el, anchorEl, message) {
  el.textContent = '';
  const error = document.createElement('div');
  error.className = 'service-popover-error';
  error.setAttribute('role', 'alert');
  error.textContent = message;
  el.appendChild(error);
  presentServicePopover(el, anchorEl);
}

// Cached snapshot of /api/services. Refreshed on every open; the
// row-actions popover hasn't been pinned long enough for staleness
// to matter, and we don't want a stale entry to misrepresent
// enabled?/restart-policy.
let servicesCache = null;
let _serviceAuthEpoch = 0;
let _serviceCacheRequest = 0;
let _tenantPlanRequest = 0;


function ensureServicePopoverEl() {
  if (servicePopoverEl) return servicePopoverEl;
  const el = document.createElement('div');
  el.className = 'service-popover';
  el.setAttribute('role', 'dialog');
  el.setAttribute('aria-label', 'Service settings');
  document.body.appendChild(el);
  servicePopoverEl = el;
  return el;
}


function servicePopoverVisible() {
  return !!servicePopoverEl && servicePopoverEl.classList.contains('visible');
}


function hideServicePopover() {
  if (!servicePopoverEl) return;
  servicePopoverEl.classList.remove('visible');
  servicePopoverEl.style.display = 'none';
  if (servicePopoverAnchor) {
    try { servicePopoverAnchor.setAttribute('aria-expanded', 'false'); }
    catch (_) {}
  }
  servicePopoverAnchor = null;
  servicePopoverContext = null;
  if (serviceInstanceTimer !== null) clearTimeout(serviceInstanceTimer);
  serviceInstanceTimer = null;
}


// Every close the user drives (×, a finished save / delete) hands focus back
// to the ⚙ trigger — Escape does the same through installPopoverDismiss.
function closeServicePopover() {
  const back = servicePopoverAnchor;
  hideServicePopover();
  if (back && typeof returnFocusTo === 'function') returnFocusTo(back);
}


// A finished save / delete closes the dialog AND rebuilds the canvas cards
// (so the badge reflects the new state) — which replaces the ⚙ badge focus
// would go back to, dropping it to <body>. Rebuild first, then hand focus to
// the trigger if it survived, else to the same fn's rebuilt root-row trigger
// (its service badge, or — when delete removed the badge — its ⋯).
function closeServicePopoverAndRebuild(fnId) {
  const back = servicePopoverAnchor;
  hideServicePopover();
  if (typeof createNodeOverlays === 'function') createNodeOverlays();
  if (typeof returnFocusTo !== 'function') return;
  if (back?.isConnected && returnFocusTo(back)) return;
  const sel = '[data-root-fn-id="' + fnId + '"]';
  const next = document.querySelector('.service-badge' + sel)
            || document.querySelector('.more-actions-trigger' + sel);
  if (next) returnFocusTo(next);
}


// Show whatever body is in `el` anchored under `anchorEl` — the ONE path for
// the form, the tenant bodies and the load errors, so each gets the same
// visible ×, aria-expanded and focus entry (the dialog traps Tab, so focus
// must start inside it).
function presentServicePopover(el, anchorEl) {
  if (!el.querySelector('.service-popover-close') && typeof ensurePopoverClose === 'function') {
    ensurePopoverClose(el, closeServicePopover, 'Close service settings', { prepend: true });
  }
  if (servicePopoverAnchor && servicePopoverAnchor !== anchorEl) {
    try { servicePopoverAnchor.setAttribute('aria-expanded', 'false'); } catch (_) {}
  }
  try { anchorEl.setAttribute('aria-expanded', 'true'); } catch (_) {}
  el.classList.add('visible');
  anchorBelowClamped(el, anchorEl, {fallbackW: 320, fallbackH: 200});
  servicePopoverAnchor = anchorEl;
  if (typeof focusIntoDialog === 'function') focusIntoDialog(el);
}


// === Tenant mode ===========================================================
//
// In a multi-tenant deployment `:service` is tenant-forbidden, so the platform
// endpoints (`/api/services`, `/api/entities/service`) 403 for a tenant. A
// dedicated-tier tenant instead manages its services through the org-scoped
// `/api/orgs/services*` endpoints (create/list/update/delete via the base
// storage, `:org-id`-gated). We route every service call through those when the
// tenancy addon is active; the tier check is server-side (create 403s a
// non-dedicated org with an "upgrade" message the popover surfaces).
//
// LIMITATION (honest): the tenant list carries DESIRED state only — the
// reconciler's runtime `running` map lives on the tenant's dedicated pod, not
// on the platform handler serving this list, so cross-pod runtime status
// (running / failed) is not shown to a tenant yet (topology-dependent, deferred
// with the dedicated-shard provisioning). A tenant badge shows configured vs
// disabled, never running/failed.
//
// `graphdenTenancyActive()` (a capability header) is NOT enough to route: in a
// multi-tenant deploy the PLATFORM admin (public org) has it too, yet must use
// the platform endpoints. The reliable tenant signal is the quota plan slug —
// nil for the public org, a real slug for a tenant — primed once at startup.
let _tenantPlanTier; // undefined = not primed; null = public/single-tenant; slug otherwise
let _tenantPlanPending = null;
let _tenantPlanSession = null;

// Service routing and the Explorer badge read the same quota at startup.
// Share only in-flight work. A new graph generation needs fresh usage.
let pendingTenantQuota = null;
function tenantQuotaKey() {
  const generation = typeof graphTypeGeneration === 'function' ? graphTypeGeneration() : null;
  return JSON.stringify([_serviceAuthEpoch, serviceSessionKey(), generation]);
}
function readTenantQuota() {
  const key = tenantQuotaKey();
  if (pendingTenantQuota?.key === key) return pendingTenantQuota.promise;
  const entry = {key};
  entry.promise = (async () => {
    const response = await authFetch(API.api_orgs_quota, {method: 'GET'});
    if (!response?.ok) throw new Error('Quota unavailable');
    return response.json();
  })().finally(() => {
    if (pendingTenantQuota === entry) pendingTenantQuota = null;
  });
  pendingTenantQuota = entry;
  return entry.promise;
}

function primeTenantPlan() {
  const session = serviceSessionKey();
  if (_tenantPlanTier !== undefined && _tenantPlanSession === session) return Promise.resolve(true);
  if (_tenantPlanPending?.session === session) return _tenantPlanPending.promise;
  _tenantPlanTier = undefined;
  const request = ++_tenantPlanRequest;
  const epoch = _serviceAuthEpoch;
  const pending = {session};
  pending.promise = readTenantPlan(request, epoch, session).finally(() => {
    if (_tenantPlanPending === pending) _tenantPlanPending = null;
  });
  _tenantPlanPending = pending;
  return pending.promise;
}

async function readTenantPlan(request, epoch, session) {
  let tier = null;
  const selfHosted = typeof graphdenTenancyActive === 'function' && !graphdenTenancyActive();
  if (!selfHosted && typeof API === 'object' && typeof API.api_orgs_quota !== 'undefined') {
    try {
      tier = (await readTenantQuota())?.plan || null;
    } catch (_) { return false; }
  }
  if (request !== _tenantPlanRequest || epoch !== _serviceAuthEpoch || session !== serviceSessionKey()) return false;
  _tenantPlanTier = tier;
  _tenantPlanSession = session;
  return true;
}

// A real tenant (org ≠ public) — its services live under `:org-id`, reachable
// only through `/api/orgs/services*`. The badge/list layer uses this.
function isRealTenant() { return !!_tenantPlanTier; }

// May MANAGE services: only the dedicated tier (own cgroup-limited pod). The
// create/edit form + the write routes gate on this; a real-but-not-dedicated
// tenant gets an upgrade note instead of a form. Server enforces it regardless.
function tenantServiceMode() { return _tenantPlanTier === 'dedicated'; }


// === API helpers ===========================================================

async function fetchServices() {
  if (_tenantPlanTier === undefined || _tenantPlanSession !== serviceSessionKey()) {
    if (!await primeTenantPlan()) return null;
  }
  const listUrl = isRealTenant() ? API.api_orgs_services : API.api_services;
  try {
    const r = await authFetch(listUrl, { method: 'GET' });
    if (!r.ok) {
      if (r.status !== 401) {
        console.error(listUrl + ' HTTP', r.status, r.statusText);
      }
      return null;
    }
    const body = await r.json();
    // Normalise: the tenant endpoint returns a bare array of desired-state rows;
    // the platform endpoint returns `{services, running}`. Downstream readers
    // expect `{services}`, so wrap the tenant array (no runtime `running`).
    return Array.isArray(body) ? { services: body } : body;
  } catch (err) {
    console.error(listUrl + ' fetch threw', err);
    return null;
  }
}


// Side effect: also refreshes servicesCache so subsequent sync reads
// (`getServiceForFnId` for the badge, `loadAllServiceFnIds` for the
// sidebar filter) see the freshest data without a duplicate roundtrip.
async function refreshServicesCache(context) {
  const request = ++_serviceCacheRequest;
  const epoch = _serviceAuthEpoch;
  const session = serviceSessionKey();
  const cache = await fetchServices();
  if (request !== _serviceCacheRequest || epoch !== _serviceAuthEpoch || session !== serviceSessionKey()
      || (context && !serviceContextCurrent(context))) return null;
  servicesCache = cache;
  return servicesCache;
}


// Public — Set<fn-id> covered by ANY :service row (enabled or not).
// Used by the sidebar's "Only services" filter to decide which fn
// items survive the prune. Returns an empty set when the API is
// unreachable so callers see "no services" instead of crashing.
async function loadAllServiceFnIds() {
  const cache = servicesCache || await loadServicesEager();
  if (!cache?.services) return new Set();
  return new Set(cache.services.map((s) => s['fn-id']));
}


// fn-id → service row index, rebuilt only when `servicesCache` changes
// (identity-keyed). getServiceForFnId is called ~3× per sidebar row on every
// tree render, so a linear `.find` per call is O(rows × services) — at scale
// (a cloud org with hundreds of services) that dominates. The Map makes each
// lookup O(1). Built lazily so it costs nothing until the first classify.
let _svcByFnId = null;
let _svcMapSrc = null;
function serviceIndex() {
  if (_svcMapSrc !== servicesCache) {
    _svcByFnId = new Map();
    for (const s of (servicesCache?.services || [])) _svcByFnId.set(s['fn-id'], s);
    _svcMapSrc = servicesCache;
  }
  return _svcByFnId;
}

// Synchronous read of the cached service for `fnId` — used by the
// fn-card badge renderer. Returns the service row + running state,
// or null when no entry exists. Does NOT trigger a fetch (badge
// render happens hot, on every overlay rebuild); the cache must be
// primed via loadServicesEager() at editor startup.
function getServiceForFnId(fnId) {
  if (!servicesCache?.services) return null;
  return serviceIndex().get(fnId) || null;
}


// Synchronous count of DISTINCT fns covered by a :service row — the
// sidebar services lens-chip count. null while the cache is unprimed
// (the chip shows no number rather than a lying 0).
function getAllServiceFnIdCount() {
  if (!servicesCache?.services) return null;
  return serviceIndex().size;
}


// Namespace-ids holding at least one service-backed fn — from the
// enriched rows' `namespace-id` (joined server-side off the fn table).
// The services LENS uses this to keep a not-yet-loaded namespace
// visible: the service fn's row only reaches fnMap after an expand,
// but its namespace is knowable from this cache alone. Identity-keyed
// memo like serviceIndex; empty set while unprimed.
let _svcNsIds = null;
let _svcNsIdsSrc = null;
function serviceNsIds() {
  if (_svcNsIdsSrc !== servicesCache) {
    _svcNsIds = new Set();
    for (const s of (servicesCache?.services || [])) {
      if (s['namespace-id']) _svcNsIds.add(s['namespace-id']);
    }
    _svcNsIdsSrc = servicesCache;
  }
  return _svcNsIds;
}


// Render-state classifier used by the badge. Returns one of:
//   'running'   — a live copy (stopper-set, or the reconciler says so)
//   'failed'    — start-failed-at recorded / retries exhausted
//   'backoff'   — exited in place; the restart is delayed (state from
//                 `running.state`, next attempt in `next-attempt-at`)
//   'exited'    — exited in place; the restart policy leaves it down
//   'elsewhere' — another executor holds its lock (not-our-lock)
//   'disabled'  — :enabled? false (admin parked the row)
//   'pending'   — enabled but not yet started (no running entry)
// The three middle states arrive via the reconciler's verdict
// (`running.state`); before it, every placeholder read as 'pending'.
function serviceBadgeState(svc) {
  if (!svc) return null;
  if (!svc['enabled?']) return 'disabled';
  const r = svc.running;
  const verdict = r?.state;
  if (verdict === 'backoff') return 'backoff';
  if (verdict === 'exited') return 'exited';
  if (verdict === 'not-our-lock') return 'elsewhere';
  if (r?.['start-failed-at'] || verdict === 'start-failed') return 'failed';
  if (r?.['stopper-set?'] || verdict === 'running') return 'running';
  return 'pending';
}


// The sidebar and startup badges need the same list. Explicit refreshes
// after edits still start a new request and supersede any pending read.
let _serviceListPending = null;
function loadServicesEager() {
  const session = serviceSessionKey();
  if (_serviceListPending?.session === session && _serviceListPending.request === _serviceCacheRequest) {
    return _serviceListPending.promise;
  }
  const promise = refreshServicesCache();
  const pending = {session, request: _serviceCacheRequest};
  pending.promise = promise.finally(() => {
    if (_serviceListPending === pending) _serviceListPending = null;
  });
  _serviceListPending = pending;
  return pending.promise;
}


async function saveService(existingId, fnId, data) {
  // existing service → PUT/update; new → POST/create. Form-encoded body — same
  // shape both the platform `parse-service-from-form` and the tenant seam's
  // coercion accept.
  const body = new URLSearchParams();
  body.set('fn-id', fnId);
  body.set('enabled?', data.enabled ? 'true' : 'false');
  body.set('restart-policy', data.restartPolicy);
  body.set('cardinality', data.cardinality);
  // `:pool-size` only matters for :cardinality pool. Emit it when set so a
  // PUT can change the pod count; a blank value clears the column (the
  // reconciler degrades a :pool row with no size to a singleton).
  if (data.poolSize) body.set('pool-size', data.poolSize);
  // `:branch-id` is optional on the wire: an empty string clears the
  // field (legacy no-branch-id behavior), a UUID scopes the run to
  // that branch's ExecutionContext. We always emit the key so a PUT
  // can switch a service from "any branch" to "this branch" and back.
  if (data.branchId) body.set('branch-id', data.branchId);
  if (!existingId && data.createId) body.set('create-id', data.createId);
  let url;
  let method = 'POST';
  if (tenantServiceMode()) {
    // Tenant routes are all POST form (the bare reitit router can't co-locate
    // GET+POST, so update/delete have their own paths); the id rides the body.
    if (existingId) body.set('id', existingId);
    url = existingId ? API.api_orgs_services_update : API.api_orgs_services_create;
  } else {
    url = existingId
      ? API.api_entities_type_id('service', existingId)
      : API.api_entities_type('service');
    method = existingId ? 'PUT' : 'POST';
  }
  return authFetch(url, {
    method,
    headers: {'Content-Type': 'application/x-www-form-urlencoded'},
    body: body.toString(),
  });
}


async function deleteService(serviceId) {
  if (tenantServiceMode()) {
    return authFetch(API.api_orgs_services_delete, {
      method: 'POST',
      headers: {'Content-Type': 'application/x-www-form-urlencoded'},
      body: new URLSearchParams({ id: serviceId }).toString(),
    });
  }
  return authFetch(API.api_entities_type_id('service', serviceId),
                   {method: 'DELETE'});
}


async function reconcileServices() {
  // Tenant mode: no manual reconcile. The create/update/delete write fires a
  // NOTIFY that the tenant's own reconciler (on its dedicated pod) picks up;
  // the platform `/api/services/reconcile` is not a tenant endpoint. Report
  // success so the save/delete flow proceeds to its cache-refresh + re-render.
  if (isRealTenant()) return { ok: true };
  return authFetch(API.api_services_reconcile, {method: 'POST'});
}


// === Render ================================================================
//
// Body hiccup is server-rendered (`GET /partials/service-popover`).
// JS owns: outer mount lifecycle, anchored positioning, dismissal,
// and the save/delete handler logic. The partial emits stable
// `data-existing-service-id` (empty for new rows) on the save +
// delete buttons so the handler picks PUT/POST + which row id to
// target without a separate /api lookup.

// Not cached: the body carries LIVE state — the service's status and the
// "Running copies" list with each copy's heartbeat — which a cached copy
// froze at the first open for the rest of the session.


// Tenant-mode popover body — client-rendered (the server partial reads the
// tenant-forbidden `:service` and is fleet-complex: cardinality / displacement /
// advisory-lock gating, none of which apply to a dedicated tenant on its own
// pod). Deliberately minimal: enabled? + restart-policy + save/delete. Emits the
// SAME class names + `data-existing-service-id` the server partial does, so the
// shared `wireServicePopoverHandlers` binds it unchanged — and the absent
// cardinality / pool-size controls default to singleton / none there. The
// branch is resolved explicitly and is read-only on this dedicated form.
function servicePopoverTitle(fnEntity, existingId) {
  return (existingId ? 'Service: :' : 'Make service: :') + (fnEntity.name || '(anonymous)');
}

function tenantServicePopoverHtml(fnEntity, svc, branch) {
  const existingId = gdEscapeHtml(svc?.id || '');
  const enabled = svc ? !!svc['enabled?'] : true;
  const policy = svc?.['restart-policy'] || 'always';
  const radio = (val, label) =>
    '<label><input type="radio" name="service-restart-policy" value="' + val + '"'
    + (policy === val ? ' checked' : '') + '> ' + label + '</label>';
  return ''
    + '<div class="service-popover-header">'
    +   '<span class="service-popover-title">' + gdEscapeHtml(servicePopoverTitle(fnEntity, existingId)) + '</span>'
    +   '<button class="service-popover-close" aria-label="Close">×</button>'
    + '</div>'
    + '<div class="service-popover-body">'
    +   '<label class="service-popover-enabled-row">'
    +     '<input type="checkbox" class="service-popover-enabled"'
    +     (enabled ? ' checked' : '') + '> Enabled'
    +   '</label>'
    +   '<div class="service-popover-policy" role="radiogroup" aria-label="Restart policy">'
    +     '<div class="service-popover-policy-label">Restart policy</div>'
    +     radio('always', 'Always') + radio('on-failure', 'On failure') + radio('never', 'Never')
    +   '</div>'
    +   '<p class="service-popover-note">Branch: ' + gdEscapeHtml(branch.label) + '</p>'
    +   '<p class="service-popover-note">Runs on your dedicated executor.</p>'
    +   (existingId ? '<div class="service-popover-live" aria-live="polite">Loading running copies…</div>' : '')
    + '</div>'
    + '<div class="service-popover-actions">'
    +   '<button class="service-popover-save-btn" data-existing-service-id="' + existingId + '">'
    +     (existingId ? 'Save & reconcile' : 'Create & reconcile') + '</button>'
    +   (existingId
        ? '<button class="service-popover-delete-btn" data-existing-service-id="'
          + existingId + '">Delete service</button>'
        : '')
    + '</div>';
}


async function serviceBranchForDialog(svc, context) {
  const response = await authFetch(API.api_branches);
  if (!response.ok) throw new Error('Branch lookup failed (HTTP ' + response.status + ')');
  const body = await response.json();
  const rows = Array.isArray(body) ? body : body?.branches;
  if (!Array.isArray(rows)) throw new Error('Branch lookup unavailable');
  // Existing rows keep their original branch, including legacy null. New
  // services require the exact active branch; lookup failure never means main.
  if (svc && !svc['branch-id']) return {id: null, label: 'Default branch (legacy service)'};
  const branch = rows.find(row => svc ? row.id === svc['branch-id'] : row.name === context.branch);
  if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(branch?.id || '')
      || !branch.name) throw new Error('Service branch unavailable');
  return {id: branch.id, label: branch.name};
}

async function readServiceInstances(serviceId) {
  const response = await authFetch('/partials/service-instances?service-id=' + encodeURIComponent(serviceId));
  if (!response.ok) throw new Error('Running copies unavailable (HTTP ' + response.status + ')');
  const html = await response.text();
  const holder = document.createElement('div');
  holder.innerHTML = html;
  const rows = holder.querySelector('.service-popover-instances');
  const raw = rows?.dataset.instanceCount;
  const count = Number(raw);
  if (rows?.dataset.serviceId !== serviceId || !/^\d+$/.test(raw || '') || !Number.isSafeInteger(count)) {
    throw new Error('Running copies unavailable');
  }
  return {count, html};
}

async function refreshServiceInstances(el, serviceId, context) {
  const host = el.querySelector('.service-popover-live');
  if (!host || !serviceContextCurrent(context)) return;
  try {
    const result = await readServiceInstances(serviceId);
    if (!serviceContextCurrent(context)) return;
    host.innerHTML = result.html;
  } catch (error) {
    if (!serviceContextCurrent(context)) return;
    host.textContent = error.message;
  }
  serviceInstanceTimer = setTimeout(() => refreshServiceInstances(el, serviceId, context), 4000);
}

async function showTenantServicePopover(el, fnEntity, anchorEl, context) {
  try {
    const cache = await refreshServicesCache(context);
    if (!serviceContextCurrent(context)) return;
    if (!Array.isArray(cache?.services)) throw new Error('Service lookup unavailable');
    const svc = getServiceForFnId(context.fnId);
    const branch = await serviceBranchForDialog(svc, context);
    if (!serviceContextCurrent(context)) return;
    el.innerHTML = tenantServicePopoverHtml(fnEntity, svc, branch);
    wireServicePopoverHandlers(el, fnEntity, context, branch.id);
    presentServicePopover(el, anchorEl);
    if (svc) void refreshServiceInstances(el, svc.id, context);
  } catch (error) {
    if (serviceContextCurrent(context)) showServiceError(el, anchorEl, error.message);
  }
}

function showTenantPopoverBody(el, anchorEl, bodyHtml) {
  el.innerHTML = bodyHtml;
  const close = el.querySelector('.service-popover-close');
  if (close) close.addEventListener('click', (e) => { e.stopPropagation(); closeServicePopover(); });
  presentServicePopover(el, anchorEl);
}


async function showServicePopover(fnEntity, anchorEl) {
  if (window.gdGraphEditsReady?.() === false) return;
  if (!fnEntity || !anchorEl) return;
  const el = ensureServicePopoverEl();
  if (serviceInstanceTimer !== null) clearTimeout(serviceInstanceTimer);
  serviceInstanceTimer = null;
  const context = {fnId: fnEntity.id, session: serviceSessionKey(),
    branch: typeof getCurrentBranchName === 'function' ? getCurrentBranchName() : null};
  servicePopoverContext = context;
  el.textContent = '';
  if (_tenantPlanTier === undefined || _tenantPlanSession !== serviceSessionKey()) {
    const ready = await primeTenantPlan();
    if (!serviceContextCurrent(context)) return;
    if (!ready) { showServiceError(el, anchorEl, 'Service plan unavailable'); return; }
  }
  if (isRealTenant()) {
    // A tenant never reaches the platform server partial (it reads the
    // tenant-forbidden :service). Dedicated tier → the management form; any
    // other tenant tier → an upgrade note.
    if (tenantServiceMode()) { await showTenantServicePopover(el, fnEntity, anchorEl, context); return; }
    showTenantPopoverBody(el, anchorEl, ''
      + '<div class="service-popover-header">'
      +   '<span class="service-popover-title">Service</span>'
      +   '<button class="service-popover-close" aria-label="Close">×</button>'
      + '</div>'
      + '<div class="service-popover-body">'
      +   '<p class="service-popover-note">Persistent services need the dedicated '
      +     'plan — they run on your own executor. Upgrade to enable them.</p>'
      + '</div>');
    return;
  }
  const showError = (message) => showServiceError(el, anchorEl, message);
  let resp;
  try {
    resp = await authFetch(
      '/partials/service-popover?fn-id=' + encodeURIComponent(fnEntity.id));
  } catch (err) {
    if (!serviceContextCurrent(context)) return; // superseded
    showError('Failed to load service settings: ' + (err?.message || 'network error'));
    return;
  }
  if (!serviceContextCurrent(context)) return; // superseded
  if (!resp.ok) {
    showError('Failed to load service settings (HTTP ' + resp.status + ')');
    return;
  }
  const html = await resp.text();
  if (!serviceContextCurrent(context)) return; // superseded
  el.innerHTML = html;
  wireServicePopoverHandlers(el, fnEntity, context);
  presentServicePopover(el, anchorEl);
}


// Bind close / save / delete handlers to the swapped partial body.
// The save and delete buttons carry `data-existing-service-id` —
// non-empty → PUT/DELETE that id, empty → POST a new row.
function wireServicePopoverHandlers(el, fnEntity, context, tenantBranchId) {
  const close = el.querySelector('.service-popover-close');
  if (close) {
    close.addEventListener('click', (e) => {
      e.stopPropagation();
      closeServicePopover();
    });
  }

  const saveBtn = el.querySelector('.service-popover-save-btn');
  if (saveBtn) {
    const existingId = saveBtn.dataset.existingServiceId || '';
    // A new service has no row in the service name index yet.
    const title = el.querySelector('.service-popover-title');
    if (title && fnEntity.name) title.textContent = servicePopoverTitle(fnEntity, existingId);
    const originalLabel = saveBtn.textContent;
    saveBtn.addEventListener('click', async (e) => {
      e.stopPropagation();
      if (!serviceContextCurrent(context)) return;
      saveBtn.disabled = true;
      saveBtn.textContent = 'Saving…';
      const enabled = !!el.querySelector('.service-popover-enabled')?.checked;
      const branchId = tenantServiceMode() ? tenantBranchId
        : el.querySelector('.service-popover-branch-select')?.value || null;
      const policy = el.querySelector('input[name="service-restart-policy"]:checked')?.value
                     || 'always';
      const cardinality = el.querySelector('input[name="service-cardinality"]:checked')?.value
                          || 'singleton';
      const poolSize = el.querySelector('input[name="service-pool-size"]')?.value?.trim() || null;
      // Save + reconcile are TWO independent calls with different
      // failure consequences (see prior version for full rationale).
      let resp;
      let ticket;
      try {
        if (!existingId && typeof gdTourBeginServiceCreation === 'function') {
          ticket = gdTourBeginServiceCreation({id: context.fnId, name: fnEntity.name}, branchId);
        }
        resp = await saveService(existingId, context.fnId,
                                 { enabled, restartPolicy: policy, cardinality, branchId, poolSize, createId: ticket?.id });
        if (ticket) gdTourServiceCreationResult(ticket, resp);
      } catch (err) {
        if (!serviceContextCurrent(context)) return;
        alert('Save failed (network error): ' + (err?.message || err));
        saveBtn.disabled = false;
        saveBtn.textContent = originalLabel;
        return;
      }
      if (!serviceContextCurrent(context)) return;
      if (!resp?.ok) {
        const text = (resp && typeof extractResponseError === 'function')
          ? await extractResponseError(resp) : 'network error';
        if (!serviceContextCurrent(context)) return;
        alert('Save failed (' + (resp?.status) + '): ' + String(text).slice(0, 300));
        saveBtn.disabled = false;
        saveBtn.textContent = originalLabel;
        return;
      }
      // Save succeeded. Reconcile failures are observability-grade —
      // post-edit hook restarts dependent services, periodic
      // reconcile catches anything else.
      try {
        const rec = await reconcileServices();
        if (serviceContextCurrent(context) && rec && !rec.ok) {
          alert('Saved but reconcile failed — restart the pod or call '
                + 'POST /api/services/reconcile manually.');
        }
      } catch (_) { /* swallow — most often AbortError from navigation */ }
      // RE-PRIME the cache (don't just null it). `getServiceForFnId` is a
      // synchronous badge reader that returns null — and never fetches —
      // when the cache is null, so leaving it null made every service
      // badge (including the one just created) render empty until a reload
      // or filter toggle. Re-fetch, then rebuild overlays so the badge
      // appears immediately.
      if (!serviceContextCurrent(context)) return;
      try { await refreshServicesCache(context); } catch (_) { servicesCache = null; }
      if (serviceContextCurrent(context)) closeServicePopoverAndRebuild(fnEntity.id);
    });
  }

  const delBtn = el.querySelector('.service-popover-delete-btn');
  if (delBtn) {
    const existingId = delBtn.dataset.existingServiceId || '';
    delBtn.addEventListener('click', async (e) => {
      e.stopPropagation();
      if (!serviceContextCurrent(context)) return;
      if (!confirm('Delete the :service for :' + (fnEntity.name || '(anonymous)')
                   + '? The running fn will stop on reconcile.')) return;
      delBtn.disabled = true;
      try {
        const r = await deleteService(existingId);
        if (!serviceContextCurrent(context)) return;
        if (!r?.ok) {
          alert('Delete failed (' + (r?.status) + ')');
          delBtn.disabled = false;
          return;
        }
        await reconcileServices();
        if (!serviceContextCurrent(context)) return;
        // Re-prime the cache + rebuild overlays (see the save handler) so
        // the removed badge disappears immediately instead of every badge
        // going blank until reload.
        try { await refreshServicesCache(context); } catch (_) { servicesCache = null; }
        if (serviceContextCurrent(context)) closeServicePopoverAndRebuild(fnEntity.id);
      } catch (err) {
        if (!serviceContextCurrent(context)) return;
        alert('Delete failed (network error): ' + (err?.message || err));
        delBtn.disabled = false;
      }
    });
  }
}


installPopoverDismiss({
  getEl: () => servicePopoverEl,
  getAnchor: () => servicePopoverAnchor,
  isVisible: servicePopoverVisible,
  onDismiss: hideServicePopover,
  trapFocus: true,
  getReturnFocus: () => servicePopoverAnchor,
});


window.addEventListener?.('gd-auth-changed', () => {
  _serviceAuthEpoch++;
  pendingTenantQuota = null;
  _serviceListPending = null;
  _serviceCacheRequest++;
  _tenantPlanRequest++;
  _tenantPlanTier = undefined;
  _tenantPlanPending = null;
  _tenantPlanSession = null;
  hideServicePopover();
  servicesCache = null;
});
window.readServiceInstances = readServiceInstances;
window.showServicePopover = showServicePopover;
window.hideServicePopover = hideServicePopover;
window.loadAllServiceFnIds = loadAllServiceFnIds;
window.getServiceForFnId = getServiceForFnId;
window.serviceBadgeState = serviceBadgeState;
window.loadServicesEager = loadServicesEager;
window.refreshServicesCache = refreshServicesCache;
window.gdWaitForServicePlan = primeTenantPlan;

// May this session manage services at all? The dedicated tier can (own
// cgroup-limited pod); a free / network tenant cannot, and the platform or a
// single-tenant self-host always can. Exported because the tutorial gates its
// services lesson on it — a lesson nobody on this plan can finish is worse
// than one that says so up front.
window.gdServicesManageable = () => _tenantPlanTier !== undefined
  && _tenantPlanSession === serviceSessionKey() && (!isRealTenant() || tenantServiceMode());
