// The protected resolver chooses ordinary graph identities. The bounded evaluator
// supplies data; callbacks, search, navigation and the DOM ABI stay host-owned.
(() => {
  const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;
  const statuses = new Map();
  const runtimeIdentities = new Map();
  let catalog = null;
  const organization = () => typeof graphdenCurrentOrg === 'string' && graphdenCurrentOrg ? graphdenCurrentOrg : 'public';
  let configuration = null;
  let generation = 0;
  let planQueue = [];
  const planBatches = new Set();
  const branch = () => typeof getCurrentBranchName === 'function' ? getCurrentBranchName() : 'main';
  function contextStamp() {
    return JSON.stringify([window.gdPrefOwner, organization(), branch()]);
  }
  function stamp() { return contextStamp() + ':' + generation; }
  function selection() {
    return configuration?.stamp === stamp() ? configuration.selection : null;
  }
  function eligible() {
    return !!window.gdPrefsReady && !!window.gdPrefOwner
      && !(typeof window.graphdenAccountsMode === 'function' && window.graphdenAccountsMode()
        && !window.isAuthenticated?.());
  }
  function status(component, message) {
    if (message) window.gdUILoading?.error(component, 'could not be loaded. Built-in controls are available.');
    if (statuses.get(component) === message) return;
    statuses.set(component, message);
    window.dispatchEvent(new Event('gd-ui-components-status'));
  }
  function runtime(plan, options) {
    const evaluator = window.GraphdenBrowser.createRuntime(plan, options);
    return {...evaluator, hasEntry(entry) { return Object.hasOwn(plan.entries, entry); },
      run(entry, supplied = {}, operationBudget = null) {
      const identity = plan.entries[entry];
      const accepted = new Set(plan.inputs[identity].accepted);
      // A graph edit can remove a formerly free input. Only the fixed host's
      // supplied fields can flow in; the evaluator still checks required ones.
      const argumentsForGraph = Object.fromEntries(Object.entries(supplied).filter(([name]) => accepted.has(name)));
      return evaluator.run(entry, argumentsForGraph, operationBudget);
    }};
  }
  const cancelled = () => new DOMException('Selection changed', 'AbortError');
  function directPlan(component, signal) {
    return window.authFetch(window.API.api_ui_configuration_plan, {
      method: 'POST', signal, cache: 'no-store',
      headers: {'Content-Type': 'application/json'}, body: JSON.stringify({component}),
    });
  }
  function settlePlan(entry, response, error = null) {
    entry.signal?.removeEventListener('abort', entry.abort);
    if (entry.done) return;
    entry.done = true;
    if (entry.signal?.aborted || entry.started !== stamp()) entry.reject(cancelled());
    else if (error) entry.reject(error);
    else entry.resolve(response);
  }
  function needsPolicyRefresh(response, result) {
    return response.status === 422 && !response.ok && result.ok === false
      && result.code === 'policy-refresh-required' && result.retryable === true;
  }
  async function sendPlans(entries) {
    const controller = new AbortController();
    planBatches.add(entries);
    for (const entry of entries) { entry.transport = controller; entry.peers = entries; }
    const components = [...new Set(entries.map(entry => entry.component))];
    try {
      if (components.length === 1 && entries.length === 1) {
        settlePlan(entries[0], await directPlan(components[0], controller.signal));
        return;
      }
      const response = await window.authFetch(window.API.api_ui_configuration_plan, {
        method: 'POST', signal: controller.signal, cache: 'no-store',
        headers: {'Content-Type': 'application/json'}, body: JSON.stringify({components}),
      });
      const result = await response.json();
      // All roles read the same stale snapshot. Let their bounded policy
      // waits run before any new reads instead of fanning out immediately.
      if (needsPolicyRefresh(response, result)) {
        const refusal = {status: response.status, ok: false, json: async () => result};
        for (const entry of entries) settlePlan(entry, refusal);
        return;
      }
      const items = new Map();
      if (response.ok && result.ok === true && Array.isArray(result.items)) {
        for (const item of result.items) {
          if (!components.includes(item.component) || items.has(item.component)
            || !Number.isInteger(item.result?.status) || item.result.status < 200 || item.result.status > 599
            || typeof item.result.body !== 'string') throw new Error('Invalid component batch');
          items.set(item.component, item.result);
        }
      }
      if (items.size !== components.length) {
        // A global refusal or older server cannot suppress otherwise valid
        // independent components. Retry each read once through its old path.
        await Promise.all(entries.map(async entry => {
          if (entry.done || entry.started !== stamp()) { settlePlan(entry, null, cancelled()); return; }
          const independent = new AbortController();
          entry.transport = independent;
          entry.peers = [entry];
          try { settlePlan(entry, await directPlan(entry.component, independent.signal)); }
          catch (error) { settlePlan(entry, null, error); }
        }));
        return;
      }
      for (const entry of entries) {
        const item = items.get(entry.component);
        settlePlan(entry, new Response(item.body, {status: item.status, headers: item.headers}));
      }
    } catch (error) {
      for (const entry of entries) settlePlan(entry, null, error);
    } finally {
      planBatches.delete(entries);
    }
  }
  function flushPlans() {
    const queued = planQueue;
    planQueue = [];
    const groups = new Map();
    for (const entry of queued) {
      if (entry.done || entry.started !== stamp()) { settlePlan(entry, null, cancelled()); continue; }
      const group = groups.get(entry.started) || [];
      group.push(entry);
      groups.set(entry.started, group);
    }
    for (const group of groups.values()) {
      // Three roles per snapshot preserve parallel work and leave capacity
      // for a root read beside the eight legacy hosts. Ordinary deployments
      // keep their individual requests unless the fresh preferences opt in.
      const size = window.gdUIPlanBatchMax === 3 ? 3 : 1;
      for (let index = 0; index < group.length; index += size) void sendPlans(group.slice(index, index + size));
    }
  }
  function requestPlan(component, started, signal) {
    return new Promise((resolve, reject) => {
      const entry = {component, started, signal, resolve, reject, done: false, transport: null};
      entry.abort = () => {
        settlePlan(entry, null, cancelled());
        if (entry.transport && entry.peers.every(peer => peer.done)) entry.transport.abort();
      };
      if (signal?.aborted) { entry.abort(); return; }
      signal?.addEventListener('abort', entry.abort, {once: true});
      if (!planQueue.length) void Promise.resolve().then(flushPlans);
      planQueue.push(entry);
    });
  }
  async function loadPlan(component, started, signal) {
    return window.gdReadGraphResponse(
      () => requestPlan(component, started, signal), signal, () => started === stamp(),
      // After a stale-policy refusal, let the root read make progress
      // before repeating the same snapshot check for every component.
      needsPolicyRefresh, undefined, () => window.gdEditorRoot?.isLoading?.());
  }
  function acceptConfiguration(response, result, started) {
    if (!response.ok || !result.ok || !uuid.test(result['selection-id'] || '')
      || !uuid.test(result['configuration-branch-id'] || '')
      || !/^[0-9a-f]{64}$/.test(result['configuration-revision'] || '')
      || !uuid.test(result['configuration-defaults-id'] || '')
      || typeof result['configuration-preference']?.present !== 'boolean'
      || !Object.hasOwn(result['configuration-preference'], 'value')
      || (!result['configuration-preference'].present && result['configuration-preference'].value !== null)) throw new Error('unavailable');
    configuration = {stamp: started, selection: {'fn-id': result['selection-id'],
      'branch-id': result['configuration-branch-id'], branch: branch(), org: organization()},
      revision: result['configuration-revision'], defaults: result['configuration-defaults-id'],
      preference: result['configuration-preference'], custom: result['custom-components']};
    catalog = {stamp: started, roots: result.roots};
  }
  window.gdLoadUIComponentRuntime = async (component, builtin, options = {}, signal) => {
    if (window.gdAccountsReady) await window.gdAccountsReady;
    if (!eligible()) {
      runtimeIdentities.delete(component);
      status(component, '');
      return runtime(builtin, options);
    }
    const started = stamp();
    try {
      const {response, result} = await loadPlan(component, started, signal);
      // A partial personal manifest deliberately leaves other components built in.
      if (response.status === 422 && !response.ok && result.ok === false
        && result.code === 'component-missing' && result.fallback === 'builtin') {
        runtimeIdentities.delete(component);
        status(component, '');
        return runtime(builtin, options);
      }
      const checked = runtime(result.plan, options);
      acceptConfiguration(response, result, started);
      runtimeIdentities.set(component, {stamp: started, id: result['selection-id']});
      status(component, '');
      window.dispatchEvent(new Event('gd-ui-components-status'));
      return checked;
    } catch (error) {
      if (error.name === 'AbortError' || signal?.aborted || started !== stamp()) throw new DOMException('Selection changed', 'AbortError');
      runtimeIdentities.delete(component);
      status(component, 'Personal UI graphs are unavailable. Using built-in components.');
      return runtime(builtin, options);
    }
  };
  let refreshTimer = null;
  function refresh(root = true) {
    window.gdUILoading?.clear(true);
    if (root) void window.gdEditorRoot?.reload();
    generation++;
    for (const entry of [...planQueue, ...[...planBatches].flat()]) entry.abort();
    configuration = null;
    catalog = null;
    runtimeIdentities.clear();
    clearTimeout(refreshTimer);
    refreshTimer = setTimeout(() => {
      void window.gdInspectorGraph?.reload();
      void window.gdExplorerGraph?.reload();
      void window.gdCanvasGraph?.reload();
      void window.gdCanvasValuesGraph?.reload();
      void window.gdCanvasInheritanceGraph?.reload();
      void window.gdCanvasMetadataGraph?.reload();
      void window.gdCanvasTypeStructureGraph?.reload();
      void window.gdCanvasBindingsGraph?.reload();
    }, 0);
  }
  window.gdPrefOnChange((key, _value, detail) => { if (key === 'components') refresh(!detail?.initial); });
  window.addEventListener('gd-auth-changed', () => {
    statuses.clear();
    refresh(false);
    window.dispatchEvent(new Event('gd-ui-components-status'));
  });
  window.addEventListener('gd-graph-changed', () => { if (eligible()) refresh(false); });
  window.addEventListener('focus', () => { if (eligible()) refresh(); });
  document.addEventListener('visibilitychange', () => { if (!document.hidden && eligible()) refresh(); });
  window.gdUIComponentFailed = component => { runtimeIdentities.delete(component); status(component, 'Personal UI graph does not match the component contract. Using built-in controls.'); };
  // A legacy Explorer view can still own its valid toolbar while a newer
  // tree-body section uses the shipped graph. Keep that selection identity.
  window.gdUIComponentSectionFallback = (component, section) => {
    if (component === 'explorer' && section === 'rows') status(component, 'Personal Explorer rows are unavailable. Using built-in row presentation.');
    if (component === 'explorer' && section === 'namespaces') status(component, 'Personal Explorer namespaces are unavailable. Using built-in namespace presentation.');
    if (component === 'explorer' && section === 'diff') status(component, 'Personal Explorer compare presentation is unavailable. Using built-in compare controls.');
  };
  window.gdUIComponentRuntimeIdentity = component => {
    if (['account-menu', 'recents', 'fn-picker', 'tutorial-catalog', 'execution-status', 'execution-path', 'feedback', 'keymap', 'appearance'].includes(component) && window.gdEditorRoot) return window.gdEditorRoot.componentIdentity(component);
    const value = runtimeIdentities.get(component); return value?.stamp === stamp() ? value.id : null; };
  window.gdUIComponentsStatus = () => [...statuses.values()].find(Boolean) || '';
  window.gdUIComponentsSelection = selection;
  window.gdUIConfigurationState = () => configuration?.stamp === stamp() ? {
    selection: configuration.selection, revision: configuration.revision,
    defaults: configuration.defaults, preference: configuration.preference,
    custom: configuration.custom || {},
  } : null;
  window.gdCaptureUIConfiguration = async signal => {
    const started = stamp();
    const {response, result} = await loadPlan('account-menu', started, signal);
    acceptConfiguration(response, result, started);
    window.dispatchEvent(new Event('gd-ui-components-status'));
    return window.gdUIConfigurationState();
  };
  window.gdRefreshUIConfiguration = refresh;
  const editableRoles = {'menu-id': ['account-menu', 'view'], 'menu-update-id': ['account-menu', 'update'],
      'picker-id': ['fn-picker', 'view'], 'recents-id': ['recents', 'view'],
      'recents-initial-id': ['recents', 'initial'], 'recents-update-id': ['recents', 'update'],
      'tutorial-catalog-id': ['tutorial-catalog', 'view'],
      'execution-status-id': ['execution-status', 'view'], 'execution-path-id': ['execution-path', 'view'],
      'feedback-id': ['feedback', 'view'], 'keymap-id': ['keymap', 'view'], 'appearance-id': ['appearance', 'view']};
  window.gdUIComponentsRoots = () => {
    const selected = selection();
    const theme = window.gdPrefRead('theme')?.graph;
    return {...(catalog?.stamp === stamp() ? catalog.roots : {}),
      'configuration-id': selected?.['fn-id'],
      'theme-id': theme?.org === organization() ? theme['fn-id'] : null};
  };
  window.gdUIComponentsEditableRoot = key => {
    const source = window.gdUIComponentsRoots()[key];
    const [component, role] = editableRoles[key] || [];
    return window.gdEditorRoot?.editableRoleId(component, role, source) || source;
  };
})();
