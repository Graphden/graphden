// Inheritance writes use one server preview and one atomic apply. The preview
// owns compatibility and the orphan set; client lookups are presentation only.

async function inheritanceRequest(stage, command) {
  const endpoints = { preview: API.api_inheritance_preview, apply: API.api_inheritance_apply };
  const endpoint = endpoints[stage];
  if (!endpoint) throw new Error('Inheritance API is unavailable.');
  const response = await authFetch(endpoint, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(command),
  });
  const result = await response.json().catch(() => null);
  if (!response.ok || !result?.ok) {
    const message = response.status === 401
      ? 'Sign-in expired. Re-authenticate from the top bar.'
      : result?.reason || result?.error || 'Inheritance request failed (HTTP ' + response.status + ').';
    throw new Error(message);
  }
  if (stage === 'apply' && typeof gdToast === 'function') {
    if (result['publication-warnings']?.length) {
      gdToast('Change saved. Refresh the editor to reload derived state.');
    } else if (result['type-warnings']?.length) {
      const detail = typeof safeTypeWarningSummary === 'function'
        ? safeTypeWarningSummary(result['type-warnings'][0]) : '';
      gdToast('Change saved with type warnings.' + (detail ? ' ' + detail : ''));
    }
  }
  return result;
}

function confirmInheritanceOrphans(preview) {
  const ids = preview['orphan-binding-ids'] || [];
  if (!ids.length) return true;
  const target = preview.request['target-fn-id'];
  const fields = target && window.gdStructuredInputFor(target)?.occupied;
  const paths = new Map((fields || []).map(field => [field['binding-id'], field.path]));
  const labels = ids.map(id => {
    const path = paths.get(id);
    return path?.length ? path.join(' › ') + ' (' + id + ')' : id;
  });
  return confirm('Changing parents will delete these input bindings and their contents:\n\n'
    + labels.join('\n') + '\n\nContinue?');
}

async function applyInheritancePreview(preview, beforeApply) {
  if (!preview.allowed) throw new Error(preview.reason || 'This inheritance change is unavailable.');
  if (!confirmInheritanceOrphans(preview)) return null;
  beforeApply?.(preview);
  // Echo the exact consent snapshot. A stale 409 is shown to the user; it
  // never triggers a refreshed preview with silently accepted new deletions.
  return inheritanceRequest('apply', {
    ...preview.request,
    'expected-state': preview['expected-state'],
    'accepted-orphan-binding-ids': preview['orphan-binding-ids'] || [],
  });
}

async function runInheritanceCommand(command) {
  const preview = await inheritanceRequest('preview', command);
  return applyInheritancePreview(preview);
}
