// Only the write phase changes the policy snapshot used by editor plans.
let pendingInputWrites = 0;
globalThis.gdInputWritePending = () => pendingInputWrites > 0;

async function structuredInputRequest(endpoint, body) {
  const response = await authFetch(endpoint, {
    method: 'POST',
    headers: {'Content-Type': 'application/json'},
    body: JSON.stringify(body),
  });
  if (response.status === 401) throw new Error(await responseError(response));
  const result = await response.json().catch(() => null);
  if (!response.ok || !result?.ok) {
    throw new Error(result?.error || 'Structured input request failed (HTTP ' + response.status + ').');
  }
  return result;
}

async function readStructuredOwner(fnId) {
  const response = await authFetch(API.api_graph_entities + '?scope=subtree&root-id=' + encodeURIComponent(fnId));
  if (!response.ok) throw new Error(await responseError(response));
  const graph = await response.json();
  const view = graph.fns?.find(row => row.id === fnId)?.['structured-input'];
  if (view?.status !== 'available') throw new Error('This function’s inputs are unavailable.');
  return view;
}

async function submitStructuredCommand(command, version, current = () => true) {
  const preview = await structuredInputRequest(API.api_structured_input_preview, command);
  if (!current()) return {ok: false, error: 'Refresh the selected function to change this input.'};
  const basis = preview['expected-state'];
  if (!basis) return {ok: false, error: 'The input preview could not be verified.'};
  const proposal = {...command, 'expected-state': basis};
  if (command['binding-id']) {
    if (!version || preview['expected-version'] !== version) {
      return {ok: false, error: 'This binding changed. Refresh the selected function.'};
    }
    proposal['expected-version'] = version;
  }
  return applyStructuredInput(proposal);
}

async function applyStructuredInput(proposal) {
  pendingInputWrites++;
  try {
    return await structuredInputRequest(API.api_structured_input_apply, proposal);
  } finally {
    pendingInputWrites--;
  }
}

function structuredEditorField(field) {
  const edit = {
    path: field.path, type: field.type, bindingId: field['binding-id'], versionId: field['version-id'],
    scalarModes: field['scalar-input-modes'], candidateType: field['candidate-type'],
    displayType: field['display-type'],
  };
  if (Object.hasOwn(field, 'edit-value')) edit.editValue = field['edit-value'];
  if (field['edit-value-format']) edit.editValueFormat = field['edit-value-format'];
  if (field['edit-ref']) edit.editRef = field['edit-ref'];
  return edit;
}

function recordStructuredUndo(command, result, field, label) {
  const version = result['version-id'];
  if (!result.committed || typeof gdUndoRecord !== 'function') return;
  const inverse = {'fn-id': command['fn-id']};
  if (command.action === 'remove') {
    inverse.action = 'bind';
    inverse.path = field.path;
  } else {
    if (!version || !result['binding-id']) return;
    inverse['binding-id'] = result['binding-id'];
    if (command.action === 'bind') inverse.action = 'remove';
    else if (command.action === 'edit') inverse.action = 'edit';
    else return;
  }
  if (inverse.action !== 'remove') {
    if (field.editRef?.id) inverse['ref-fn-id'] = field.editRef.id;
    else if (Object.hasOwn(field, 'editValue')) {
      inverse.value = field.editValue;
      if (field.editValueFormat) inverse['value-format'] = field.editValueFormat;
    } else return;
  }
  gdUndoRecord({
    label: {bind: 'Bound ', edit: 'Edited ', remove: 'Removed '}[command.action] + label,
    async undo() {
      const restored = await submitStructuredCommand(inverse, version);
      if (restored.ok) await loadGraphData();
      return restored;
    },
  });
}

function structuredKeyword(raw) {
  const text = raw.startsWith(':') ? raw.slice(1) : raw;
  const slash = text.indexOf('/');
  const namespace = slash > 0 ? text.slice(0, slash) : null;
  const name = slash > 0 ? text.slice(slash + 1) : text;
  return name ? ['keyword', namespace, name] : null;
}

// Resolve only unambiguous JSON shapes. Mixed unions and opaque children
// keep the ordinary editor representation or the explicit tagged format.
function structuredJsonType(type) {
  let shape = dereferenceType(type);
  for (let depth = 0; depth < 10 && Array.isArray(shape); depth++) {
    if (shape[0] === 'refine') shape = dereferenceType(shape[1]);
    else if (shape[0] === 'union') {
      const arms = shape.slice(1).filter(t => t !== 'null');
      if (arms.length !== 1) return undefined;
      shape = dereferenceType(arms[0]);
    } else break;
  }
  // The sequence primitive carries a list without an element constraint.
  return shape === 'sequence' ? ['list', 'any'] : shape;
}

function structuredSetShape(type) {
  const shape = structuredJsonType(type);
  return Array.isArray(shape) && shape[0] === 'set';
}

function structuredCollectionHint(type, tagged, setShape) {
  if (tagged) return setShape ? '["set", []]' : '["vector", []]';
  const shape = structuredJsonType(type);
  if (!Array.isArray(shape)) return '[]';
  switch (structuredJsonType(shape[1])) {
    case 'keyword': return '[":id", ":name"]';
    case 'text': return '["example"]';
    case 'uuid': return '["xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"]';
    case 'int': return '[1, 2]';
    case 'numeric':
    case 'float': return '[1.5, 2.5]';
    case 'bool': return '[true, false]';
    default: return '[]';
  }
}

function structuredJsonChild(shape, key) {
  if (Array.isArray(shape)) {
    if (shape[0] === 'list' || shape[0] === 'set') return shape[1];
    if (shape[0] === 'map') return shape[2];
  }
  if (!Array.isArray(shape) && shape && typeof shape === 'object' && Object.hasOwn(shape, key)) return shape[key];
}

function structuredJsonKeyTag(shape) {
  if (Array.isArray(shape) && shape[0] === 'map') {
    const key = structuredJsonType(shape[1]);
    if (key === 'text') return 'string';
    if (key === 'uuid') return 'uuid';
  }
  return 'keyword';
}

// JSON preserves finite fractions as doubles. Integral doubles, signed
// zero and float32 need their original tag to survive a second edit.
function structuredJsonFraction(value, shape) {
  return (shape === 'float' || shape === 'numeric') && Number.isFinite(value) && !Number.isInteger(value);
}

// Plain API objects turn into keyword maps. Encode the entire literal when
// the declared shape needs string keys or UUIDs, including inside lists.
function structuredJsonCommand(value, type) {
  let tagged = false;
  let unsupported = false;
  function encode(item, expected, depth) {
    if (depth > 64) throw new Error('Value is nested too deeply.');
    const shape = structuredJsonType(expected);
    if (item === null) return ['nil'];
    if (Array.isArray(shape) && shape[0] === 'list' && !Array.isArray(item)) {
      throw new Error('Enter a JSON array for the list.');
    }
    const set = Array.isArray(shape) && shape[0] === 'set';
    if (set && !Array.isArray(item)) throw new Error('Enter a JSON array for the set.');
    if (Array.isArray(shape) && shape[0] === 'map' && (typeof item !== 'object' || Array.isArray(item))) {
      throw new Error('Enter a JSON object for the map.');
    }
    if (shape === 'int' && !Number.isSafeInteger(item)) throw new Error('Enter a safe integer.');
    if ((shape === 'numeric' || shape === 'float') && !Number.isFinite(item)) throw new Error('Enter a number.');
    if (shape === 'bool' && typeof item !== 'boolean') throw new Error('Enter true or false.');
    if (shape === 'text' && typeof item !== 'string') throw new Error('Enter a string.');
    if (shape === 'keyword') {
      const keyword = typeof item === 'string' && structuredKeyword(item);
      if (!keyword) throw new Error('Enter a keyword.');
      tagged = true;
      return keyword;
    }
    if (shape === 'uuid') {
      const id = typeof item === 'string' && readStructuredValue({value: item}, 'uuid').value;
      if (!id) throw new Error('Enter a UUID.');
      tagged = true;
      return id;
    }
    if (typeof item === 'boolean') return ['bool', item];
    if (typeof item === 'string') return ['string', item];
    if (typeof item === 'number') {
      if (structuredJsonFraction(item, shape)) return ['float', String(item)];
      if (!Number.isSafeInteger(item)) unsupported = true;
      return ['int', item];
    }
    if (Array.isArray(item)) {
      const memberType = structuredJsonChild(shape);
      const seen = set ? new Set() : null;
      if (set) tagged = true;
      return [set ? 'set' : 'vector', item.map((child, index) => {
        try {
          const member = encode(child, memberType, depth + 1);
          if (seen) {
            const key = JSON.stringify(member);
            if (seen.has(key)) throw new Error('Duplicate set member.');
            seen.add(key);
          }
          return member;
        } catch (error) {
          throw new Error('Item ' + (index + 1) + '. ' + error.message);
        }
      })];
    }
    const keyTag = structuredJsonKeyTag(shape);
    const ids = new Set();
    return ['map', Object.entries(item).map(([name, child], index) => {
      try {
        let key;
        if (keyTag === 'uuid') {
          key = encode(name, 'uuid', depth + 1);
          if (ids.has(key[1])) throw new Error('Duplicate UUID key.');
          ids.add(key[1]);
        } else if (keyTag === 'string') {
          tagged = true;
          key = ['string', name];
        } else {
          if (!name || name.includes('/')) unsupported = true;
          key = ['keyword', null, name];
        }
        return [key, encode(child, structuredJsonChild(shape, name), depth + 1)];
      } catch (error) {
        // Only echo declared field names. Dynamic dictionary keys may contain user data.
        const declared = shape && typeof shape === 'object' && !Array.isArray(shape) && Object.hasOwn(shape, name);
        const location = declared ? 'Field ' + JSON.stringify(name) : 'Entry ' + (index + 1);
        throw new Error(location + '. ' + error.message);
      }
    })];
  }
  const wire = encode(value, type, 0);
  if (tagged && unsupported) throw new Error('Use Tagged JSON to preserve all value types.');
  return tagged ? {value: wire, 'value-format': 'tagged'} : {value};
}

// The command reader turns JSON object keys into keywords. Only offer a
// plain draft when the whole value survives that round trip.
function structuredJsonDraft(node, type) {
  if (!Array.isArray(node)) return undefined;
  const [kind, data] = node;
  if (kind === 'nil' && node.length === 1) return null;
  const shape = structuredJsonType(type);
  if (shape === 'keyword') {
    if (kind !== 'keyword' || node.length !== 3 || typeof node[2] !== 'string'
        || !(data === null || typeof data === 'string')) return undefined;
    const spelling = ':' + (data === null ? '' : data + '/') + node[2];
    const parsed = structuredKeyword(spelling);
    return parsed && parsed[1] === data && parsed[2] === node[2] ? spelling : undefined;
  }
  if (node.length !== 2) return undefined;
  if (shape === 'uuid') return kind === 'uuid' && typeof data === 'string' ? data : undefined;
  if ((kind === 'string' && typeof data === 'string') || (kind === 'bool' && typeof data === 'boolean')
      || (kind === 'int' && Number.isSafeInteger(data))) return data;
  if (kind === 'float' && typeof data === 'string') {
    const value = Number(data);
    return structuredJsonFraction(value, shape) ? value : undefined;
  }
  if (!Array.isArray(data)) return undefined;
  const setShape = Array.isArray(shape) && shape[0] === 'set';
  if ((kind === 'set') !== setShape) return undefined;
  if (kind === 'vector' || kind === 'set') {
    const values = data.map(item => structuredJsonDraft(item, structuredJsonChild(shape)));
    return values.includes(undefined) ? undefined : values;
  }
  if (kind !== 'map') return undefined;
  const result = Object.create(null);
  const keyTag = structuredJsonKeyTag(shape);
  for (const pair of data) {
    if (!Array.isArray(pair) || pair.length !== 2) return undefined;
    const [key, child] = pair;
    if (!Array.isArray(key) || key[0] !== keyTag) return undefined;
    if (keyTag === 'keyword' ? key.length !== 3 || key[1] !== null : key.length !== 2) return undefined;
    const name = key.at(-1);
    if (typeof name !== 'string' || (keyTag === 'keyword' && (!name || name.includes('/'))) || Object.hasOwn(result, name)) return undefined;
    const value = structuredJsonDraft(child, structuredJsonChild(shape, name));
    if (value === undefined) return undefined;
    result[name] = value;
  }
  return result;
}

// Structured input actions share the inline edit popover.
function openInputPolicyPopover(anchorEl, {fnId, isCurrent}, {path, type, 'candidate-type': candidateType}) {
  const view = window.gdStructuredInputFor(fnId);
  const policy = view?.policies?.find(row => JSON.stringify(row.path) === JSON.stringify(path))?.policy || {};
  const boxes = {};
  let picker;
  openInlineEditPopover({
    anchorEl, ariaLabel: 'Constraints for ' + path.join('.'),
    makeControl(host) {
      for (const [key, caption] of [['required', 'Require this input'], ['terminal', 'Seal against descendants']]) {
        const label = document.createElement('label');
        const box = document.createElement('input');
        box.type = 'checkbox';
        box.checked = policy[key] === true;
        label.append(box, document.createTextNode(caption));
        host.insertBefore(label, host.firstChild);
        boxes[key] = box;
      }
      picker = document.createElement('select');
      picker.setAttribute('aria-label', 'Input type constraint');
      picker.appendChild(new Option('Keep current type', ''));
      if (policy['type-override-fn-id']) picker.appendChild(new Option('Use declared type', ':reset'));
      host.insertBefore(picker, host.firstChild);
      if (type != null) loadCompatibleTypeOptions(picker, candidateType ?? type, {includePrimitives: true});
      return picker;
    },
    async doSave(control, dialog) {
      const current = () => isCurrent() && dialog.isConnected;
      if (!current()) return {ok: false, error: 'Refresh the selected function.'};
      const patch = {};
      for (const [key, box] of Object.entries(boxes)) {
        if (box.checked !== !!policy[key]) patch[key] = box.checked;
      }
      if (control.value === ':reset') patch['type-override-fn-id'] = '';
      else if (control.value) {
        const id = await resolveTypeFnIdByName(control.value);
        if (!id) return {ok: false, error: 'Select an unambiguous type.'};
        patch['type-override-fn-id'] = id;
      }
      if (!Object.keys(patch).length) return true;
      return writeInputPolicy({'fn-id': fnId, policy}, patch, path, true, current);
    },
    async onSaved() {
      const inspector = anchorEl.closest('[data-inspector-inputs]');
      await loadGraphData({keepExpandedTypePath: fnId + (inspector ? '/inspector-input' : '/structured-input')});
    },
  });
}

// Keep the checked structured value and version as the source of truth.
// A late form may enhance an untouched editor, never replace a user's draft.
async function installStructuredTextWidget(control, target, bindingId, modeButtons) {
  const initial = structuredTextValue(control);
  const payload = await fetchValueForm({'fn-id': target.fnId, 'binding-id': bindingId});
  if (!payload?.form || payload.ok === false || !control.isConnected || control.readOnly
      || !target.isCurrent() || structuredTextValue(control) !== initial) return;
  const root = renderHiccup(payload.form);
  if (!root?.querySelectorAll) return;
  const fields = root.querySelectorAll('[data-form-field]');
  const field = fields[0];
  const widget = field?.closest('[data-form-widget]');
  if (fields.length !== 1 || !widget || field.getAttribute('data-field-kind') !== 'text'
      || !window.GraphdenFormWidgets?.[widget.dataset.formWidget]?.mount) return;
  window.GraphdenFormWidgets[widget.dataset.formWidget].mount(widget, initial);
  if (field.value !== initial) return;
  const focused = document.activeElement === control;
  const mirrorValidity = () => {
    const invalid = control.getAttribute('aria-invalid');
    if (invalid) field.setAttribute('aria-invalid', invalid);
    else field.removeAttribute('aria-invalid');
  };
  const description = control.getAttribute('aria-describedby');
  if (description) {
    const previous = field.getAttribute('aria-describedby');
    field.setAttribute('aria-describedby', previous ? previous + ' ' + description : description);
  }
  mirrorValidity();
  const sync = () => {
    control.value = field.value;
    control.dispatchEvent(new Event('input', {bubbles: true}));
  };
  control.addEventListener('input', mirrorValidity);
  root.addEventListener('input', sync);
  root.addEventListener('change', sync);
  modeButtons.push(...root.querySelectorAll('input, select, button, textarea'));
  control.after(root);
  control.hidden = true;
  if (focused) field.focus();
}

let structuredRefinementId = 0;
function structuredRefinementStatus(host, control, expectedType, kind) {
  const status = document.createElement('span');
  status.className = 'arg-value-edit-status';
  status.setAttribute('role', 'status');
  status.id = 'structured-refinement-' + (++structuredRefinementId);
  control.setAttribute('aria-describedby', status.id);
  const validate = () => {
    const {value, error} = readStructuredValue(control, kind);
    const result = error ? {ok: false, message: error} : validateLiteralAgainstType(value, expectedType);
    if (result.ok) control.removeAttribute('aria-invalid');
    else control.setAttribute('aria-invalid', 'true');
    status.classList.toggle('ok', result.ok);
    status.classList.toggle('err', !result.ok);
    status.textContent = result.ok ? '✓ Valid' : result.message || 'Invalid value';
    return result.ok ? null : status.textContent;
  };
  host.appendChild(status);
  control.addEventListener('input', validate);
  validate();
  return validate;
}

function openStructuredInputPopover(anchorEl, target, action, field, draft = {}) {
  const {fnId, isCurrent} = target;
  const {path, type, bindingId, versionId, scalarModes} = field;
  const {ref = field.editRef, scalarDraft} = draft;
  const label = path.join('.');
  const rename = action === 'rename';
  const verb = {bind: 'Bind', edit: 'Edit', remove: 'Remove', rename: 'Rename'}[action];
  const expectedType = rename ? null : dereferenceType(type);
  const nullableKind = nullableStructuredKind(expectedType);
  const nonNullTypes = (Array.isArray(expectedType) && expectedType[0] === 'union'
    ? expectedType.slice(1) : [expectedType]).filter(member => member !== 'null');
  const uuid = nonNullTypes.length > 0 && nonNullTypes.every(member => member === 'uuid');
  const nullableUuid = uuid && Array.isArray(expectedType) && expectedType.includes('null');
  const taggedOnly = nonNullTypes.length > 0 && nonNullTypes.every(member =>
    member === 'uuid' || (Array.isArray(member) && member[0] === 'set'));
  const encoded = field.editValueFormat === 'tagged';
  const shape = rename ? null : structuredJsonType(expectedType);
  const setShape = Array.isArray(shape) && shape[0] === 'set';
  const listShape = Array.isArray(shape) && shape[0] === 'list';
  const simple = encoded && ['map', 'vector', 'set'].includes(field.editValue?.[0])
    ? structuredJsonDraft(field.editValue, expectedType) : undefined;
  const tagged = encoded && simple === undefined;
  const kind = rename ? 'text' : uuid ? 'uuid' : nullableKind || structuredRunValueKind(type);
  const valueKind = kind === 'json' ? 'any' : kind;
  const compound = !rename && !scalarModes?.length
    && valueKind === 'any' && (encoded || taggedOnly || listShape || setShape || expectedType === 'any' || (expectedType && typeof expectedType === 'object'));
  const storedNull = Object.hasOwn(field, 'editValue') && field.editValue === null;
  const initialText = storedNull && nullableKind ? '' : uuid ? field.editValue?.[1] : valueKind === 'text' ? field.editValue
    : JSON.stringify(simple ?? field.editValue, null, compound ? 2 : 0);
  const {text = initialText ?? '',
    nullValue = storedNull, format = tagged || (taggedOnly && !setShape && !storedNull) ? 'tagged' : ''} = draft;
  const modeButtons = [];
  let formatControl;
  let listTools;
  let nullOption;
  let scalar;
  let validate;
  const reopen = (nextDraft) => {
    if (anchorEl.isConnected && isCurrent()) {
      openStructuredInputPopover(anchorEl, target, action, field, nextDraft);
    }
  };
  openInlineEditPopover({
    anchorEl,
    ariaLabel: verb + ' ' + label,
    saveLabel: action === 'edit' ? 'Save' : verb,
    saveDanger: action === 'remove',
    makeControl(host) {
      if (action === 'remove') {
        const prompt = document.createElement('p');
        prompt.textContent = 'Remove the binding for ' + label + '?';
        host.appendChild(prompt);
        return null;
      }
      const multiline = !rename && !ref && (compound || valueKind === 'text' || scalarModes?.includes('text'));
      const typed = !ref && !scalarModes?.length && ['int', 'number', 'bool', 'uuid'].includes(valueKind);
      const control = document.createElement(typed && valueKind === 'bool' ? 'select' : multiline ? 'textarea' : 'input');
      if (multiline) {
        control.rows = compound ? 6 : 2;
        control.addEventListener('keydown', event => {
          if (event.key === 'Enter' && event.shiftKey) event.stopImmediatePropagation();
        });
      } else if (typed) {
        configureStructuredValue(control, valueKind);
        if (valueKind === 'bool') modeButtons.push(control);
      } else {
        control.type = 'text';
      }
      control.className = 'arg-value-edit-input';
      if (rename) {
        control.setAttribute('aria-label', 'New name for ' + label);
        control.value = path.at(-1);
        host.appendChild(control);
        return control;
      }
      control.setAttribute('aria-label', (ref ? 'Function for ' : action === 'edit' ? 'New value for ' : 'Value for ') + label);
      if (ref) control.value = ref.name || ref.id;
      else fillStructuredText(control, text);
      control.readOnly = !!ref;
      host.appendChild(control);
      if (scalarModes?.length && !ref) {
        scalar = structuredScalarControl(host, control, scalarModes, label);
        if (scalarDraft) scalar.restoreDraft(scalarDraft);
        else if (Object.hasOwn(field, 'editValue')) scalar.fill(true, field.editValue)?.();
        modeButtons.push(scalar.selector);
      } else if ((nullableKind || nullableUuid) && !ref) {
        nullOption = structuredNullOption(host, control, nullValue);
        modeButtons.push(nullOption);
      } else if (compound && !ref) {
        formatControl = structuredValueFormat(host, control, path, setShape, listShape, '');
        formatControl.value = format;
        modeButtons.push(formatControl);
        if (setShape || listShape) {
          const updatePlaceholder = () => {
            control.placeholder = structuredCollectionHint(expectedType, formatControl.value === 'tagged', setShape);
          };
          formatControl.addEventListener('change', updatePlaceholder);
          updatePlaceholder();
          if (listShape) {
            listTools = structuredListControls(host, control, formatControl, shape[1], label);
            modeButtons.push(listTools.box);
          }
        }
      }
      if (!ref && !compound && !nullOption && !scalar && expectedType?.[0] === 'refine'
          && typeof validateLiteralAgainstType === 'function') {
        validate = structuredRefinementStatus(host, control, expectedType, valueKind);
        if (bindingId && valueKind === 'text' && typeof fetchValueForm === 'function') {
          void installStructuredTextWidget(control, target, bindingId, modeButtons)
            .catch(() => { /* Keep the editable literal when a custom form cannot mount. */ });
        }
      }
      if (typeof openFnPicker === 'function') {
        const addButton = (caption, select) => {
          const button = structuredSecondaryButton(caption, select);
          if (listTools) {
            const sync = () => { button.disabled = !!listTools.item.value; };
            listTools.item.addEventListener('input', sync);
          }
          modeButtons.push(button);
          host.appendChild(button);
        };
        addButton(ref ? 'Change function' : 'Choose function', () => {
          if (!isCurrent()) return;
          const literal = ref ? text : structuredTextValue(control);
          const previousNull = nullOption?.checked ?? nullValue;
          const previousScalar = scalar?.draft() ?? scalarDraft;
          const previousFormat = formatControl?.value ?? format;
          closeInlineEdit();
          // Display the readable contract. Send tagged variables for matching
          // so a type parameter and a named type can share the same spelling.
          openFnPicker({
            anchorEl,
            excludeIds: [fnId],
            expectedType,
            candidateType: field.candidateType,
            displayType: field.displayType,
            waitForCompatibility: false, // Preview checks the chosen ref in the edited scope.
            onPick(fn, candidate) {
              const picked = fn?.id ? {id: fn.id, name: candidate?.qualified || fn.name} : ref;
              reopen({text: literal, ref: picked, nullValue: previousNull, scalarDraft: previousScalar, format: previousFormat});
            },
            onCancel() { reopen({text: literal, ref, nullValue: previousNull, scalarDraft: previousScalar, format: previousFormat}); },
          });
        });
        if (ref) addButton('Use a value', () => reopen({text, ref: null, nullValue, scalarDraft, format}));
      }
      return control;
    },
    async doSave(control, dialog) {
      const targetError = {ok: false, error: 'Refresh the selected function to change this input.'};
      if (!isCurrent()) return targetError;
      const previewEndpoint = API.api_structured_input_preview;
      const applyEndpoint = API.api_structured_input_apply;
      if (!previewEndpoint || !applyEndpoint) return {ok: false, error: 'Structured input editing is unavailable.'};
      if (listTools?.item.value && !listTools.box.hidden) {
        listTools.item.focus();
        return {ok: false, error: 'Add the pending item or clear it before saving.'};
      }
      const invalid = validate?.();
      if (invalid) return {ok: false, error: invalid};
      const command = {action, 'fn-id': fnId};
      if (action === 'bind' || rename) command.path = path;
      else if (bindingId && versionId) command['binding-id'] = bindingId;
      else return targetError;
      if (rename) {
        const name = control.value.trim();
        if (!name) return {ok: false, error: 'Enter an input name.'};
        command['new-name'] = name;
      } else if (action !== 'remove' && ref) {
        command['ref-fn-id'] = ref.id;
      } else if (scalar) {
        const {value, error} = scalar.read();
        if (error) return {ok: false, error};
        command.value = value;
      } else if (nullOption?.checked) {
        command.value = null;
      } else if (control) {
        if (valueKind !== 'text' && !control.value.trim()) return {ok: false, error: 'Enter a value.'};
        const {value, error} = readStructuredValue(control, compound ? 'json' : valueKind);
        if (error) return {ok: false, error};
        if (compound && formatControl?.value !== 'tagged') {
          try {
            Object.assign(command, structuredJsonCommand(value, expectedType));
          } catch (error) {
            return {ok: false, error: error.message};
          }
        } else {
          command.value = value;
          if (uuid || formatControl?.value === 'tagged') command['value-format'] = 'tagged';
        }
      }
      if (control) control.readOnly = true;
      for (const button of modeButtons) button.disabled = true;
      try {
        const result = await submitStructuredCommand(command, versionId, () => isCurrent() && dialog.isConnected);
        recordStructuredUndo(command, result, field, label);
        return result;
      } finally {
        for (const button of modeButtons) button.disabled = false;
        if (nullOption) setStructuredNull(control, nullOption.checked);
        else if (control) control.readOnly = !!ref;
      }
    },
    async onSaved() {
      const restore = document.activeElement === anchorEl;
      const inspector = anchorEl.closest('[data-inspector-inputs]')?.dataset.inspectorInputs === fnId;
      const actionKey = anchorEl.dataset.inputAction;
      const path = fnId + (inspector ? '/inspector-input' : '/structured-input');
      await loadGraphData({keepExpandedTypePath: path});
      // Another refresh can still own the inspector and keep its controls inert.
      // Let the new buttons process graph readiness before restoring focus.
      if (restore && document.activeElement === document.body) await window.gdWaitForGraphReady?.();
      if (restore && document.activeElement === document.body) {
        if (inspector) {
          const group = document.querySelector('[data-inspector-inputs="' + CSS.escape(fnId) + '"]');
          // A rename or removal can retire the original action.
          const next = Array.from(group?.querySelectorAll('button[data-input-action]') || [])
            .find(button => button.dataset.inputAction === actionKey);
          if (!returnFocusTo(next)) returnFocusTo(group);
        } else {
          returnFocusTo(document.querySelector('[data-inline-anchor="' + escAttr(path) + '"]'));
        }
      }
      window.gdAnnounce?.({
        bind: 'Input bound',
        edit: 'Input binding updated',
        remove: 'Input binding removed',
        rename: 'Input renamed',
      }[action]);
    },
  });
}

function structuredScalarControl(host, input, modes, caption, allowMissing = false) {
  const selector = document.createElement('select');
  selector.className = 'arg-value-edit-input';
  selector.setAttribute('aria-label', 'Value type for ' + caption);
  const choices = {text: 'Text', keyword: 'Keyword', null: 'Null'};
  for (const mode of allowMissing ? ['', ...modes] : modes) {
    const option = document.createElement('option');
    option.value = mode;
    option.textContent = choices[mode] || 'Omit';
    selector.appendChild(option);
  }
  host.insertBefore(selector, input.parentElement === host ? input : input.parentElement);
  const sync = () => {
    input.hidden = selector.value === '' || selector.value === 'null';
    input.removeAttribute('aria-invalid');
    selector.removeAttribute('aria-invalid');
  };
  selector.addEventListener('change', sync);
  sync();

  // :a/b can mean a namespaced keyword or a literal name containing a slash.
  // Keep the wire components while the displayed spelling stays unchanged.
  let savedKeyword;
  const encodeKeyword = raw => {
    if (savedKeyword?.text === raw) return savedKeyword.value;
    return structuredKeyword(raw);
  };
  return {
    selector,
    supplied: () => selector.value !== '',
    draft: () => ({mode: selector.value, text: structuredTextValue(input), savedKeyword}),
    restoreDraft({mode, text, savedKeyword: original}) {
      savedKeyword = original;
      selector.value = mode;
      fillStructuredText(input, text);
      sync();
    },
    fill(present, value) {
      const keyword = Array.isArray(value) && value.length === 3 && value[0] === 'keyword'
        && (value[1] === null || typeof value[1] === 'string') && typeof value[2] === 'string';
      const mode = !present ? '' : keyword ? 'keyword' : value === null ? 'null' : 'text';
      if (present && (!modes.includes(mode) || (mode === 'text' && typeof value !== 'string'))) return null;
      return () => {
        selector.value = mode || (allowMissing ? '' : modes[0]);
        const text = keyword ? ':' + (value[1] === null ? '' : value[1] + '/') + value[2]
          : mode === 'text' ? value : '';
        savedKeyword = keyword ? {text, value} : undefined;
        fillStructuredText(input, text);
        sync();
      };
    },
    read() {
      switch (selector.value) {
        case 'text': return {value: structuredTextValue(input)};
        case 'null': return {value: null};
        case 'keyword': {
          const value = encodeKeyword(structuredTextValue(input));
          return value ? {value} : {error: 'Enter a keyword.'};
        }
        default: return {};
      }
    },
  };
}

function structuredSecondaryButton(caption, select) {
  const button = document.createElement('button');
  button.type = 'button';
  button.className = 'arg-value-edit-btn arg-value-edit-btn-secondary';
  button.textContent = caption;
  button.addEventListener('click', select);
  return button;
}

// Edit one list draft locally. The normal preview and version check still
// apply to the entire binding, so concurrent edits cannot be overwritten.
function structuredListControls(host, control, format, element, label) {
  const box = document.createElement('fieldset');
  box.className = 'structured-list-tools';
  const legend = document.createElement('legend');
  legend.textContent = 'List items';
  const item = document.createElement('input');
  const text = structuredRunValueKind(element) === 'text';
  item.className = 'arg-value-edit-input';
  item.setAttribute('aria-label', 'New item for ' + label);
  item.placeholder = text ? 'Text' : 'JSON item, e.g. "text" or 42';
  const position = document.createElement('input');
  position.type = 'number';
  position.min = '1';
  position.className = 'arg-value-edit-input';
  position.setAttribute('aria-label', 'Item number (starting at 1)');
  position.placeholder = 'Item number';
  const feedback = document.createElement('span');
  feedback.setAttribute('role', 'status');
  const read = () => {
    if (!control.value.trim()) return {value: []};
    const result = readStructuredValue(control, 'json');
    return result.error || Array.isArray(result.value) ? result : {error: 'Enter a JSON array first.'};
  };
  function change(op) {
    if (box.disabled || box.hidden || control.readOnly) return;
    const {value, error} = read();
    if (error) { feedback.textContent = error; return; }
    const index = op === 'add' ? value.length : Number(position.value) - 1;
    if (op !== 'add' && (!Number.isInteger(index) || index < 0 || index >= value.length)) {
      feedback.textContent = value.length ? 'Choose item 1 to ' + value.length + '.' : 'The list is empty.';
      position.focus();
      return;
    }
    const adding = op === 'add' || op === 'insert';
    if (adding) {
      const next = readStructuredValue(item, text ? 'text' : 'json');
      if (next.error) { feedback.textContent = next.error; item.focus(); return; }
      value.splice(index, 0, next.value);
      item.value = '';
      item.dispatchEvent(new Event('input', {bubbles: true}));
    } else if (op === 'remove') {
      value.splice(index, 1);
      position.value = '';
    } else {
      const to = index + (op === 'up' ? -1 : 1);
      if (to < 0 || to >= value.length) {
        feedback.textContent = 'Already at the ' + (to < 0 ? 'start.' : 'end.');
        return;
      }
      [value[index], value[to]] = [value[to], value[index]];
      position.value = String(to + 1);
    }
    fillStructuredText(control, JSON.stringify(value, null, 2));
    control.dispatchEvent(new Event('input', {bubbles: true}));
    feedback.textContent = value.length + (value.length === 1 ? ' item' : ' items') + ' in the draft.';
    if (adding) item.focus();
    else if (op === 'remove') position.focus();
  }
  function button(caption, op) {
    box.appendChild(structuredSecondaryButton(caption, () => change(op)));
  }
  item.addEventListener('keydown', e => {
    if (e.key === 'Enter' && !e.isComposing) { e.preventDefault(); change('add'); }
  });
  box.appendChild(legend);
  box.appendChild(item);
  button('Add item', 'add');
  box.appendChild(position);
  button('Insert before', 'insert');
  button('Move up', 'up');
  button('Move down', 'down');
  button('Remove item', 'remove');
  box.appendChild(feedback);
  host.appendChild(box);
  const refresh = () => { box.hidden = format.value === 'tagged'; feedback.textContent = ''; };
  item.addEventListener('input', () => { format.disabled = !!item.value; });
  format.addEventListener('change', refresh);
  control.addEventListener('input', refresh);
  refresh();
  return {box, item};
}
