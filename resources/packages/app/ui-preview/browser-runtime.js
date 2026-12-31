// A bounded evaluator for server-resolved ordinary graph calls. Inheritance,
// bindings and rename resolution remain the existing compiler's responsibility.
((host) => {
  

  const keywordPool = new Map();
  class Keyword {
    constructor(namespace, name) { this.namespace = namespace; this.name = name; Object.freeze(this); }
  }
  function keyword(name, namespace = null) {
    const key = JSON.stringify([namespace, name]);
    if (!keywordPool.has(key)) keywordPool.set(key, new Keyword(namespace, name));
    return keywordPool.get(key);
  }
  function integer(value) {
    if (!Number.isSafeInteger(value)) throw new Error('Browser graph requires a safe integer');
    return value;
  }
  function budget(remaining, depth) {
    if (depth > 64 || --remaining.nodes < 0) throw new Error('Browser graph value limit exceeded');
  }
  function checkedString(value) {
    if (typeof value !== 'string' || value.length > 1048576) throw new Error('Invalid graph string');
    return value;
  }
  function mapKey(value) {
    if (!(value instanceof Keyword) && typeof value !== 'string') throw new Error('Unsupported browser map key');
    return value;
  }
  function decodeValue(value, remaining, depth) {
    budget(remaining, depth);
    if (!Array.isArray(value)) throw new Error('Invalid graph value');
    const child = (item) => decodeValue(item, remaining, depth + 1);
    switch (value[0]) {
      case 'nil': if (value.length === 1) return null; break;
      case 'bool': if (value.length === 2 && typeof value[1] === 'boolean') return value[1]; break;
      case 'int': if (value.length === 2) return integer(value[1]); break;
      case 'string': if (value.length === 2) return checkedString(value[1]); break;
      case 'keyword':
        if (value.length === 3) return keyword(checkedString(value[2]), value[1] === null ? null : checkedString(value[1]));
        break;
      case 'vector': if (value.length === 2 && Array.isArray(value[1])) return value[1].map(child); break;
      case 'map':
        if (value.length === 2 && Array.isArray(value[1])) return new Map(value[1].map((pair) => {
          if (!Array.isArray(pair) || pair.length !== 2) throw new Error('Invalid graph map entry');
          return [mapKey(child(pair[0])), child(pair[1])];
        }));
        break;
      default: break;
    }
    throw new Error('Unsupported graph value');
  }
  function decode(value) { return decodeValue(value, {nodes: 50000}, 0); }
  function encodeValue(value, remaining, depth) {
    budget(remaining, depth);
    const child = (item) => encodeValue(item, remaining, depth + 1);
    if (value === null) return ['nil'];
    if (typeof value === 'boolean') return ['bool', value];
    if (typeof value === 'number') return ['int', integer(value)];
    if (typeof value === 'string') return ['string', checkedString(value)];
    if (value instanceof Keyword) return ['keyword', value.namespace, value.name];
    if (Array.isArray(value) || value instanceof LazySequence) {
      const items = []; for (const item of value) items.push(child(item)); return ['vector', items];
    }
    if (value instanceof Map) {
      const entries = [];
      for (const [k, v] of value) entries.push([child(mapKey(k)), child(v)]);
      return ['map', entries];
    }
    throw new Error('Unsupported graph value');
  }
  function encode(value, nodeLimit = 50000) { return encodeValue(value, {nodes: nodeLimit}, 0); }
  function equal(a, b) {
    if (a === b) return true;
    if ((Array.isArray(a) || a instanceof LazySequence) && (Array.isArray(b) || b instanceof LazySequence)) {
      const left = a[Symbol.iterator](); const right = b[Symbol.iterator]();
      for (;;) { const x = left.next(); const y = right.next(); if (x.done || y.done) return x.done === y.done; if (!equal(x.value, y.value)) return false; }
    }
    if (a instanceof Map && b instanceof Map) return a.size === b.size && [...a].every(([k, v]) => b.has(k) && equal(v, b.get(k)));
    return false;
  }
  function truth(value) { return value !== null && value !== false; }

  class Thunk {
    constructor(compute) { this.compute = compute; this.status = 'pending'; }
    force() {
      if (this.status === 'evaluating') throw new Error('Recursive browser graph value');
      if (this.status === 'failed') throw this.error;
      if (this.status === 'done') return this.value;
      this.status = 'evaluating';
      try { this.value = this.compute(); this.status = 'done'; return this.value; }
      catch (error) { this.error = error; this.status = 'failed'; throw error; }
    }
  }
  const force = (value) => value instanceof Thunk ? value.force() : value;
  // A structured input is an immutable Map view. Presence, key iteration
  // and size need no values. The other Map operations consume only the
  // entries they visit and use the same invocation-local cells as lookup.
  class DeferredRecord extends Map {
    constructor(fields) {
      super();
      for (const [key, cell] of fields) super.set(key, cell);
    }
    get(key) { return force(super.get(key)); }
    *entries() { for (const key of this.keys()) yield [key, this.get(key)]; }
    *values() { for (const key of this.keys()) yield this.get(key); }
    [Symbol.iterator]() { return this.entries(); }
    forEach(callback, self) {
      for (const [key, value] of this) callback.call(self, value, key, this);
    }
    set() { throw new Error('Cannot mutate a browser input record'); }
    delete() { throw new Error('Cannot mutate a browser input record'); }
    clear() { throw new Error('Cannot mutate a browser input record'); }
  }
  class LazySequence {
    constructor(items) { this.items = items; }
    *[Symbol.iterator]() { for (const item of this.items) yield force(item); }
  }
  const isSequence = (value) => value instanceof LazySequence;
  // Internal only: supplied values and the result codec cannot mint or carry
  // callables. A closure always names a checked target in this plan.
  const graphClosures = new WeakSet();
  const closureValueLimits = new WeakMap();
  class GraphClosure {
    constructor(invoke, external = invoke, valueNodeLimit = 50000) {
      this.invoke = invoke;
      this.external = external;
      graphClosures.add(this);
      closureValueLimits.set(this, valueNodeLimit);
      Object.freeze(this);
    }
  }
  function sequence(value) {
    if (value === null) return [];
    if (Array.isArray(value) || value instanceof LazySequence) return value;
    throw new Error('Browser graph requires a sequence');
  }
  function lookup(collection, key, fallback) {
    if (typeof collection === 'string') throw new Error('Browser string indexing is unsupported');
    if (collection instanceof Map) return collection.has(key) ? collection.get(key) : fallback;
    if (Array.isArray(collection) && Number.isInteger(key) && key >= 0 && key < collection.length) return collection[key];
    return fallback;
  }
  function scalarString(value) {
    if (value === null) return '';
    if (value instanceof Keyword) return ':' + (value.namespace ? value.namespace + '/' : '') + value.name;
    if (typeof value === 'string' || typeof value === 'boolean' || Number.isSafeInteger(value)) return String(value);
    throw new Error('Browser str requires scalar parts');
  }
  // Clojure compares vectors by length, then their elements. Maps and lazy
  // sequences are not Comparable; accepting them would invent JVM semantics.
  function compareValues(left, right, tick, depth = 0) {
    tick();
    if (depth > 64) throw new Error('Browser graph comparison depth exceeded');
    if (left === right) return 0;
    if (left === null) return -1;
    if (right === null) return 1;
    if (Array.isArray(left) && Array.isArray(right)) {
      if (left.length !== right.length) return left.length < right.length ? -1 : 1;
      for (let index = 0; index < left.length; index++) {
        const compared = compareValues(left[index], right[index], tick, depth + 1);
        if (compared) return compared;
      }
      return 0;
    }
    if (left instanceof Keyword && right instanceof Keyword) {
      return compareValues(left.namespace, right.namespace, tick, depth + 1)
        || compareValues(left.name, right.name, tick, depth + 1);
    }
    if (typeof left === typeof right && ['string', 'number', 'boolean'].includes(typeof left)) {
      return left < right ? -1 : left > right ? 1 : 0;
    }
    throw new Error('Browser graph requires comparable sort keys');
  }
  const operations = {
    const: (arg) => arg('value'),
    call: (arg) => {
      const func = arg('func');
      if (!(graphClosures.has(func))) throw new Error('Browser call requires a graph callback');
      return func.invoke(arg('arg'));
    },
    'server-call': (arg) => operations.call(arg),
    list: (arg) => arg('items'),
    map: (arg, tick) => {
      const func = arg('func');
      if (!(graphClosures.has(func))) throw new Error('Browser map requires a graph callback');
      const values = [];
      for (const item of sequence(arg('coll'))) {
        tick();
        if (values.length >= 50000) throw new Error('Browser graph sequence limit exceeded');
        values.push(func.invoke(item));
      }
      // JVM map is doall(map ...): eager callbacks, but a seq rather than a
      // vector. Preserve get/equality/Hiccup semantics until result encoding.
      return new LazySequence(values);
    },
    filter: (arg, tick) => {
      const pred = arg('pred');
      if (!(graphClosures.has(pred))) throw new Error('Browser filter requires a graph callback');
      const values = [];
      let count = 0;
      for (const item of sequence(arg('coll'))) {
        tick();
        if (++count > 50000) throw new Error('Browser graph sequence limit exceeded');
        if (truth(pred.invoke(item))) values.push(item);
      }
      // JVM filter realizes predicates inside the execution scope and returns a seq.
      return new LazySequence(values);
    },
    'group-by': (arg, tick) => {
      const callback = arg('key-fn');
      if (!(graphClosures.has(callback))) throw new Error('Browser group-by requires a graph callback');
      const groups = new Map();
      let count = 0;
      for (const item of sequence(arg('coll'))) {
        tick();
        if (++count > 50000) throw new Error('Browser graph sequence limit exceeded');
        const group = mapKey(callback.invoke(item));
        if (!groups.has(group)) groups.set(group, []);
        groups.get(group).push(item);
      }
      return groups;
    },
    'partition-by': (arg, tick) => {
      const callback = arg('key-fn');
      if (!(graphClosures.has(callback))) throw new Error('Browser partition-by requires a graph callback');
      const runs = [];
      let previous;
      let first = true;
      let count = 0;
      for (const item of sequence(arg('coll'))) {
        tick();
        if (++count > 50000) throw new Error('Browser graph sequence limit exceeded');
        const current = callback.invoke(item);
        if (first || !equal(current, previous)) runs.push([]);
        runs[runs.length - 1].push(item);
        previous = current;
        first = false;
      }
      return runs;
    },
    'sort-by': (arg, tick) => {
      const callback = arg('key-fn');
      if (!(graphClosures.has(callback))) throw new Error('Browser sort-by requires a graph callback');
      const rows = [];
      for (const item of sequence(arg('coll'))) {
        tick();
        if (rows.length >= 50000) throw new Error('Browser graph sequence limit exceeded');
        rows.push({item, key: callback.invoke(item)});
      }
      // Exported key callbacks are pure. Evaluate once per row rather than
      // recompute a composition for every comparison; stable ties keep order.
      rows.sort((left, right) => compareValues(left.key, right.key, tick));
      return rows.map(row => row.item);
    },
    vals: (arg, tick) => {
      const collection = arg('map');
      if (collection === null) return [];
      if (!(collection instanceof Map)) throw new Error('Browser vals requires a map');
      const values = [];
      for (const item of collection.values()) { tick(); values.push(item); }
      return values;
    },
    take: (arg, tick) => {
      const count = integer(arg('count'));
      const values = [];
      const source = sequence(arg('coll'))[Symbol.iterator]();
      for (let index = 0; index < count; index++) {
        tick();
        const next = source.next();
        if (next.done) break;
        if (values.length >= 50000) throw new Error('Browser graph sequence limit exceeded');
        values.push(next.value);
      }
      return values;
    },
    concat: (arg, tick) => {
      const values = [];
      for (const coll of sequence(arg('colls'))) {
        tick();
        for (const item of sequence(coll)) {
          tick();
          if (values.length >= 50000) throw new Error('Browser graph sequence limit exceeded');
          values.push(item);
        }
      }
      return values;
    },
    str: (arg, tick) => {
      let result = '';
      for (const part of sequence(arg('parts'))) {
        tick();
        result = checkedString(result + scalarString(part));
      }
      return result;
    },
    'str-starts-with?': (arg) => {
      const value = arg('string');
      return value === null ? false : checkedString(value).startsWith(checkedString(arg('prefix')));
    },
    'str-lower': (arg) => checkedString(arg('string')).toLowerCase(),
    'str-clip': (arg) => {
      const string = checkedString(arg('string'));
      const limit = integer(arg('limit'));
      if (limit < 0) throw new Error('Browser str-clip requires a non-negative limit');
      return string.slice(0, limit);
    },
    // java.lang.String.trim, used by clojure.string/trim, removes code units
    // <= U+0020. JavaScript trim also removes NBSP and would change semantics.
    'str-trim': (arg) => {
      const string = checkedString(arg('string'));
      let start = 0;
      let end = string.length;
      while (start < end && string.charCodeAt(start) <= 32) start++;
      while (end > start && string.charCodeAt(end - 1) <= 32) end--;
      return string.slice(start, end);
    },
    'str-contains?': (arg) => {
      const string = arg('string');
      return string === null ? false : checkedString(string).includes(checkedString(arg('substring')));
    },
    get: (arg) => lookup(arg('coll'), arg('key'), arg('default')),
    assoc: (arg) => {
      const source = arg('map');
      const key = arg('key'); const value = arg('value');
      if (Array.isArray(source)) {
        if (!Number.isSafeInteger(key) || key < 0 || key > source.length) throw new Error('Invalid vector index');
        const result = source.slice(); result[key] = value; return result;
      }
      if (source !== null && source !== false && !(source instanceof Map)) throw new Error('Browser assoc requires a map or vector');
      if (!(key instanceof Keyword) && typeof key !== 'string') throw new Error('Unsupported browser map key');
      const result = new Map(source || []); result.set(key, value); return result;
    },
    zipmap: (arg) => {
      const keys = sequence(arg('keys'))[Symbol.iterator]();
      const vals = sequence(arg('vals'))[Symbol.iterator]();
      const result = new Map();
      for (;;) { const k = keys.next(); if (k.done) break; const v = vals.next(); if (v.done) break; if (!(k.value instanceof Keyword) && typeof k.value !== 'string') throw new Error('Unsupported browser map key'); result.set(k.value, v.value); }
      return result;
    },
    if: (arg) => arg(truth(arg('test')) ? 'then' : 'else'),
    'equal?': (arg) => equal(arg('a'), arg('b')),
    'nil?': (arg) => arg('value') === null,
    'as-ui-view': (arg) => arg('hiccup'),
    'encode-view': (arg) => arg('view'),
    coalesce: (arg) => {
      const value = arg('value');
      return truth(value) ? value : arg('default');
    },
    add: (arg) => { let total = 0; for (const value of sequence(arg('nums'))) total = integer(total + integer(value)); return total; },
    lte: (arg, tick) => {
      const source = sequence(arg('nums'))[Symbol.iterator]();
      let consumed = 0;
      const next = () => {
        tick();
        const item = source.next();
        if (!item.done) {
          if (++consumed > 50000) throw new Error('Browser graph sequence limit exceeded');
          integer(item.value);
        }
        return item;
      };
      const first = next();
      if (first.done) throw new Error('Browser lte requires at least one number');
      const second = next();
      if (second.done) return true;
      const third = next();
      if (third.done) return first.value <= second.value;
      // Clojure apply's variadic dispatch observes this lookahead even when
      // the first pair is descending. Later tail reads follow <= short-circuiting.
      let lookahead = next();
      let left = first.value; let right = second.value; let head = third.value;
      for (;;) {
        if (left > right) return false;
        if (lookahead === undefined) lookahead = next();
        if (lookahead.done) return right <= head;
        left = right; right = head; head = lookahead.value;
        lookahead = undefined;
      }
    },
    mod: (arg) => {
      const a = integer(arg('dividend')); const b = integer(arg('divisor'));
      if (!b) throw new Error('Division by zero');
      const remainder = a % b; return remainder === 0 ? 0 : integer(remainder + (Math.sign(remainder) === Math.sign(b) ? 0 : b));
    },
    count: (arg) => {
      const value = arg('coll');
      if (value === null) return 0;
      if (value instanceof Map) return value.size;
      if (Array.isArray(value) || typeof value === 'string') return value.length;
      if (value instanceof LazySequence) { let count = 0; for (const _item of value) count++; return count; }
      throw new Error('Browser count requires a collection');
    },
    hiccup: (arg) => {
      const tag = arg('tag'); const attrs = arg('attrs');
      return [tag instanceof Keyword ? tag : keyword(tag), ...(truth(attrs) ? [attrs] : []), ...sequence(arg('children'))];
    },
  };

  const operationBudgets = new WeakMap();
  function checkOperationDeadline(state) {
    if (!state?.now) return;
    const current = state.now();
    if (!Number.isFinite(current) || current < state.last) throw new Error('Invalid browser batch clock');
    state.last = current;
    if (current >= state.deadline) throw new Error('Browser graph batch time limit exceeded');
  }
  function createOperationBudget(limit, {durationMs = null, now = () => host.performance.now()} = {}) {
    if (!Number.isSafeInteger(limit) || limit < 1) throw new Error('Invalid browser batch budget');
    const state = {remaining: limit, sampled: 0};
    if (durationMs !== null) {
      if (!Number.isSafeInteger(durationMs) || durationMs < 1 || typeof now !== 'function') {
        throw new Error('Invalid browser batch duration');
      }
      state.last = now();
      state.deadline = state.last + durationMs;
      if (!Number.isFinite(state.last) || !Number.isFinite(state.deadline)) throw new Error('Invalid browser batch clock');
      state.now = now;
    }
    const token = Object.create(null);
    Object.defineProperty(token, 'remaining', {get: () => state.remaining});
    Object.freeze(token);
    operationBudgets.set(token, state);
    return token;
  }
  function routeRecord(field, value, slots, tick, remaining) {
    const extras = (field.whole === true || field.whole === 'any') && field.slot ? new Map() : null;
    routeStructured(field.fields, value, slots, tick, remaining, false, extras, field.whole);
    if (field.slot) slots.set(field.slot, extras);
  }
  function routeStructured(fields, supplied, slots, tick, remaining, root, extras = null, keyType = null) {
    const record = root
      ? supplied && typeof supplied === 'object' && !Array.isArray(supplied) && !(supplied instanceof Map)
      : supplied instanceof Map;
    if (!record) throw new Error('Expected a graph input record');
    const byKey = new Map(fields.map((field) => [root ? field.name : decode(field.key), field]));
    const keys = root ? Object.keys(supplied) : supplied.keys();
    for (const key of keys) {
      tick();
      const field = byKey.get(key);
      if (!field) {
        if (!extras || (keyType !== 'any' && !(key instanceof Keyword))) throw new Error('Unknown graph input field');
        if (!Number.isSafeInteger(key)) mapKey(key);
        if (!remaining && supplied instanceof DeferredRecord) {
          extras.set(key, new Thunk(() => supplied.get(key)));
        } else {
          const value = supplied.get(key);
          if (remaining) encodeValue(value, remaining, 0);
          extras.set(key, value);
        }
        continue;
      }
      // Internal callback inputs already belong to graph evaluation.
      // Retain deferred leaves and validate them only when the callback reads.
      if (!remaining && !field.fields && supplied instanceof DeferredRecord) {
        slots.set(field.slot, new Thunk(() => supplied.get(key)));
        continue;
      }
      const value = root ? supplied[key] : supplied.get(key);
      if (field.fields) {
        routeRecord(field, value, slots, tick, remaining);
      } else {
        if (remaining) encodeValue(value, remaining, 0);
        slots.set(field.slot, value);
      }
    }
  }
  function structuredPresence(input, slots, tick, inherited) {
    const present = new Set();
    const hasSource = (source) => present.has(source) || inherited?.has(source);
    const explicitlySupplied = (source) => slots.has(source);
    const deferredRequired = new Set();
    for (const rule of input.presence) {
      tick();
      if (rule['fallback-members'] && !slots.has(rule.id)
          && !rule['fallback-members'].some(explicitlySupplied)) {
        for (const child of rule['required-fields'] || []) {
          tick();
          deferredRequired.add(child);
        }
      }
      if (rule.kind === 'always' || (rule.kind === 'supplied' && slots.has(rule.id))
          || (rule.kind === 'supplied-record' && slots.has(rule.id))
          || ((rule.kind === 'supplied-record' || rule.kind === 'any-present')
              && (rule.sources.some(hasSource) || rule['default-members']?.some(explicitlySupplied)))) {
        present.add(rule.id);
      }
    }
    for (const id of input.required) if (!deferredRequired.has(id) && !present.has(id)) throw new Error('Missing graph input field');
    for (const rule of input.presence) {
      if (slots.has(rule.id) && rule['required-fields']?.some((id) => !present.has(id))) {
        throw new Error('Missing graph input field');
      }
    }
    return present;
  }
  function matchesPrimitiveInput(value, type) {
    switch (type) {
      case 'any': return true;
      case 'empty-map': return value instanceof Map && value.size === 0;
      case 'jsonb': return value === null || typeof value === 'boolean' || typeof value === 'number'
          || typeof value === 'string' || Array.isArray(value) || value instanceof Map;
      case 'null': return value === null;
      case 'bool': return typeof value === 'boolean';
      case 'text': return typeof value === 'string';
      case 'int':
      case 'numeric': return Number.isSafeInteger(value);
      case 'keyword': return value instanceof Keyword;
      default: return false;
    }
  }
  function matchesInput(value, type, tick) {
    if (typeof type === 'string') return matchesPrimitiveInput(value, type);
    if (type && Object.hasOwn(type, 'intMin')) {
      return Number.isSafeInteger(value) && Number.isSafeInteger(type.intMin) && value >= type.intMin;
    }
    if (Array.isArray(type?.textAlternatives)) {
      if (typeof value !== 'string' || typeof type.textPrefix !== 'string' || !value.startsWith(type.textPrefix)) return false;
      const tail = value.slice(type.textPrefix.length);
      return type.textAlternatives.some(([width, chars]) => {
        tick();
        if (tail.length !== width) return false;
        for (const c of tail) { tick(); if (!chars.includes(c)) return false; }
        return true;
      });
    }
    if (type && Object.hasOwn(type, 'textEnum')) {
      if (typeof value !== 'string' || Object.keys(type).length !== 1 || !Array.isArray(type.textEnum)) return false;
      let found = false;
      for (const member of type.textEnum) {
        tick();
        if (typeof member !== 'string') return false;
        if (member === value) found = true;
      }
      return found;
    }
    if (Array.isArray(type?.anyOf)) {
      return type.anyOf.some((candidate) => {
        tick();
        return matchesInput(value, candidate, tick);
      });
    }
    if (Array.isArray(type?.recordFields) && value instanceof Map) {
      return type.recordFields.every(([ns, name, fieldType]) => {
        tick();
        const key = keyword(name, ns);
        return value.has(key) && matchesInput(value.get(key), fieldType, tick);
      });
    }
    if (Array.isArray(type?.recordKeys) && value instanceof Map) {
      for (const key of value.keys()) {
        tick();
        if (type.keyType !== 'any' && !(key instanceof Keyword)) return false;
      }
      return type.recordKeys.every(([ns, name]) => {
        tick();
        return value.has(keyword(name, ns));
      });
    }
    if (type?.listOf && (Array.isArray(value) || value instanceof LazySequence)) {
      if (type.listOf === 'any') return true;
      for (const item of value) {
        tick();
        if (!matchesInput(item, type.listOf, tick)) return false;
      }
      return true;
    }
    if (Array.isArray(type?.mapOf) && value instanceof Map) {
      const [keyType, valueType] = type.mapOf;
      for (const key of value.keys()) {
        tick();
        if (!matchesInput(key, keyType, tick)
            || (valueType !== 'any' && !matchesInput(value.get(key), valueType, tick))) return false;
      }
      return true;
    }
    return false;
  }
  function checkedInput(value, type, tick) {
    if (!matchesInput(value, type, tick)) throw new Error('Value does not match the required graph input type');
    return value;
  }
  function createRuntime(plan, {operationLimit = 10000, valueNodeLimit = 50000, serverCall} = {}) {
    if ((plan.format !== 1 && plan.format !== 2) || plan.primitiveAbi !== 1) {
      throw new Error('Unsupported browser graph format');
    }
    if (!Number.isSafeInteger(valueNodeLimit) || valueNodeLimit < 1 || valueNodeLimit > 200000) {
      throw new Error('Invalid browser graph value limit');
    }
    const functions = new Map(plan.functions.map((fn) => [fn.id, fn]));
    const primitives = new Map(plan.primitives.map(({id, op}) => {
      if (!Object.hasOwn(operations, op)) throw new Error('Unsupported browser primitive: ' + id);
      return [id, operations[op]];
    }));
    function run(entry, supplied = {}, operationBudget = null) {
      let shared = operationBudget === null ? null : operationBudgets.get(operationBudget);
      if (operationBudget !== null && !shared) throw new Error('Invalid browser batch budget token');
      if (shared && shared.remaining < 1) throw new Error('Browser graph batch operation limit exceeded');
      checkOperationDeadline(shared);
      const id = plan.entries[entry] || entry;
      const input = plan.inputs[id];
      if (!input || !functions.has(id)) throw new Error('Unknown browser graph entry');
      const root = {slots: new Map(), names: new Map()};
      const structured = plan.format === 2 ? input.structured : null;
      if (!structured) {
        const accepted = new Set(input.accepted);
        for (const name of Object.keys(supplied)) if (!accepted.has(name)) throw new Error('Unknown graph argument: ' + name);
        for (const name of input.required) if (!Object.hasOwn(supplied, name)) throw new Error('Missing graph argument: ' + name);
        for (const [name, value] of Object.entries(supplied)) { encode(value, valueNodeLimit); root.names.set(name, value); }
        for (const {name, slots} of input.destinations) if (Object.hasOwn(supplied, name)) for (const slot of slots) root.slots.set(slot, supplied[name]);
      }
      checkOperationDeadline(shared);
      let remaining = operationLimit;
      const cache = new WeakMap();
      function tick() {
        remaining--;
        if (shared) shared.remaining--;
        if (remaining < 0) throw Object.assign(new Error('Browser graph operation limit exceeded'), {code: 'graph-operation-limit'});
        if (shared && shared.remaining < 0) throw new Error('Browser graph batch operation limit exceeded');
        if (shared && ++shared.sampled >= 256) {
          shared.sampled = 0;
          checkOperationDeadline(shared);
        }
      }
      if (structured) {
        const { slots } = root;
        routeStructured(structured.fields, supplied, slots, tick, {nodes: valueNodeLimit}, true);
        root.frame = id;
        root.present = structuredPresence(structured, slots, tick);
      }
      let open = true;
      // Resolve captures along the lexical chain only. Each invocation keeps
      // its own slots and memoized results, including nested callbacks.
      function lookupFrame(frame, matches) {
        while (frame && !matches(frame)) {
          tick();
          frame = frame.parent;
        }
        return frame;
      }
      const available = (address, frame) => address === undefined
        || !!lookupFrame(frame, owner => owner.present?.has(address));
      function assertLiveCallback() {
        if (!open) throw new Error('Graph callback is outside its invocation');
      }
      function callbackEntryCell(value) {
        if (value.kind !== 'checked-entry-closure') return null;
        const id = value.entryCell;
        const cell = functions.get(id);
        const arg = cell?.args?.[0];
        if (typeof id !== 'string' || typeof value.fn !== 'string' || !value.slots.includes(id)
            || cell?.frame !== value.fn || primitives.get(cell.primitive) !== operations.const
            || cell.env.length || cell.aliases.length || cell.args.length !== 1 || arg?.name !== 'value'
            || arg.present !== undefined || arg.sourceName !== undefined) {
          throw new Error('Invalid browser callback entry cell');
        }
        let check = arg.expr;
        while (check?.kind === 'validate') { tick(); check = check.expr; }
        const type = check?.type;
        const flatMap = Array.isArray(type?.mapOf) && type.mapOf.length === 2
          && ['keyword', 'text'].includes(type.mapOf[0]) && type.mapOf[1] === 'any';
        if (check?.kind !== 'supplied' || check.slot !== id || (!flatMap && type?.listOf !== 'any')
            || Object.keys(type).length !== 1) {
          throw new Error('Invalid browser callback entry cell');
        }
        return id;
      }
      function checkedClosure(value, parent, records) {
        const entryCell = callbackEntryCell(value);
        const invoke = (item) => {
          assertLiveCallback();
          const slots = new Map();
          if (records.length) {
            for (const record of records) {
              tick();
              routeRecord(record, item, slots, tick, null);
            }
          } else {
            for (const slot of value.slots) {
              tick();
              slots.set(slot, item);
            }
          }
          const frame = {slots, names: new Map(), parent, frame: value.fn,
            present: structuredPresence(value, slots, tick, {has: address => available(address, parent)})};
          if (entryCell !== null) call(entryCell, frame);
          return call(value.fn, frame);
        };
        return new GraphClosure(invoke, () => {
          throw new Error('Graph callback is outside its invocation');
        }, valueNodeLimit);
      }
      function closure(value, frame) {
        const captured = {slots: new Map(frame.slots), names: new Map(frame.names)};
        // Per-call lambda arguments shadow a shared reader already populated outside the closure.
        for (const slot of value.lambdaSlots || []) captured.slots.delete(slot);
        for (const {slot, name} of value.translation) {
          if (!captured.slots.has(slot) && captured.names.has(name)) {
            const item = captured.names.get(name);
            // Match apply-hof-translation: copying an env thunk into the slot
            // route can recurse through the same deferred binding chain.
            if (!(item instanceof Thunk)) captured.slots.set(slot, item);
          }
        }
        const invoke = (item) => {
          const invocation = {slots: new Map(captured.slots), names: new Map(captured.names)};
          if (value.lambdaParams.length) {
            invocation.names.set(value.lambdaParams[0], item);
            for (const slot of value.lambdaSlots || []) invocation.slots.set(slot, item);
          }
          return call(value.fn, invocation);
        };
        return new GraphClosure(invoke, (item, budget = null) => {
          shared = budget === null ? null : operationBudgets.get(budget);
          if (budget !== null && !shared) throw new Error('Invalid browser batch budget token');
          checkOperationDeadline(shared);
          encode(item, valueNodeLimit);
          remaining = operationLimit;
          return invoke(item);
        }, valueNodeLimit);
      }
      function expr(value, frame) {
        if (frame.parent) assertLiveCallback();
        tick();
        switch (value.kind) {
          case 'literal': return decode(value.value);
          case 'supplied':
            if (!structured) throw new Error('Unsupported browser expression');
            return checkedInput(force(frame.slots.get(value.slot)), value.type, tick);
          case 'supplied-default': {
            if (!structured || frame.parent) throw new Error('Unsupported browser expression');
            if (!Array.isArray(value.fallback) || !['nil', 'string'].includes(value.fallback[0])) {
              throw new Error('Invalid browser field default');
            }
            const input = frame.slots.has(value.slot) ? frame.slots.get(value.slot) : decode(value.fallback);
            return checkedInput(input, value.type, tick);
          }
          case 'supplied-reference-default': {
            if (!structured || typeof value.source !== 'string'
                || functions.get(value.source)?.frame !== frame.frame) {
              throw new Error('Unsupported browser expression');
            }
            // The raw override belongs to the declaring invocation; the
            // default itself still evaluates in this fresh callback frame.
            const supplied = lookupFrame(frame, owner => owner.slots.has(value.slot))?.slots;
            const input = supplied?.has(value.slot)
              ? force(supplied.get(value.slot)) : call(value.source, frame);
            return checkedInput(input, value.type, tick);
          }
          case 'validate':
            if (!structured) throw new Error('Unsupported browser expression');
            return checkedInput(expr(value.expr, frame), value.type, tick);
          case 'projection-default':
            if (!structured || typeof value.present !== 'string') throw new Error('Unsupported browser expression');
            return expr(available(value.present, frame) ? value.expr : value.fallback, frame);
          case 'optional-rename':
            if (!structured || typeof value.present !== 'string') throw new Error('Unsupported browser expression');
            return available(value.present, frame) ? expr(value.expr, frame) : null;
          case 'read': return force(frame.slots.has(value.slot) ? frame.slots.get(value.slot) : frame.names.has(value.name) ? frame.names.get(value.name) : null);
          case 'seq': return new LazySequence(value.items.map((item) => new Thunk(() => expr(item, frame))));
          case 'record': {
            if (plan.format !== 2 || !Array.isArray(value.fields) || value.fields.length > valueNodeLimit) {
              throw new Error('Invalid browser input record');
            }
            if (value.fallbackRecord && !frame.slots.has(value.fallbackRecord.slot)
                && !value.fields.some(field => frame.slots.has(field.present))) {
              const source = value.fallbackRecord.source;
              if (typeof source !== 'string' || functions.get(source)?.frame !== frame.frame) {
                throw new Error('Invalid browser record source');
              }
              const fallback = call(source, frame);
              if (!(fallback instanceof Map)) throw new Error('Missing graph input field');
              const checked = new Map();
              for (const field of value.fields) {
                tick();
                const key = mapKey(decodeValue(field.key, {nodes: 1}, 0));
                if (checked.has(key)) throw new Error('Duplicate browser input field');
                if (field.required && !fallback.has(key)) throw new Error('Missing graph input field');
                checked.set(key, field.checks);
              }
              const cells = new Map();
              for (const key of fallback.keys()) {
                tick();
                cells.set(key, new Thunk(() => {
                  const item = fallback.get(key);
                  for (const check of checked.get(key) || []) checkedInput(item, check, tick);
                  return item;
                }));
              }
              return new DeferredRecord(cells);
            }
            const extras = value.wholeSlot ? frame.slots.get(value.wholeSlot) : null;
            const fields = new Map(extras || []);
            for (const field of value.fields) {
              tick();
              if (!available(field.present, frame)) continue;
              if (typeof field?.expr?.kind !== 'string') throw new Error('Invalid browser input field');
              const key = mapKey(decodeValue(field.key, {nodes: 1}, 0));
              if (fields.has(key)) throw new Error('Duplicate browser input field');
              fields.set(key, new Thunk(() => expr(field.expr, frame)));
            }
            return new DeferredRecord(fields);
          }
          case 'closure': return closure(value, frame);
          case 'checked-closure':
          case 'checked-entry-closure': {
            if (!structured || !Array.isArray(value.slots)
                || value.slots.length > operationLimit
                || new Set(value.slots).size !== value.slots.length
                || value.slots.some(slot => typeof slot !== 'string')) {
              throw new Error('Invalid checked browser callback');
            }
            const records = value.records ?? (value.record ? [value.record] : []);
            if (!Array.isArray(records) || records.length > operationLimit
                || (value.records && value.record)
                || (records.length && value.slots.length)
                || records.some(record => typeof record?.slot !== 'string' || !Array.isArray(record.fields))
                || new Set(records.map(record => record.slot)).size !== records.length) {
              throw new Error('Invalid checked browser callback record');
            }
            return checkedClosure(value, frame, records);
          }
          case 'server': return new GraphClosure(item => {
            if (typeof serverCall !== 'function') throw new Error('Server call transport is unavailable');
            return serverCall(value.descriptor, item);
          });
          case 'call': {
            let calleeFrame = frame;
            if (value.renames.length) {
              calleeFrame = {slots: frame.slots, names: new Map(frame.names)};
              for (const {callee, caller} of value.renames) calleeFrame.names.set(callee, frame.names.has(caller) ? frame.names.get(caller) : null);
            }
            return call(value.fn, calleeFrame);
          }
          default: throw new Error('Unsupported browser expression');
        }
      }
      function call(fnId, incoming) {
        tick();
        if (structured) {
          const owner = functions.get(fnId)?.frame;
          if (owner !== undefined && owner !== incoming.frame) {
            incoming = lookupFrame(incoming, frame => frame.frame === owner);
            if (!incoming) throw new Error('Invalid browser input frame');
          }
        }
        let byFunction = cache.get(incoming);
        if (!byFunction) { byFunction = new Map(); cache.set(incoming, byFunction); }
        if (byFunction.has(fnId)) return byFunction.get(fnId).force();
        const result = new Thunk(() => {
          const fn = functions.get(fnId);
          if (!fn) throw new Error('Missing browser graph function: ' + fnId);
          // Transparent pure calls share the immutable incoming frame and its memo.
          // Aliases and local bindings require isolated maps for lexical shadowing.
          const frame = fn.aliases.length || fn.env.length
            ? {slots: fn.env.length ? new Map(incoming.slots) : incoming.slots,
              names: new Map(incoming.names)} : incoming;
          for (const {fromName, toName} of fn.aliases) if (frame.names.has(fromName) && !frame.names.has(toName)) frame.names.set(toName, frame.names.get(fromName));
          const aliasedNames = fn.env.length ? new Map(frame.names) : null;
          const envRoutes = fn.env.length
            ? new Map(fn.env.map(({name, routes}) => [name, routes || []])) : null;
          function sourceScope(name) {
            const scope = {slots: new Map(frame.slots), names: new Map(frame.names)};
            if (aliasedNames.has(name)) scope.names.set(name, aliasedNames.get(name));
            else scope.names.delete(name);
            for (const slot of envRoutes.get(name) || []) {
              if (incoming.slots.has(slot)) scope.slots.set(slot, incoming.slots.get(slot));
              else scope.slots.delete(slot);
            }
            return scope;
          }
          for (const binding of fn.env) {
            const value = new Thunk(() => expr(binding.expr, sourceScope(binding.name)));
            frame.names.set(binding.name, value);
            for (const slot of binding.routes || []) frame.slots.set(slot, value);
          }
          const args = new Map();
          for (const arg of fn.args) {
            if (available(arg.present, frame)) {
              args.set(arg.name, new Thunk(() => expr(arg.expr, arg.sourceName ? sourceScope(arg.sourceName) : frame)));
            }
          }
          const operation = primitives.get(fn.primitive);
          if (!operation) throw new Error('Missing browser primitive: ' + fn.primitive);
          try { return operation((name) => args.has(name) ? args.get(name).force() : null, tick); }
          catch (error) { if (!error.fnId) error.fnId = fnId; throw error; }
        });
        byFunction.set(fnId, result);
        return result.force();
      }
      try {
        const result = call(id, root);
        checkOperationDeadline(shared);
        return result;
      } finally {
        open = false;
      }
    }
    return {run};
  }
  function invoke(callback, input = null, operationBudget = null) {
    if (!(graphClosures.has(callback))) throw new Error('Expected a graph callback');
    if (operationBudget !== null && !operationBudgets.has(operationBudget)) throw new Error('Invalid browser batch budget token');
    encode(input, closureValueLimits.get(callback));
    return callback.external(input, operationBudget);
  }
  const isCallable = value => graphClosures.has(value);
  const api = {invoke, isCallable, createRuntime, createOperationBudget, encode, decode, keyword, Keyword, equal, isSequence};
  host.GraphdenBrowser = api;
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
})(typeof window === 'undefined' ? globalThis : window);
