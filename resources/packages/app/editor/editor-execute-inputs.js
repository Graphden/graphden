// The v2 Run form follows the authorized residual input tree. Argument
// names are data, including inside records. Slot forms belong to v1.
function structuredRunValueKind(type) {
  let expanded = dereferenceType(type);
  while (Array.isArray(expanded) && expanded[0] === 'refine') {
    expanded = dereferenceType(expanded[1]);
  }
  if (expanded === 'text') return 'text';
  if (expanded === 'bool') return 'bool';
  if (expanded === 'int') return 'int';
  if (expanded === 'numeric' || expanded === 'float') return 'number';
  return 'json';
}

function configureStructuredValue(control, kind) {
  if (kind === 'uuid') {
    control.type = 'text';
    control.placeholder = 'xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx';
  } else if (kind === 'int' || kind === 'number') {
    control.type = 'number';
    control.step = kind === 'int' ? '1' : 'any';
  } else if (kind === 'bool') {
    for (const [value, text] of [['', 'Choose a value'], ['true', 'True'], ['false', 'False']]) {
      const option = document.createElement('option');
      option.value = value;
      option.textContent = text;
      control.appendChild(option);
    }
  }
}

// Textareas normalize CRLF and CR to LF. Keep the exact saved value for
// Repeat and unchanged edits, including a trip through the function picker.
const structuredTextDrafts = new WeakMap();

function fillStructuredText(control, text) {
  control.value = text;
  if (control.value !== text) structuredTextDrafts.set(control, {text, displayed: control.value});
  else structuredTextDrafts.delete(control);
}

function structuredTextValue(control) {
  const draft = structuredTextDrafts.get(control);
  return draft && draft.displayed === control.value ? draft.text : control.value;
}

// Number() can round a fraction to an integer, including underflow to zero.
// Check the decimal places in the draft before accepting the converted value.
function exactStructuredInteger(raw, value) {
  if (!Number.isSafeInteger(value)) return false;
  const match = /^[+-]?(\d*)(?:\.(\d*))?(?:e([+-]?\d+))?$/i.exec(raw.trim());
  if (!match) return false;
  const [, whole, fraction = '', exponent = '0'] = match;
  const digits = whole + fraction;
  if (!digits) return false;
  const places = fraction.length - Number(exponent);
  return places <= 0 || !/[1-9]/.test(digits.slice(-places));
}

// Bind, Edit and Run must agree before the value is serialized for Preview.
// In particular JSON.stringify would silently turn an infinite number into null.
function readStructuredValue(control, kind) {
  if (control.validity?.badInput) return {error: 'Enter a number.'};
  if (kind === 'bool') {
    if (!['true', 'false'].includes(control.value)) return {error: 'Choose a value.'};
    return {value: control.value === 'true'};
  }
  if (kind === 'uuid') {
    const id = control.value.trim();
    return /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id)
      ? {value: ['uuid', id.toLowerCase()]} : {error: 'Enter a UUID.'};
  }
  if (kind === 'text') return {value: structuredTextValue(control)};
  if (kind === 'json' && !control.value.trim()) return {error: 'Enter a JSON value.'};
  const result = readFieldValue(control, kind === 'int' ? 'number' : kind);
  if (result.error) return result;
  if (kind === 'int' && !exactStructuredInteger(control.value, result.value)) return {error: 'Enter an integer within the supported range.'};
  if (kind === 'number' && !Number.isFinite(result.value)) return {error: 'Enter a finite number.'};
  if ((kind === 'json' || kind === 'any') && typeof result.value !== 'string') {
    // JSON.parse has already validated syntax, but it keeps only the last
    // occurrence of a key and can round a fraction to an integer, even zero.
    const keys = [];
    const tokens = /[{}]|"(?:[^"\\]|\\.)*"(\s*:)?|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g;
    for (const [raw, colon] of control.value.matchAll(tokens)) {
      if (raw === '{') {
        keys.push(new Set());
        continue;
      }
      if (raw === '}') {
        keys.pop();
        continue;
      }
      if (raw.startsWith('"')) {
        if (colon) {
          const key = JSON.parse(raw.slice(0, -colon.length));
          const current = keys.at(-1);
          if (current.has(key)) return {error: 'Duplicate JSON property. Use each name only once per object.'};
          current.add(key);
        }
        continue;
      }
      const number = Number(raw);
      if (!Number.isFinite(number)) return {error: 'Enter a finite number.'};
      if (Number.isInteger(number) && !exactStructuredInteger(raw, number)) {
        return {error: 'Enter an integer within the supported range or a representable fraction.'};
      }
    }
  }
  return result;
}

function structuredValueFormat(host, anchor, path, setShape, listShape, plain) {
  const format = document.createElement('select');
  format.className = 'arg-value-edit-input';
  format.setAttribute('aria-label', 'Value format for ' + path.join('.'));
  const description = setShape ? 'Set (JSON array)' : listShape ? 'List (JSON array)' : 'JSON';
  for (const [value, caption] of [[plain, description], ['tagged', 'Tagged JSON']]) {
    const option = document.createElement('option');
    option.value = value;
    option.textContent = caption;
    format.appendChild(option);
  }
  format.value = plain;
  host.insertBefore(format, anchor);
  return format;
}

// Only replace JSON when a single non-null alternative has a typed control.
function nullableStructuredKind(type) {
  if (!Array.isArray(type) || type.length !== 3 || type[0] !== 'union') return null;
  const members = type.slice(1).map(dereferenceType);
  if (!members.includes('null')) return null;
  const kind = structuredRunValueKind(members.find(member => member !== 'null'));
  return kind === 'json' ? null : kind;
}

function setStructuredNull(control, checked) {
  if (control.tagName === 'SELECT') control.disabled = checked;
  else control.readOnly = checked;
}

function structuredNullOption(host, control, checked, path) {
  const toggle = document.createElement('label');
  toggle.className = 'execute-option-label';
  const option = document.createElement('input');
  option.type = 'checkbox';
  option.checked = checked;
  if (path) option.setAttribute('aria-label', 'Use null for ' + path.join('.'));
  setStructuredNull(control, checked);
  option.addEventListener('change', () => {
    setStructuredNull(control, option.checked);
    control.removeAttribute('aria-invalid');
  });
  toggle.appendChild(option);
  toggle.appendChild(document.createTextNode('Use null'));
  host.appendChild(toggle);
  return option;
}

function structuredSetShape(type) {
  const shape = structuredJsonType(type);
  return Array.isArray(shape) && shape[0] === 'set';
}

function structuredRunLeaf(field, host, path) {
  const modes = field['scalar-input-modes'];
  const type = dereferenceType(field.type);
  const nullableKind = modes?.length ? null : nullableStructuredKind(type);
  const tagged = field['tagged-input-kind'];
  const setShape = tagged === 'set' && structuredSetShape(type);
  const nullableUuid = tagged === 'uuid' && Array.isArray(type) && type[0] === 'union' && type.includes('null');
  const kind = modes?.length ? 'scalar' : tagged === 'uuid' ? 'uuid'
    : nullableKind || structuredRunValueKind(field.type);
  const text = kind === 'text' || modes?.includes('text');
  const control = document.createElement(kind === 'bool' ? 'select' : text || kind === 'json' ? 'textarea' : 'input');
  if (text) {
    control.rows = 2;
    control.setAttribute('data-run-text', '');
    control.placeholder = 'Shift+Enter for a new line';
  }
  const label = document.createElement('label');
  label.className = 'value-form-field';
  const name = document.createElement('span');
  name.className = 'value-form-label';
  name.textContent = field.name + (field.required === false ? ' (optional)' : '');
  control.className = 'arg-value-edit-input';
  if (field['required-now?']) control.setAttribute('aria-required', 'true');
  configureStructuredValue(control, kind);
  if (kind === 'json') {
    control.rows = 2;
    control.placeholder = tagged === 'set' ? '["set", []]' : 'JSON';
  }
  label.appendChild(name);
  label.appendChild(control);
  host.appendChild(label);

  if (kind === 'scalar') {
    const scalar = structuredScalarControl(host, control, modes, path.join('.'), true);
    return {
      supplied: scalar.supplied,
      fill: scalar.fill,
      read(required) {
        if (!scalar.supplied()) return required ? {error: path.join('.') + ': Choose a value.', control: scalar.selector} : {};
        const answer = scalar.read();
        return answer.error ? {error: path.join('.') + ': ' + answer.error, control} : answer;
      },
    };
  }

  const listShape = tagged === 'list';
  const format = field['tagged-map-input?'] || setShape || listShape
    ? structuredValueFormat(host, label, path, setShape, listShape, 'json') : null;
  const wireTag = listShape ? 'vector' : setShape ? 'set' : 'map';
  const encoded = value => Array.isArray(value) && (value[0] === wireTag || value[0] === 'nil');
  const placeholder = () => {
    if (setShape || listShape) control.placeholder = structuredCollectionHint(type, format.value === 'tagged', setShape);
  };
  if (setShape || listShape) {
    format.addEventListener('change', placeholder);
    placeholder();
  }

  // An explicit empty string is a value. An optional empty text entry
  // needs a way to opt back out without submitting that empty value.
  let edited = false;
  let include;
  let optionalInput;
  if (kind === 'text' && !field['required-now?']) {
    include = document.createElement('input');
    include.type = 'checkbox';
    const toggle = document.createElement('label');
    toggle.className = 'execute-option-label';
    toggle.appendChild(include);
    toggle.appendChild(document.createTextNode('Supply ' + field.name));
    host.insertBefore(toggle, label);
    optionalInput = document.createElement('div');
    host.insertBefore(optionalInput, label);
    optionalInput.appendChild(label);
    optionalInput.hidden = true;
    include.addEventListener('change', () => {
      optionalInput.hidden = !include.checked;
      include.removeAttribute('aria-invalid');
    });
  }
  const nullOption = nullableKind || nullableUuid ? structuredNullOption(optionalInput || host, control, false, path) : null;
  control.addEventListener('input', () => {
    edited = true;
    control.removeAttribute('aria-invalid');
  });
  const supplied = () => include ? include.checked
    : nullOption?.checked || control.value !== '' || control.validity?.badInput || (kind === 'text' && edited);
  const fail = (message, target = control) => ({error: path.join('.') + ': ' + message, control: target});
  return {
    supplied,
    fill(present, value) {
      let raw = '';
      const useNull = present && value === null && !!nullOption;
      // Even ["vector", []] can be a plain list. Only unwrap the explicit
      // Run envelope, which cannot itself be an ordinary list argument.
      const wrapped = listShape && present && value !== null && !Array.isArray(value);
      if (wrapped) {
        if (typeof value !== 'object' || Object.keys(value).length !== 1
            || !Array.isArray(value['tagged-list']) || value['tagged-list'][0] !== 'vector') return null;
        value = value['tagged-list'];
      }
      const taggedValue = format && (!listShape || wrapped) && encoded(value);
      const plain = taggedValue ? structuredJsonDraft(value, type) : undefined;
      if (present && !useNull) {
        if (kind === 'json') raw = JSON.stringify(plain === undefined ? value : plain);
        else if (kind === 'uuid') {
          if (!Array.isArray(value) || value.length !== 2 || value[0] !== 'uuid'
              || typeof value[1] !== 'string' || readStructuredValue({value: value[1]}, kind).error) return null;
          raw = value[1];
        } else {
          const matches = kind === 'text' ? typeof value === 'string'
            : kind === 'bool' ? typeof value === 'boolean'
            : kind === 'int' ? Number.isSafeInteger(value) : Number.isFinite(value);
          if (!matches) return null;
          raw = String(value);
        }
      }
      return () => {
        if (kind === 'text') fillStructuredText(control, raw);
        else control.value = raw;
        if (nullOption) {
          nullOption.checked = useNull;
          setStructuredNull(control, useNull);
        }
        if (format) {
          format.value = taggedValue && plain === undefined ? 'tagged' : 'json';
          placeholder();
        }
        control.removeAttribute('aria-invalid');
        edited = present;
        if (include) {
          include.checked = present;
          optionalInput.hidden = !present;
          include.removeAttribute('aria-invalid');
        }
      };
    },
    read(required) {
      control.removeAttribute('aria-invalid');
      include?.removeAttribute('aria-invalid');
      if (!supplied()) return required ? fail('Enter a value.', include) : {};
      if (nullOption?.checked) return {value: null};
      const {value, error} = readStructuredValue(control, kind);
      if (error) return fail(error);
      if (tagged === 'set' && format?.value !== 'json' && value !== null
          && !(Array.isArray(value) && value.length === 2 && value[0] === 'set' && Array.isArray(value[1]))) {
        return fail('Enter a tagged set or null.');
      }
      if (listShape) {
        if (value === null) return {value};
        if (!Array.isArray(value)) return fail('Enter a JSON array or null.');
        if (format.value === 'tagged') {
          if (value.length !== 2 || value[0] !== 'vector' || !Array.isArray(value[1])) return fail('Enter a tagged vector.');
          return {value: {'tagged-list': value}};
        }
        try {
          const command = structuredJsonCommand(value, type);
          return {value: command['value-format'] ? {'tagged-list': command.value} : value};
        } catch (problem) {
          return fail(problem.message);
        }
      }
      if (!setShape && format?.value === 'tagged' && !encoded(value)) return fail('Enter a tagged map or nil.');
      if (format?.value === 'json' && value !== null) {
        if (!setShape && (typeof value !== 'object' || Array.isArray(value))) return fail('Enter a JSON object or null.');
        try {
          return {value: structuredJsonCommand(value, type).value};
        } catch (problem) {
          return fail(problem.message);
        }
      }
      return {value};
    },
  };
}

function structuredRunReference(field, host, path, fnId) {
  const row = document.createElement('div');
  row.className = 'value-form-field';
  const name = document.createElement('span');
  name.className = 'value-form-label';
  name.textContent = field.name + (field.required === false ? ' (optional)' : '');
  const picker = document.createElement('button');
  const clear = document.createElement('button');
  for (const button of [picker, clear]) {
    button.type = 'button';
    button.className = 'arg-value-edit-btn arg-value-edit-btn-secondary';
  }
  const caption = path.join('.');
  clear.textContent = 'Clear';
  clear.setAttribute('aria-label', 'Clear function for ' + caption);
  let selected = null;
  const update = (id, label) => {
    selected = id;
    picker.textContent = id ? label : 'Choose function';
    picker.setAttribute('aria-label', (id ? 'Change function for ' : 'Choose function for ') + caption);
    picker.removeAttribute('aria-invalid');
    clear.hidden = !id;
  };
  picker.addEventListener('click', () => openFnPicker({
    anchorEl: picker,
    excludeIds: [fnId],
    onPick(fn, candidate) {
      if (!picker.isConnected || !fn?.id) return;
      update(fn.id, candidate?.qualified || fn.name || fn.id);
      picker.dispatchEvent(new Event('input', {bubbles: true}));
    },
  }));
  clear.addEventListener('click', () => {
    update(null);
    picker.dispatchEvent(new Event('input', {bubbles: true}));
    picker.focus();
  });
  update(null);
  row.append(name, picker, clear);
  host.appendChild(row);
  return {
    supplied: () => selected !== null,
    fill(present, value) {
      if (present && (!value || Object.keys(value).length !== 1 || typeof value.ref !== 'string')) return null;
      const id = present ? value.ref : null;
      return () => update(id, lookups?.fnMap?.get(id)?.name || id);
    },
    read(required) {
      if (selected) return {value: {ref: selected}};
      return required ? {error: caption + ': Choose a function.', control: picker} : {};
    },
  };
}

function structuredRunGroup(fields, host, {path = [], allowEmpty = false, referencePaths, fnId} = {}) {
  if (!Array.isArray(fields) || path.length > 64) return null;
  const names = new Set();
  const entries = [];
  for (const field of fields) {
    if (!field || typeof field.name !== 'string' || !field.name || names.has(field.name)) return null;
    names.add(field.name);
    const fieldPath = [...path, field.name];
    let entry;
    if (Object.hasOwn(field, 'fields')) {
      if (!['input-field', 'reference-inputs'].includes(field.kind)) return null;
      const group = document.createElement('fieldset');
      group.className = 'value-form-group';
      const legend = document.createElement('legend');
      legend.textContent = field.name + (field.required === false ? ' (optional)' : '');
      group.appendChild(legend);
      host.appendChild(group);
      entry = structuredRunGroup(field.fields, group, {
        path: fieldPath,
        allowEmpty: field.kind === 'input-field' && field.required === false && !field['required-now?'],
        referencePaths,
        fnId,
      });
    } else if (field.kind === 'input-field' && field.type != null) {
      entry = referencePaths?.has(JSON.stringify(fieldPath))
        ? structuredRunReference(field, host, fieldPath, fnId)
        : structuredRunLeaf(field, host, fieldPath);
    }
    if (!entry) return null;
    entries.push({field, entry});
  }
  // A required record can itself contain only optional or empty records.
  // Its parent still needs a presence control when there is no leaf to fill.
  const requiredNow = entries.some(({field, entry}) => field['required-now?'] === true || entry.requiredNow);
  const canSupplyEmpty = entries.every(({field, entry}) =>
    (!field.required && !field['required-now?']) || entry.canSupplyEmpty);
  let includeEmpty;
  if (allowEmpty && !requiredNow && canSupplyEmpty) {
    includeEmpty = document.createElement('input');
    includeEmpty.type = 'checkbox';
    const label = document.createElement('label');
    label.className = 'execute-option-label';
    label.appendChild(includeEmpty);
    label.appendChild(document.createTextNode('Supply ' + path.at(-1) + ' even without values'));
    host.appendChild(label);
  }
  const hasInput = () => entries.some(({entry}) => entry.supplied());
  const supplied = () => includeEmpty?.checked || hasInput();
  return {
    supplied,
    requiredNow,
    canSupplyEmpty,
    fill(present, value) {
      if (present && (!value || typeof value !== 'object' || Array.isArray(value)
          || Object.keys(value).some(name => !names.has(name)))) return null;
      const steps = [];
      for (const {field, entry} of entries) {
        const containsField = present && Object.hasOwn(value, field.name);
        if (!containsField && (field['required-now?'] || (present && field.required))) return null;
        const step = entry.fill(containsField, containsField ? value[field.name] : undefined);
        if (!step) return null;
        steps.push(step);
      }
      return () => {
        for (const step of steps) step();
        if (includeEmpty) includeEmpty.checked = present && !hasInput();
      };
    },
    read(required) {
      if (!required && !requiredNow && !supplied()) return {};
      const pairs = [];
      for (const {field, entry} of entries) {
        const result = entry.read(field['required-now?'] === true || field.required === true);
        if (result.error) return result;
        if (Object.hasOwn(result, 'value')) pairs.push([field.name, result.value]);
      }
      return {value: Object.fromEntries(pairs)};
    },
  };
}

function mountStructuredRunInputs(body, descriptor, fnId) {
  if (!body) return null;
  body.replaceChildren();
  const paths = descriptor?.['run-reference-paths'] ?? [];
  if (descriptor?.status === 'available' && (descriptor['run-available'] === true || paths.length > 0)
      && descriptor.kind === 'input-record') {
    const configuration = new Set(descriptor['configure-only'] || []);
    const fields = Array.isArray(descriptor.fields)
      ? descriptor.fields.filter(field => !configuration.has(field?.name)) : null;
    const root = structuredRunGroup(fields, body, {
      referencePaths: new Set(paths.map(path => JSON.stringify(path))),
      fnId,
    });
    if (root) {
      const status = document.createElement('div');
      status.className = 'execute-arg-form-error';
      status.setAttribute('role', 'status');
      body.appendChild(status);
      let revision = 0;
      body.addEventListener('input', () => {
        revision++;
        status.textContent = '';
      });
      if (!fields.length) {
        const note = document.createElement('div');
        note.className = 'execute-no-args-note';
        note.textContent = 'No remaining inputs.';
        body.appendChild(note);
      }
      return {
        revision: () => revision,
        read() {
          const {value, error, control} = root.read(true);
          status.textContent = error || '';
          if (error) {
            control?.setAttribute('aria-invalid', 'true');
            control?.focus();
          }
          return value;
        },
        restore(args) {
          const restore = args && root.fill(true, args);
          status.textContent = restore ? 'Inputs restored.' : 'These inputs no longer match the current form.';
          if (restore) restore();
        },
      };
    }
  }
  body.textContent = 'Structured inputs are unavailable for this function.';
  return null;
}

function structuredHistoryArgs(row, execId, fnId, basis) {
  if (row?.id !== execId || row['fn-id'] !== fnId || row['branch-id'] !== basis['branch-id']
      || row['graph-hash'] !== basis['graph-hash'] || row['tainted?'] || row['touched-secret?']
      || !['succeeded', 'cancelled'].includes(row.status)
      || !Array.isArray(row.args)) return null;
  const names = new Map(Object.entries(basis.slots).map(([name, slot]) => [slot, name]));
  const values = new Map();
  for (const arg of row.args) {
    const name = names.get(arg?.['slot-id']);
    if (!name || values.has(name) || !Object.hasOwn(arg, 'value') || arg['ref-fn-version-id'] != null
        || !Array.isArray(arg.items) || arg.items.length) return null;
    values.set(name, arg.value);
  }
  return Object.fromEntries(values);
}

function sameStructuredRepeatBasis(basis, fresh) {
  if (!fresh || fresh['branch-id'] !== basis['branch-id'] || fresh['graph-hash'] !== basis['graph-hash']
      || !fresh.slots || typeof fresh.slots !== 'object') return false;
  const fields = Object.entries(basis.slots);
  return Object.keys(fresh.slots).length === fields.length
    && fields.every(([name, id]) => Object.hasOwn(fresh.slots, name) && fresh.slots[name] === id);
}

function makeStructuredRepeat(fnId, descriptor, form, current) {
  const basis = descriptor?.['run-repeat'];
  if (!form || typeof basis?.['branch-id'] !== 'string' || typeof basis['graph-hash'] !== 'string'
      || !basis.slots || typeof basis.slots !== 'object') return null;
  let generation = 0;
  return async execId => {
    if (!current()) return;
    const own = ++generation;
    const draft = form.revision();
    let args = null;
    try {
      const [execution, subtree] = await Promise.all([
        authFetch(API.api_execute_id(execId), {method: 'GET'}),
        authFetch(API.api_graph_entities + '?scope=subtree&root-id=' + encodeURIComponent(fnId)),
      ]);
      if (execution.ok && subtree.ok) {
        const row = await execution.json();
        const {fns} = await subtree.json();
        const input = fns.find(fn => fn.id === fnId)?.['structured-input'];
        if (input?.status === 'available' && input['run-available'] === true
            && sameStructuredRepeatBasis(basis, input['run-repeat'])) {
          args = structuredHistoryArgs(row, execId, fnId, basis);
        }
      }
    } catch (_) { /* Keep the current draft when verification fails. */ }
    if (current() && own === generation && draft === form.revision()) form.restore(args);
  };
}
