// Personal graph reads wait only for explicitly classified policy changes.
// Their owners bound attempts and discard replies after selection changes.
window.gdWaitForGraphPolicy = (signal, delay = 1000) => {
  if (signal?.aborted) return Promise.reject(new DOMException('Selection changed', 'AbortError'));
  return new Promise((resolve, reject) => {
    const finish = aborted => {
      clearTimeout(timer);
      signal?.removeEventListener('abort', abort);
      if (aborted) reject(new DOMException('Selection changed', 'AbortError'));
      else resolve();
    };
    const abort = () => finish(true);
    const timer = setTimeout(() => finish(false), delay);
    signal?.addEventListener('abort', abort, {once: true});
  });
};

// A panel mutation can invalidate the graph while its response is still
// pending. Only defer retries of an explicitly stale read. Listen on the
// transport because an HTMX swap can remove the submitting element.
const gdPendingPanelWrites = new Set();
window.addEventListener?.('htmx:beforeSend', event => {
  const {xhr, requestConfig} = event.detail || {};
  if (!xhr || !/^(post|put|patch|delete)$/i.test(requestConfig?.verb)) return;
  xhr.addEventListener('loadstart', () => gdPendingPanelWrites.add(xhr), {once: true});
  xhr.addEventListener('loadend', () => gdPendingPanelWrites.delete(xhr), {once: true});
});

// Read-only graph plans share one bounded transport/policy retry. A lost
// response to a mutation must never be retried here: its commit is unknown.
window.gdReadGraphResponse = async (request, signal, current, retryResponse,
  maxResponseRetries = Number.POSITIVE_INFINITY, retryPending = null) => {
  const deadline = performance.now() + 30000;
  let networkRetries = 0;
  let responseRetries = 0;
  const assertCurrent = () => {
    if (signal?.aborted || !current()) throw new DOMException('Graph read changed', 'AbortError');
  };
  // A write invalidates the plan snapshot before it refreshes the tree.
  // Avoid starting more reads against that snapshot while it is changing.
  // A later graph edit can restart the component loaders during a known
  // policy refusal. Let the root probe readiness for this selection first.
  // Reserve time for an independent read even if the root is slow.
  while (performance.now() < deadline && (globalThis.gdInputWritePending?.()
    || (retryPending && window.gdEditorRoot?.isWaitingForPolicy?.() && performance.now() + 1000 < deadline))) {
    assertCurrent();
    await window.gdWaitForGraphPolicy(signal);
  }
  while (true) {
    assertCurrent();
    let response;
    try {
      response = await request();
    } catch (error) {
      assertCurrent();
      if (error?.name !== 'TypeError' || networkRetries >= 3 || performance.now() >= deadline) throw error;
      networkRetries++;
      await window.gdWaitForGraphPolicy(signal);
      continue;
    }
    const result = await response.json();
    assertCurrent();
    if (retryResponse?.(response, result) && responseRetries < maxResponseRetries
      && performance.now() < deadline) {
      responseRetries++;
      // Fast policy refusals can repeat for the full invalidation window.
      // Back off the network requests, keeping the final retry opportunity.
      const delay = responseRetries <= 2 ? 1000 : 2000;
      const remaining = deadline - performance.now();
      await window.gdWaitForGraphPolicy(signal, Math.min(delay, Math.max(1000, remaining - 1000)));
      assertCurrent();
      while (performance.now() < deadline && (globalThis.gdInputWritePending?.()
        || ((gdPendingPanelWrites.size || retryPending?.()) && performance.now() + 1000 < deadline))) {
        await window.gdWaitForGraphPolicy(signal);
        assertCurrent();
      }
      if (performance.now() < deadline) continue;
    }
    return {response, result};
  }
};
