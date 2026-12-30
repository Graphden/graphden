// Structured lessons use the ordinary branch factory, Extend and its creation receipt.
// A package can offer the sample for this viewer through the subtree read.
const structuredLessonProofs = new WeakMap();

function _tourStructuredBranchMatches(saved, samples = _tourLessons?.['structured-samples']) {
  return !!samples?.[saved?.lessonId] && !!_tourOwnedBranch(saved)
    && saved.sandboxBranch === _tourSessionBranch() && _tourPrincipalMatches(saved)
    && Array.isArray(saved.created) && saved.created.some(row => row?.type === 'branch' && row.id === saved.sandboxBranchId
      && row.name === saved.sandboxBranch && row['base-branch-id'] === saved.sandboxBaseBranchId
      && row.receipt === 'created');
}

function _tourStructuredChild(saved, parentId, templateId = _tourLessons?.['structured-templates']?.[saved?.lessonId], samples = _tourLessons?.['structured-samples']) {
  const sample = samples?.[saved?.lessonId];
  return sample && templateId && templateId === parentId && _tourStructuredBranchMatches(saved, samples) && saved.created.find(row =>
    row?.type === 'fn' && row.name === sample.child && row.id
    && row['parent-id'] === parentId && row['namespace-id'] === null
    && row['branch-id'] === saved.sandboxBranchId && row.receipt === 'created');
}

// Match the lesson's declared tree against free fields and exact stored paths.
// A record disappears from the free surface when all of its leaves are bound.
function _tourStructuredMatches(sample, input, editable) {
  if (!sample?.fields || input?.status !== 'available' || !Array.isArray(input.fields)) return false;
  const occupied = new Map();
  for (const row of input.occupied || []) {
    const key = JSON.stringify(row?.path);
    if (!editable || !row?.['binding-id'] || !row['version-id'] || occupied.has(key)) return false;
    occupied.set(key, row);
  }
  let needsCallback = false;
  function matches(expected, fields, prefix) {
    if (!Array.isArray(fields)) return false;
    const free = new Map(fields.map(field => [field?.name, field]));
    if (free.size !== fields.length || fields.some(f => !f || !Object.hasOwn(expected, f.name))) return false;
    return Object.entries(expected).every(([name, spec]) => {
      const path = [...prefix, name];
      const key = JSON.stringify(path);
      const field = free.get(name);
      const bound = occupied.get(key);
      if (bound) {
        if (!spec.bind) return false;
        occupied.delete(key);
        if (spec.reference) {
          return field?.kind === 'reference-inputs' && matches(spec.reference, field.fields, path);
        }
        return !field && bound.type != null && (!spec.type || JSON.stringify(spec.type) === JSON.stringify(bound.type));
      }
      if (field?.kind === 'reference-inputs') return false;
      if (spec.fields) {
        const partial = [...occupied.values()].some(row => Array.isArray(row.path)
          && row.path.length > path.length && path.every((part, i) => row.path[i] === part));
        if (field && !Array.isArray(field.fields)) return false;
        if (!field && !partial) return false;
        if (editable && spec.bind && !partial && JSON.stringify(field?.['bind-path']) !== key) return false;
        return matches(spec.fields, field?.fields || [], path);
      }
      if (!field || field.kind !== 'input-field') return false;
      if (editable && spec.bind && JSON.stringify(field['bind-path']) !== key) return false;
      if (spec.callable) {
        needsCallback = true;
        return field.type?.[0] === 'fn';
      }
      return JSON.stringify(field.type) === JSON.stringify(spec.type)
        && ['required', 'required-now?'].every(k => !Object.hasOwn(spec, k) || spec[k] === field[k]);
    });
  }
  return matches(sample.fields, input.fields, []) && !occupied.size && (needsCallback || input['run-available'] === true);
}

// The account menu and the catalogue can request the same templates at once.
// Share only pending reads. A graph change invalidates even an unfinished read.
const pendingTourTemplates = new Map();
window.addEventListener?.('gd-graph-changed', () => pendingTourTemplates.clear());

function _tourReadTemplate(id) {
  const prior = pendingTourTemplates.get(id);
  if (prior && _tourStartCurrent(prior.ticket)) return prior.promise;
  const entry = {ticket: _tourStartTicket(false)};
  entry.promise = authFetch(API.api_graph_entities + '?scope=subtree&root-id=' + encodeURIComponent(id),
    {cache: 'no-store'}).then(response => response.ok ? response.json() : null)
    .then(data => pendingTourTemplates.get(id) === entry && _tourStartCurrent(entry.ticket) ? data : null)
    .finally(() => {
      if (pendingTourTemplates.get(id) === entry) pendingTourTemplates.delete(id);
    });
  pendingTourTemplates.set(id, entry);
  return entry.promise;
}

async function _tourScopeStructuredLesson(payload, current) {
  const lessons = payload?.lessons?.filter(item => item?.['template-id']);
  if (!lessons?.length) return payload;
  const saved = _tourState || _tourLoadState();
  const reads = new Map();
  const offers = await Promise.all(lessons.map(lesson => {
    const samples = payload['structured-samples'];
    const sample = samples?.[lesson.id];
    if (!sample?.child) return false;
    const refs = payload['structured-template-refs']?.[lesson.id];
    const required = sample['reference-roles'] || [];
    if (!required.every(role => refs?.[role]) || new Set(required.map(role => refs[role])).size !== required.length) return false;
    return _tourStructuredAvailable(lesson, saved, current, payload['structured-templates']?.[lesson.id], samples, reads);
  }));
  const hidden = new Set();
  lessons.forEach((lesson, index) => {
    if (offers[index] && current()) structuredLessonProofs.set(lesson, _tourStartTicket(false));
    else {
      structuredLessonProofs.delete(lesson);
      hidden.add(lesson);
    }
  });
  return hidden.size ? {...payload, lessons: payload.lessons.filter(item => !hidden.has(item))} : payload;
}

function _tourStructuredLessonProved(lesson) {
  return _tourStartCurrent(structuredLessonProofs.get(lesson));
}

async function _tourStructuredAvailable(lesson, saved, current, templateId, samples, reads = new Map()) {
  const sample = samples?.[lesson?.id];
  if (!sample || !templateId || lesson['template-id'] !== templateId || typeof isAuthenticated !== 'function' || !isAuthenticated()
      || !window.API?.api_graph_entities || !API.api_branches
      || typeof switchToBranch !== 'function') return false;
  const ownsBranch = saved?.lessonId === lesson.id && _tourStructuredBranchMatches(saved, samples);
  if (!ownsBranch && _tourSessionBranch() !== 'main') return false;
  const child = ownsBranch && _tourStructuredChild(saved, templateId, templateId, samples);
  if (ownsBranch && !child) {
    const setup = lesson.steps?.findIndex(step => step.creates?.name === sample.child);
    if (setup >= 0 && saved.step > setup) return false;
  }
  const id = child ? child.id : templateId;
  try {
    if (ownsBranch && (await _tourBranchStatus(saved, saved.sandboxBranch) !== 'available' || !current())) return false;
    if (!reads.has(id)) reads.set(id, _tourReadTemplate(id));
    const data = await reads.get(id);
    if (!data || !current()) return false;
    const row = data.fns?.find(item => item.id === id);
    const input = row?.['structured-input'];
    if (!_tourStructuredMatches(sample, input, !!child)) return false;
    if (child) return (row['namespace-id'] ?? null) === child['namespace-id']
      && row['parent-ids']?.length === 1 && row['parent-ids'][0] === child['parent-id'];
    return input['extend-available'] === true
      && Object.hasOwn(input, 'extend-namespace-id') && input['extend-namespace-id'] === null;
  } catch (_) {
    return false;
  }
}

function _tourStructuredExtend(fn) {
  const target = _tourStep()?.creates;
  const sample = _tourLessons?.['structured-samples']?.[_tourState?.lessonId];
  return sample && _tourLessons?.['structured-templates']?.[_tourState?.lessonId] === fn.id
    && _tourStructuredBranchMatches(_tourState) && target?.type === 'fn'
    && target.name === sample.child && target['parent-id'] === fn.id ? target : null;
}
