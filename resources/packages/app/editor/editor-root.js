// The handler binding selects the root. Its callable fields select graph behavior;
// the explicit legacy adapter retains the editor's other DOM owners.
(() => {
  const api = window.GraphdenBrowser;
  const field = (value, name) => value instanceof Map ? value.get(api.keyword(name)) : undefined;
  let generation = 0;
  let pending = null;
  let staleScope = null;
  let diagnostic = null;
  let installed = null;
  let loading = null;
  let activity = null;
  const facades = new WeakMap();
  const stamp = () => JSON.stringify([window.gdPrefOwner,
    typeof graphdenCurrentOrg === 'string' ? graphdenCurrentOrg : 'public',
    typeof getCurrentBranchName === 'function' ? getCurrentBranchName() : 'main', window.gdPrefRead?.('components')]);
  async function loadPlan(signal, current) {
    return window.gdReadGraphResponse(
      () => window.authFetch(window.API.api_ui_root_plan, {signal, cache: 'no-store'}),
      signal, current,
      (response, result) => {
        const stale = response.status === 422 && !response.ok && result.ok === false
          && result.code === 'policy-refresh-required' && result.retryable === true;
        staleScope = stale ? stamp() : null;
        return stale;
      });
  }
  function dispose(notify = true) {
    activity?.cancel();
    activity = null;
    installed = null;
    diagnostic?.remove();
    diagnostic = null;
    const legacy = document.getElementById('app');
    if (legacy) delete legacy.dataset.gdRootAdapter;
    if (notify) window.dispatchEvent(new Event('gd-editor-root-changing'));
  }
  function validateCallbacks(callbacks) {
    if (!(callbacks instanceof Map) || !api.isCallable(field(callbacks, 'view'))) throw new Error('Invalid editor component callback');
    for (const [entry, callback] of callbacks) {
      if (!['initial', 'update', 'view', 'query'].some(name => entry === api.keyword(name)) || !api.isCallable(callback)) throw new Error('Invalid editor component callback');
    }
  }
  function componentNow(name) {
    const owner = installed;
    if (!owner || owner.scope !== stamp()) return null;
    const callbacks = field(owner.output, name);
    if (callbacks === undefined) return null;
    validateCallbacks(callbacks);
    const facade = {
      query: field(callbacks, 'query'),
      run(entry, supplied = {}, budget = null) {
        if (installed !== owner || owner.scope !== stamp()) throw new DOMException('Editor root changed', 'AbortError');
        const input = new Map(Object.entries(supplied).map(([key, value]) => [api.keyword(key), value]));
        const result = api.invoke(field(callbacks, entry), input, budget);
        if (result && typeof result.then === 'function') throw new Error('Async result in a synchronous editor callback');
        return result;
      },
    };
    facades.set(facade, {owner, name});
    return Object.freeze(facade);
  }
  function releaseComponent(facade) {
    const receipt = facades.get(facade);
    if (receipt?.owner === installed && installed.accepted.get(receipt.name) === facade) installed.accepted.delete(receipt.name);
  }
  function acceptComponent(facade) {
    const receipt = facades.get(facade);
    if (!receipt || receipt.owner !== installed || installed.scope !== stamp()) return false;
    installed.accepted.set(receipt.name, facade);
    return true;
  }
  function componentIdentity(name) {
    return installed?.scope === stamp() && installed.accepted.has(name) ? installed.selection : null;
  }
  function rootId() { return installed?.scope === stamp() ? installed.rootId : null; }
  function editableRoleId(component, role, sourceId) {
    const candidate = installed?.scope === stamp() ? installed.editableRoles?.[component]?.[role] : null;
    return candidate && candidate['source-id'] === sourceId ? candidate['editable-id'] : null;
  }
  function reload() {
    if (window.gdUIPlansSuspended?.()) return Promise.resolve(false);
    const own = ++generation;
    pending?.abort();
    pending = new AbortController();
    const {signal} = pending;
    dispose();
    const progress = window.gdUILoading?.begin('editor', reload);
    activity = progress;
    let scope;
    const current = () => {
      if (own !== generation || signal.aborted) return false;
      if (scope !== undefined && scope !== stamp()) {
        // A preference may advance while its plan is in flight. The stale
        // response is unusable, but it must leave a successor load behind.
        void reload();
        return false;
      }
      return true;
    };
    loading = (async () => {
      try {
        if (window.gdAccountsReady) await window.gdAccountsReady;
        if (window.gdPrefsInitialReady) await window.gdPrefsInitialReady;
        if (!current()) return;
        scope = stamp();
        const {response, result} = await loadPlan(signal, current);
        if (!current()) return;
        if (!response.ok || result.ok !== true) throw new Error('Editor root source is unavailable');
        const runtime = api.createRuntime(result.plan, {operationLimit: 3000000,
          valueNodeLimit: 120000, serverCall: window.GraphdenServer?.call});
        const argument = result['argument-name'];
        if (argument !== null && typeof argument !== 'string') throw new Error('Invalid editor root argument');
        const output = runtime.run('root', argument === null ? {} : {[argument]: new Map()});
        if (!(output instanceof Map) || typeof field(output, 'legacy') !== 'boolean') throw new Error('Invalid editor root result');
        for (const [key, callbacks] of output) if (key !== api.keyword('legacy')) validateCallbacks(callbacks);
        if (!field(output, 'legacy')) throw new Error('Unsupported editor root adapter');
        const legacy = document.getElementById('app');
        if (!legacy) throw new Error('Editor legacy host is unavailable');
        const selection = result['component-selection-id'];
        if (selection != null && (typeof selection !== 'string' || !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(selection))) throw new Error('Invalid editor selection receipt');
        const rootId = result['root-id'];
        if (typeof rootId !== 'string' || !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(rootId)) throw new Error('Invalid editor root identity');
        const editableRoles = result['editable-role-ids'] || {};
        if (typeof editableRoles !== 'object' || Array.isArray(editableRoles)
          || Object.values(editableRoles).some(roles => !roles || typeof roles !== 'object'
            || Object.values(roles).some(identity => !identity || typeof identity !== 'object'
              || !['source-id', 'editable-id'].every(key => typeof identity[key] === 'string'
                && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(identity[key]))))) {
          throw new Error('Invalid editor role identities');
        }
        installed = {scope, output, selection: selection ?? null, rootId, editableRoles, accepted: new Map()};
        legacy.dataset.gdRootAdapter = 'legacy';
        if (own === generation) pending = null;
        window.dispatchEvent(new Event('gd-editor-root-ready'));
      } catch (error) {
        if (!current() || error.name === 'AbortError') return;
        // reload already retired the prior root. A native picker opened
        // during this load belongs to the current account and branch.
        dispose(installed !== null);
        if (window.gdUILoading) {
          // dispose retires the previous activity together with the old root.
          activity = window.gdUILoading.begin('editor', reload);
          window.gdUILoading.error('editor', 'Editor configuration could not be loaded.');
        } else diagnostic = document.createElement('div');
        if (diagnostic) {
          diagnostic.setAttribute('role', 'status');
          diagnostic.textContent = 'Editor configuration could not be loaded.';
          document.getElementById('app')?.before(diagnostic);
        }
        if (own === generation) pending = null;
        window.dispatchEvent(new CustomEvent('gd-editor-root-error', {detail: {message: error.message}}));
      } finally {
        if (own === generation) staleScope = null;
        progress?.finish();
      }
    })();
    return loading;
  }
  window.gdEditorRoot = {
    reload, componentNow, acceptComponent, releaseComponent, componentIdentity, rootId, editableRoleId,
    isLoading: () => !!pending && !pending.signal.aborted,
    isWaitingForPolicy: () => !!pending && !pending.signal.aborted && staleScope === stamp(),
    async component(name) {
      for (;;) {
        const awaited = loading || reload();
        await awaited;
        const result = componentNow(name);
        if (result) return result;
        if (loading !== awaited) continue;
        if (installed && installed.scope !== stamp()) {
          void reload();
          continue;
        }
        throw new Error('Editor root component is unavailable');
      }
    },
    dispose() { generation++; pending?.abort(); dispose(); },
  };
  window.addEventListener('pagehide', () => window.gdEditorRoot.dispose());
  for (const event of ['gd-auth-changed', 'gd-graph-changed']) window.addEventListener(event, () => { void reload(); });
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', () => { void reload(); }, {once: true});
  else void reload();
})();
