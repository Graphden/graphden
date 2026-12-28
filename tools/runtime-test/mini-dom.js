// A DOM small enough to read, big enough for the editor's element
// builders — so a function that only ever builds nodes can be tested
// with `node`, no browser and no graphden stack.
//
// Why this exists: the type-helper tests used to run `page.evaluate`
// against a LIVE editor, which meant they needed a built image and a
// database to assert that `shortTypeLabel(['list','text'])` is
// `'[text]'`. That is a pure function. It also meant the assertions
// were only as stable as whatever types the server happened to ship
// that day. Here the inputs are written down in the test.
//
// Supported, because the builders under test use exactly this much:
//   createElement / createTextNode, appendChild, textContent,
//   className + classList.add/remove/contains/toggle, id (reflected),
//   setAttribute/getAttribute,
//   title / href / style.cursor, addEventListener + click(),
//   querySelector / querySelectorAll over `tag.a.b` selectors with
//   descendant combinators (`.parent .child`) and `a, b` selector lists,
//   `dataset` (reflected onto `data-*` attributes), `isConnected` (true
//   under the document's body).
//
// NOT supported, on purpose: innerHTML, layout, CSS, events that
// bubble to anything but their own listeners. A builder that needs
// those is not a pure builder and belongs in the e2e suite.

'use strict';

// `tag.a.b[attr][attr="v"]` — the shapes the runtime's builders use.
const SELECTOR_RE = /^([a-zA-Z][\w-]*)?(#[\w-]+)?((?:\.[\w-]+)*)((?:\[[^\]]+\])*)$/;
const ATTR_RE = /\[([\w-]+)(?:=(?:"([^"]*)"|'([^']*)'|([^\]]*)))?\]/g;

function parseSimple(sel) {
  const m = SELECTOR_RE.exec(sel);
  if (!m) throw new Error('mini-dom: unsupported selector fragment "' + sel + '"');
  const attrs = [];
  let a;
  ATTR_RE.lastIndex = 0;
  while ((a = ATTR_RE.exec(m[4] || '')) !== null) {
    const value = a[2] !== undefined ? a[2] : (a[3] !== undefined ? a[3] : a[4]);
    attrs.push({ name: a[1], value: value === undefined ? null : value });
  }
  return {
    tag: m[1] ? m[1].toLowerCase() : null,
    id: m[2] ? m[2].slice(1) : null,
    classes: (m[3] || '').split('.').filter(Boolean),
    attrs,
  };
}

function matches(node, part) {
  if (part.tag && node.tagName.toLowerCase() !== part.tag) return false;
  if (part.id && node.getAttribute('id') !== part.id) return false;
  if (!part.classes.every((c) => node.classList.contains(c))) return false;
  return part.attrs.every(({ name, value }) => {
    const got = node.getAttribute(name);
    if (got === null) return false;
    return value === null ? true : got === value;
  });
}

function descendants(node, acc) {
  for (const child of node.children) {
    if (child.tagName !== '#text') { acc.push(child); descendants(child, acc); }
  }
  return acc;
}

class MiniElement {
  constructor(tag) {
    this.tagName = tag.toUpperCase();
    // A form control's value reads as '' until set, like the real one —
    // code under test calls `.value.trim()` on a fresh input.
    if (['INPUT', 'SELECT', 'TEXTAREA'].includes(this.tagName)) this.value = '';
    this.children = [];
    this.parentNode = null;
    this.attributes = {};
    // A plain bag, plus the CSS-variable methods the editor uses on
    // `documentElement`. They are non-enumerable so `style` still reads as
    // "just the properties that were set".
    this.style = {};
    Object.defineProperty(this.style, 'getPropertyValue',
      {value: (key) => this.style[key] || ''});
    Object.defineProperty(this.style, 'setProperty',
      { value(k, v) { this[k] = v; }, enumerable: false });
    Object.defineProperty(this.style, 'removeProperty',
      { value(k) { delete this[k]; }, enumerable: false });
    this.listeners = {};
    // Reflected onto data-* attributes, like the real one — so `[data-x]`
    // selectors see what code wrote through `el.dataset.x`.
    const kebab = (k) => 'data-' + String(k).replace(/[A-Z]/g, (c) => '-' + c.toLowerCase());
    this.dataset = new Proxy({}, {
      get: (_t, k) => (typeof k === 'string' ? (this.getAttribute(kebab(k)) ?? undefined) : undefined),
      set: (_t, k, v) => { this.setAttribute(kebab(k), v); return true; },
      deleteProperty: (_t, k) => { this.removeAttribute(kebab(k)); return true; },
      has: (_t, k) => this.getAttribute(kebab(k)) !== null,
    });
    this._className = '';
    this._text = '';
    const self = this;
    this.classList = {
      add(...names) {
        const have = new Set(self._classes());
        for (const n of names) have.add(n);
        self._className = Array.from(have).join(' ');
      },
      remove(...names) {
        const drop = new Set(names);
        self._className = self._classes().filter((c) => !drop.has(c)).join(' ');
      },
      contains(name) { return self._classes().includes(name); },
      // Real `toggle` semantics incl. the second argument: `toggle(c, cond)`
      // is how the editor's popovers set a class FROM a boolean, and a stub
      // without it turns that into a TypeError halfway through a render.
      toggle(name, force) {
        const on = force === undefined ? !self._classes().includes(name) : !!force;
        if (on) this.add(name); else this.remove(name);
        return on;
      },
    };
  }

  _classes() {
    return String(this._className || '').split(/\s+/).filter(Boolean);
  }

  get className() { return this._className; }

  set className(v) { this._className = v == null ? '' : String(v); }

  // Reflected, like the real thing: code that sets `el.id = 'x'` must be
  // findable by `#x` and by `getElementById`.
  get id() { return this.getAttribute('id') || ''; }

  set id(v) { this.setAttribute('id', v); }

  get textContent() {
    if (this.children.length === 0) return this._text;
    return this.children.map((c) => c.textContent).join('');
  }

  set textContent(v) {
    // The dropped children are detached for real (isConnected goes false).
    for (const c of this.children) c.parentNode = null;
    this.children = [];
    this._text = v == null ? '' : String(v);
  }

  // Real-DOM semantics: appending a node that already has a parent MOVES
  // it (the old parent loses it), and appending a fragment moves the
  // fragment's children in. Code under test that stashes/restores form
  // controls (the raw-value toggle) relies on both.
  appendChild(child) {
    if (child.tagName === '#FRAGMENT') {
      for (const c of [...child.children]) this.appendChild(c);
      return child;
    }
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    this.children.push(child);
    return child;
  }

  removeChild(child) {
    const i = this.children.indexOf(child);
    if (i >= 0) { this.children.splice(i, 1); child.parentNode = null; }
    return child;
  }

  // Detach from the parent — the singleton-popover teardown gesture.
  remove() {
    if (this.parentNode) this.parentNode.removeChild(this);
  }

  // Same contract as the real one: drop every child, adopt the given
  // nodes (used by popovers that re-render in place).
  replaceChildren(...nodes) {
    for (const c of [...this.children]) this.removeChild(c);
    for (const n of nodes) this.appendChild(n);
  }

  insertBefore(child, ref) {
    if (ref == null) return this.appendChild(child);
    this.appendChild(child);
    this.children.pop();
    const i = this.children.indexOf(ref);
    this.children.splice(i < 0 ? this.children.length : i, 0, child);
    return child;
  }

  get firstChild() { return this.children[0] || null; }

  // Attached under a document's body (createDocument marks it).
  get isConnected() {
    let node = this;
    while (node.parentNode) node = node.parentNode;
    return !!node._isDocumentRoot;
  }

  setAttribute(k, v) { this.attributes[k] = String(v); }

  getAttribute(k) {
    return Object.prototype.hasOwnProperty.call(this.attributes, k)
      ? this.attributes[k] : null;
  }

  removeAttribute(k) { delete this.attributes[k]; }

  hasAttribute(k) { return Object.hasOwn(this.attributes, k); }

  toggleAttribute(k, force) {
    const present = this.hasAttribute(k);
    const enabled = force === undefined ? !present : Boolean(force);
    if (!enabled) this.removeAttribute(k);
    else if (!present) this.setAttribute(k, '');
    return enabled;
  }

  // `hidden` is a reflected property in the real DOM: setting it must make
  // `[hidden]` match, which is exactly what the form collector relies on to
  // skip inactive union branches.
  get hidden() { return this.getAttribute('hidden') !== null; }

  set hidden(v) {
    if (v) this.setAttribute('hidden', '');
    else this.removeAttribute('hidden');
  }

  closest(selector) {
    const parts = String(selector).trim().split(/\s+/).map(parseSimple);
    if (parts.length !== 1) {
      throw new Error('mini-dom: closest() takes one selector fragment');
    }
    let node = this;
    while (node) {
      if (node instanceof MiniElement && matches(node, parts[0])) return node;
      node = node.parentNode;
    }
    return null;
  }

  contains(other) {
    let node = other;
    while (node) {
      if (node === this) return true;
      node = node.parentNode;
    }
    return false;
  }

  addEventListener(type, fn) {
    (this.listeners[type] = this.listeners[type] || []).push(fn);
  }

  dispatch(type, event) {
    const e = Object.assign({ type, preventDefault() {}, stopPropagation() {} },
                            event || {});
    for (const fn of this.listeners[type] || []) fn(e);
    return e;
  }

  // Enough of dispatchEvent for code that fires a synthetic event at the
  // node holding the listener (no bubbling — same scope as dispatch).
  dispatchEvent(e) { return this.dispatch(e.type, e); }

  click() { return this.dispatch('click'); }

  // `.a .b` — descendant combinator; each fragment is `tag.a.b`.
  querySelectorAll(selector) {
    if (String(selector).includes(',')) {
      const hits = new Set();
      for (const one of String(selector).split(',')) {
        for (const n of this.querySelectorAll(one)) hits.add(n);
      }
      return descendants(this, []).filter((n) => hits.has(n));
    }
    const parts = String(selector).trim().split(/\s+/).map(parseSimple);
    let scope = [this];
    for (const part of parts) {
      const next = [];
      const seen = new Set();
      for (const node of scope) {
        for (const cand of descendants(node, [])) {
          if (matches(cand, part) && !seen.has(cand)) { seen.add(cand); next.push(cand); }
        }
      }
      scope = next;
    }
    return scope;
  }

  querySelector(selector) {
    return this.querySelectorAll(selector)[0] || null;
  }
}

class MiniText {
  constructor(text) {
    this.tagName = '#text';
    this.textContent = text == null ? '' : String(text);
    this.children = [];
  }
}

function createDocument() {
  const body = new MiniElement('body');
  body._isDocumentRoot = true;
  // Document-level listeners: modules that arm a global key handler (the tour
  // does) must be able to add and REMOVE one without blowing up.
  const listeners = {};
  return {
    body,
    addEventListener(type, fn) { (listeners[type] = listeners[type] || []).push(fn); },
    removeEventListener(type, fn) {
      listeners[type] = (listeners[type] || []).filter((f) => f !== fn);
    },
    dispatch(type, event) {
      const e = Object.assign({ type, preventDefault() {}, stopPropagation() {} },
                              event || {});
      for (const fn of [...(listeners[type] || [])]) fn(e);
      return e;
    },
    documentElement: new MiniElement('html'),
    createElement: (tag) => new MiniElement(tag),
    // Namespace ignored: nothing under test branches on it, and an SVG node
    // the code only appends to and sets attributes on behaves like any other.
    createElementNS: (_ns, tag) => new MiniElement(tag),
    createTextNode: (t) => new MiniText(t),
    createDocumentFragment: () => new MiniElement('#fragment'),
    // Document-level selectors delegate to the body: `#x b` and
    // `.gd-ctx-k` style lookups a module does at load time.
    querySelector(sel) { return body.querySelector(sel); },
    querySelectorAll(sel) { return body.querySelectorAll(sel); },
    readyState: 'complete',
    // Enough of getElementById for modules that sync a chip by id —
    // walks the body tree.
    getElementById(id) {
      const stack = [body];
      while (stack.length) {
        const el = stack.pop();
        if (el.getAttribute && el.getAttribute('id') === id) return el;
        for (const c of (el.children || [])) {
          if (c.tagName !== undefined) stack.push(c);
        }
      }
      return null;
    },
  };
}

module.exports = { createDocument, MiniElement, MiniText };
