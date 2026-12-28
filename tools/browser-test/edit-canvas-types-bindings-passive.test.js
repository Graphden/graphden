// Actual Chromium renderer/CSS and native factories. Stored authorization and
// preview/apply/restore are exercised separately against the isolated server.
const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require('playwright');
const source = process.env.GRAPHDEN_CANVAS_SOURCE_ROOT || path.join(__dirname, '../..');
// These theme tokens are opaque sRGB colors in Chromium.
function luminance(color) {
  assert.match(color, /^rgb\(\d+, \d+, \d+\)$/);
  const [r, g, b] = color.match(/\d+/g).map(channel => {
    const n = Number(channel) / 255;
    return n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

(async () => {
  const browser = await chromium.launch({headless: true});
  const page = await browser.newPage({hasTouch: !!process.env.GRAPHDEN_VIEWPORT,
    viewport: process.env.GRAPHDEN_VIEWPORT ? {width: 390, height: 844} : {width: 1280, height: 720}});
  const errors = [];
  page.on('pageerror', error => errors.push(error.stack || error.message));
  try {
    await page.setContent('<main id="canvas" style="width:300px;padding:20px"></main>');
    await page.addStyleTag({path: path.join(source, 'resources/packages/app/editor/editor-styles.css')});
    for (const file of ['web/vendor/preact.min.js', 'web/runtime/graphden-popover.js',
      'app/ui-preview/browser-runtime.js',
      'app/ui-preview/graph-styles.js', 'app/ui-preview/graph-renderer.js', 'app/ui-preview/builtin-plans.js']) {
      await page.addScriptTag({path: path.join(source, 'resources/packages', file)});
    }
    await page.evaluate(() => {
      window.fixture = {failures: [], selected: {}, saves: [], moves: 0};
      fixture.check = (value, message) => { if (!value) throw new Error(message); };
      fixture.control = element => {
        const r = element.getBoundingClientRect(), s = getComputedStyle(element);
        const mark = element.querySelector('[class$="control-mark"]');
        const m = mark.getBoundingClientRect(), ms = getComputedStyle(mark);
        const hit = document.elementFromPoint(m.x + m.width / 2, m.y + m.height / 2);
        return {minimum: r.width + .5 >= parseFloat(s.minWidth) && r.height + .5 >= parseFloat(s.minHeight),
          hit: hit === element || element.contains(hit), unscoped: !mark.closest('[data-gd-ui-style]'),
          visible: m.width > 0 && m.height > 0 && ms.display !== 'none' && Number(ms.opacity) > 0,
          bounds: [r.x,r.y,r.width,r.height], min: [s.minWidth,s.minHeight]};
      };
      window.gdPrefOwner = 'structure-owner'; window.gdPrefsReady = true;
      window.graphdenCurrentOrg = 'structure-org'; window.getCurrentBranchName = () => 'main';
      window.isAuthenticated = () => true; window.graphdenIsFnOwned = () => true;
      window.gdUIComponentFailed = identity => fixture.failures.push(identity);
      window.gdLoadUIComponentRuntime = async identity => fixture.selected[identity] || null;
      window.installTabTrap = () => {};
      window.graph = {nodes: new Map()};
      window.reflowFromMeasuredHeights = () => false;
      window.updateOverlayPositions = () => {};
      window.implementationFnIds = new Set(['fn']);
      window.lookups = {fnMap: new Map([['fn', {id: 'fn', name: 'child'}]]), fnByName: new Map(),
        bindingByFnSlot: new Map(),
        slotMap: new Map([['slot', {required: false}]]), slotOwnerById: new Map([['slot', 'other']])};
      window.richTypes = {tree: {return: ['list', 'tree']}};
      window.writeBindingFields = async (arg, fields) => { fixture.saves.push({arg, fields}); return {ok: true}; };
      fixture.tightens = [];
      window.API = {api_bindings_binding_id_tighten_fn_effects: id => '/native-tighten/' + id};
      window.authFetch = async (url, options) => {
        fixture.tightens.push({url, body: JSON.parse(options.body)});
        if (fixture.failTighten) {
          fixture.failTighten = false;
          return {ok: false, status: 422, text: async () => '<p class="error">Native test refusal</p>'};
        }
        return {ok: true};
      };
      window.initGraph = () => {};
      window.loadGraphData = () => {};
      window.slotRichType = () => ['list', 'text'];
      fixture.arg = {'fn-id': 'fn', 'slot-id': 'slot', name: 'items'};
      fixture.record = value => Array.isArray(value) ? value.map(fixture.record)
        : value && Object.getPrototypeOf(value) === Object.prototype
          ? new Map(Object.entries(value).map(([key, item]) => [GraphdenBrowser.keyword(key), fixture.record(item)])) : value;
      fixture.outputRuntime = output => ({run(entry, supplied, budget) {
        if (entry === 'initial') return fixture.builtin.run(entry, supplied, budget);
        return fixture.record(output);
      }});
    });
    for (const file of ['editor-passive-canvas.js', 'editor-canvas-values-graph.js',
      'editor-canvas-type-structure-graph.js', 'editor-canvas-bindings-graph.js',
      'editor-data.js', 'editor-literal-types.js', 'editor-type-format.js', 'editor-type-expand-render.js',
      'editor-overlay-type-expand.js', 'editor-edit-modes.js', 'editor-overlay-seal.js', 'editor-overlay-arg.js',
      'editor-mismatch-explainer.js', 'editor-provenance-popover.js', 'editor-overlay-strips.js']) {
      await page.addScriptTag({path: path.join(source, 'resources/packages/app/editor', file)});
    }
    await page.evaluate(() => {
      window.writeBindingFields = async (arg, fields) => { fixture.saves.push({arg, fields}); return {ok: true}; };
      fixture.builtin = GraphdenBrowser.createRuntime(GraphdenBuiltinPlans.plans.canvasTypeStructure, {operationLimit: 150000});
      const canvas = document.getElementById('canvas');
      const row = buildInlineTypeRow('record', {nested: ['list', 'text']}, 'root');
      const readonly = buildInlineTypeRow('leaf', 'text', 'readonly').querySelector('.type-inline-chip');
      fixture.check(!readonly.hasAttribute('role') && !readonly.hasAttribute('aria-label'),
        'readonly type text has no prohibited accessible-name override');
      canvas.appendChild(row); fixture.row = row; fixture.chip = row.querySelector('.type-inline-chip');
      fixture.badge = createSealBadge(fixture.arg, {isSequenceAnchor: true}); canvas.appendChild(fixture.badge);
      fixture.chip.click();
      fixture.check(fixture.row.querySelectorAll('.type-inline-child .gd-canvas-body-host').length > 0, 'actual nested expansion creates passive owners');
      fixture.chip.click();
      fixture.check(!fixture.row.querySelector('.type-inline-child .gd-canvas-body-host'), 'collapse removes nested bodies');
      fixture.check(fixture.chip.getAttribute('aria-expanded') === 'false', 'native expanded state preserved');
      fixture.canonical = compactTypeAsValue(['list', 'text']);
      fixture.chip.focus();
      fixture.identity = fixture.chip;
      fixture.chip.dataset.inlineAnchor = 'top';
      fixture.formats = 0; const format = gdCanvasTypeStructureGraph.format;
      gdCanvasTypeStructureGraph.format = (...args) => { fixture.formats++; return format(...args); };
      fixture.openTop = () => {
        fixture.top = ensureInlineHost('top'); expandedTypePaths.add('top');
        renderInlineExpansionInto(fixture.top, ['fn', {request: 'text'}, 'text', 'any'], 'top',
          {editable: true, bindingId: 'binding', onEdit: () => fixture.moves++});
        positionInlineHost(fixture.top, fixture.chip);
      };
      fixture.zoom = 1; window.gv = {ready: () => true, zoom: () => fixture.zoom, onViewportChange(callback) { fixture.viewportChanged = callback; }};

      for (const name of ['delivery', 'address']) {
        lookups.fnMap.set(name, {id: name, name, role: 'record'});
      }
      richTypes.delivery = {return: {recipient: 'address', sender: 'address'}, 'type-row?': true};
      richTypes.address = {return: {street: 'text', line2: 'text'}, 'type-row?': true};
      lookups.fnSlotsByFn = new Map([
        ['delivery', [{'slot-id': 'sender'}, {'slot-id': 'recipient'}]],
        ['address', [{'slot-id': 'line2'}, {'slot-id': 'street'}]],
      ]);
      for (const [name, type, required] of [['shipping', 'delivery', true], ['sender', 'address', true],
        ['recipient', 'address', true], ['street', 'text', true], ['line2', 'text', false]]) {
        lookups.slotMap.set(name, {id: name, name, 'type-fn-id': type, required});
      }
      const arg = {'fn-id': 'fn', 'slot-id': 'shipping', name: 'shipping', type: 'delivery'};
      const chip = createTypeChip(arg, {readOnly: true, owner: canvas});
      canvas.appendChild(chip);
      attachArgChipExpand(chip, arg, 'shipping', {editable: false});
    });
    const argChip = page.locator('[data-inline-anchor="shipping/arg-chip"]');
    await argChip.press('Enter');
    const argPanel = page.getByRole('group', {name: 'Fields of shipping'});
    assert.equal(await argChip.getAttribute('aria-controls'), await argPanel.getAttribute('id'));
    assert.equal(await argPanel.evaluate(el => el === document.activeElement), true);
    assert.deepEqual(await argPanel.locator('.type-inline-label').allTextContents(), ['sender', 'recipient']);
    const sender = argPanel.getByRole('button', {name: /^sender — Type:/});
    const recipient = argPanel.getByRole('button', {name: /^recipient — Type:/});
    await page.keyboard.press('Tab');
    assert.equal(await argPanel.locator('.type-inline-header-provenance').evaluate(el => el === document.activeElement), true);
    await page.keyboard.press('Tab');
    assert.equal(await sender.evaluate(el => el === document.activeElement), true);
    await page.keyboard.press('Space');
    assert.equal(await sender.getAttribute('aria-expanded'), 'true');
    assert.equal(await recipient.getAttribute('aria-expanded'), 'false');
    const senderFields = argPanel.locator('[id=' + JSON.stringify(await sender.getAttribute('aria-controls')) + ']');
    assert.deepEqual(await senderFields.locator('.type-inline-label').allTextContents(), ['line2 (optional)', 'street']);
    await recipient.click();
    assert.equal(await recipient.getAttribute('aria-expanded'), 'true');
    assert.notEqual(await recipient.getAttribute('aria-controls'), await sender.getAttribute('aria-controls'));
    assert.match(await argPanel.ariaSnapshot(), /button "sender — Type: .*" \[expanded\]/);
    await page.keyboard.press('Escape');
    assert.equal(await argPanel.isVisible(), false);
    assert.equal(await argChip.evaluate(el => el === document.activeElement), true);
    assert.equal(await argChip.getAttribute('aria-expanded'), 'false');
    console.log('PASS argument record order, distinct nested disclosures, optional field and keyboard focus');
    await page.evaluate(() => {
      const canvas = document.getElementById('canvas');
      fixture.structuredInput = {status: 'available', kind: 'input-record', fields: [
        {name: 'sender', kind: 'input-field', required: true,
          fields: [{name: 'city', kind: 'input-field', required: true, type: 'text'}]},
        {name: 'recipient', kind: 'reference-inputs',
          fields: [{name: 'email', kind: 'input-field', required: false, type: 'text'}]},
      ]};
      window.gdStructuredInputFor = fnId => fnId === 'structured' ? fixture.structuredInput : null;
      appendStructuredInputStrip(canvas, 'structured');
      appendStructuredInputStrip(canvas, 'legacy');
    });
    const remaining = page.getByRole('button', {name: 'Remaining inputs', exact: true});
    assert.equal(await remaining.count(), 1);
    await remaining.press('Enter');
    const projected = page.getByRole('group', {name: 'Remaining inputs'});
    const resultInputs = projected.getByRole('button', {name: /recipient — Type: Reference inputs/});
    await resultInputs.press('Enter');
    assert.deepEqual(await projected.locator('.type-inline-label').allTextContents(), ['sender', 'recipient', 'email (optional)']);
    assert.equal(await projected.getByRole('button', {name: /bind|change type/i}).count(), 0);
    await page.keyboard.press('Escape');
    await page.evaluate(() => { fixture.structuredInput = null; });
    await remaining.press('Enter');
    assert.equal(await projected.isVisible(), false);
    console.log('PASS authorized graph card renders read-only residual input and fences stale disclosures');
    const exposed = await page.evaluate(input => {
      const host = document.createElement('div');
      document.getElementById('canvas').appendChild(host);
      fixture.structuredInput = input;
      window.gdMountInspectorInputs(host, 'structured');
      const labels = Array.from(host.querySelectorAll('.type-inline-label'), el => el.textContent);
      const actions = [];
      const open = window.openStructuredInputPopover;
      window.openStructuredInputPopover = (_button, _target, action, field) => actions.push([action, field.path]);
      try {
        host.querySelector('[aria-label="Bind nickname"]').click();
        host.querySelector('[aria-label="Rename nickname"]').click();
      } finally {
        window.openStructuredInputPopover = open;
        fixture.structuredInput = null;
        disposeInlineTypeBodies(host);
        host.remove();
      }
      return {labels, actions};
    }, {status: 'available', kind: 'input-record', fields: ['before', 'nickname', 'after'].map(name => ({
      name, kind: 'input-field', type: 'text', required: true, 'bind-path': [name], 'rename-path': [name],
    }))});
    assert.deepEqual(exposed.labels, ['before', 'nickname', 'after']);
    assert.deepEqual(exposed.actions, [['bind', ['nickname']], ['rename', ['nickname']]]);
    console.log('PASS inspector preserves exported field order and addresses both actions by public name');
    await page.evaluate(() => {
      fixture.structuredInput = {status: 'unavailable', 'direct-inputs': [
        {label: 'handler', kind: 'ref', 'bind-path': ['handler']}, {label: 'port', kind: 'value'},
      ]};
      appendStructuredInputStrip(document.getElementById('canvas'), 'structured');
    });
    const directName = 'Direct inputs (read-only)';
    const directButton = page.getByRole('button', {name: directName});
    for (const focused of [false, true]) {
      if (focused) await directButton.focus();
      for (const dark of [true, false]) {
        const {color, backgroundColor} = await directButton.evaluate((button, dark) => {
          document.body.classList.toggle('theme-dark', dark);
          const {color, backgroundColor} = getComputedStyle(button);
          return {color, backgroundColor};
        }, dark);
        const ink = luminance(color), panel = luminance(backgroundColor);
        const ratio = (Math.max(ink, panel) + 0.05) / (Math.min(ink, panel) + 0.05);
        assert(ratio >= 4.5, 'Input label contrast ' + ratio + ' for ' + color + ' on ' + backgroundColor);
      }
    }
    await directButton.press('Enter');
    const directPanel = page.getByRole('group', {name: directName});
    assert.deepEqual(await directPanel.locator('.type-inline-label').allTextContents(), ['handler', 'port']);
    assert.match(await directPanel.innerText(), /Function reference/);
    assert.match(await directPanel.innerText(), /Bound value/);
    assert.equal(await directPanel.getByRole('button').count(), 0);
    await page.keyboard.press('Escape');
    await page.evaluate(() => {
      lookups.fnMap.set('structured', {id: 'structured', name: 'child'});
      lookups.fnMap.set('parent', {id: 'parent', name: 'parent'});
      fixture.structuredInput = {status: 'unavailable', 'declared-fields': [
        {name: 'value', type: ['fn', {arg: 'T0'}, 'T1'], 'bind-path': ['value'], 'rename-path': ['value'],
          'type-origin': {'parent-id': 'parent', type: 'any'}},
      ]};
      appendStructuredInputStrip(document.getElementById('canvas'), 'structured');
    });
    const declaredName = 'Declared inputs (read-only)';
    await page.getByRole('button', {name: declaredName}).press('Enter');
    const declaredPanel = page.getByRole('group', {name: declaredName});
    assert.deepEqual(await declaredPanel.locator('.type-inline-label').allTextContents(), ['value']);
    await declaredPanel.getByRole('button', {name: /value — Type/}).press('Enter');
    assert.match(await declaredPanel.innerText(), /T0/);
    assert.equal(await declaredPanel.getByRole('button', {name: /Bind|Rename/}).count(), 0);
    const origin = declaredPanel.locator('.arg-type-provenance');
    await origin.press('Enter');
    const narrowing = page.getByRole('dialog', {name: 'Type narrowing'});
    assert.match(await narrowing.innerText(), /child/);
    assert.equal(await narrowing.locator('a').getAttribute('data-fn-id'), 'parent');
    await narrowing.getByRole('button', {name: 'Close'}).press('Enter');
    await page.keyboard.press('Escape');
    await page.evaluate(() => {
      const strip = document.createElement('div');
      document.getElementById('canvas').appendChild(strip);
      const returnRule = {owner: 'make-record', result: {count: 'int'}, inputs: [{name: 'count', type: 'int'}]};
      fixture.structuredInput = {status: 'available', 'return-rule': returnRule};
      appendRuleProvenanceButton(strip, {cardFnEntity: lookups.fnMap.get('structured'), returnRule, stripFacts: {}});
    });
    const trigger = page.locator('.return-type-strip-provenance');
    await trigger.press('Enter');
    const rule = page.getByRole('dialog', {name: 'Type rule'});
    assert.match(await rule.innerText(), /make-record/);
    assert.match(await rule.locator('.type-inline-resolution-row').innerText(), /count.*int/);
    await page.keyboard.press('Escape');
    await page.evaluate(() => { fixture.structuredInput = null; });
    await trigger.press('Enter');
    assert.equal(await rule.count(), 0);
    console.log('PASS direct inputs remain readable without offering edits on an unavailable contract');
    await page.evaluate(() => {
      fixture.structuredInput = {status: 'available', fields: [], 'bound-fields': [
        {path: ['profile', 'name'], type: 'text', 'edit-value': 'private', 'binding-id': 'discard'},
      ]};
      const canvas = document.getElementById('canvas');
      const host = document.createElement('div');
      host.id = 'readonly-bound-card';
      canvas.appendChild(host);
      appendStructuredInputStrip(host, 'structured');
    });
    const readOnlyCard = page.locator('#readonly-bound-card');
    await readOnlyCard.getByRole('button', {name: 'Structured inputs'}).press('Enter');
    const readOnlyPanel = page.getByRole('group', {name: 'Bound inputs', exact: true});
    assert.deepEqual(await readOnlyPanel.locator('.type-inline-label').allTextContents(), ['profile.name']);
    assert.doesNotMatch(await readOnlyPanel.innerText(), /private|discard/);
    assert.equal(await readOnlyPanel.getByRole('button').count(), 0);
    await page.keyboard.press('Escape');
    await readOnlyCard.evaluate(el => el.remove());
    console.log('PASS read-only checked paths survive a fully bound input without edit controls');
    await page.addScriptTag({path: path.join(source, 'resources/packages/web/runtime/graphden-forms.js')});
    for (const file of ['editor-execute-inputs.js', 'editor-edit-structured-input.js']) {
      await page.addScriptTag({path: path.join(source, 'resources/packages/app/editor', file)});
    }
    await page.evaluate(() => {
      const bound = (name, value, type = 'text') => ({
        path: ['profile', name], type, 'binding-id': name, 'version-id': 'v1', 'edit-value': value,
      });
      fixture.structuredInput = {status: 'available', fields: [], occupied: [
        bound('name', '<b>Alex</b>'),
        bound('active', false, 'bool'),
        bound('count', 0, 'int'),
        bound('note', null),
        {...bound('tags', ['vector', [['string', 'hidden']]]), 'edit-value-format': 'tagged'},
        {...bound('role', ['keyword', 'team', 'lead']), 'edit-value-format': 'tagged'},
        {...bound('city'), 'edit-ref': {name: 'home-city'}},
        {...bound('contact', 'private'), 'has-scoped-bindings': true},
      ]};
      appendStructuredInputStrip(document.getElementById('canvas'), 'structured');
    });
    const disclosure = page.getByRole('button', {name: 'Structured inputs', exact: true});
    await disclosure.press('Enter');
    const boundGroup = page.getByRole('group', {name: 'Bound inputs', exact: true});
    assert.deepEqual(await boundGroup.locator('.structured-bound-value').allTextContents(), [
      '"<b>Alex</b>"', 'false', '0', 'null', '1 item', ':team/lead', 'Function · home-city', 'Has configured inputs',
    ]);
    assert.equal(await boundGroup.locator('b').count(), 0);
    assert.equal(await boundGroup.getByRole('button', {name: 'Edit profile.contact'}).count(), 0);
    assert.equal(await boundGroup.getByRole('button', {name: 'Edit profile.active'}).count(), 1);
    await page.keyboard.press('Escape');
    const inspector = await page.evaluate(() => {
      const host = document.createElement('div');
      document.getElementById('canvas').appendChild(host);
      const unselected = window.gdMountInspectorInputs(host, 'other');
      const mounted = window.gdMountInspectorInputs(host, 'structured');
      const edit = host.querySelector('[aria-label="Edit profile.active"]');
      const actions = [];
      const open = window.openStructuredInputPopover;
      window.openStructuredInputPopover = (_button, _target, action, field) => actions.push([action, field.path]);
      edit.click();
      fixture.structuredInput = null;
      edit.click();
      disposeInlineTypeBodies(host);
      host.remove();
      window.openStructuredInputPopover = open;
      return {unselected, mounted, actions};
    });
    assert.deepEqual(inspector, {unselected: false, mounted: true, actions: [['edit', ['profile', 'active']]]});
    await page.evaluate(() => {
      const field = {path: ['profile', 'active'], type: 'bool', 'binding-id': 'active', 'version-id': 'v1', 'edit-value': false};
      const mount = () => {
        const host = document.createElement('div');
        document.getElementById('canvas').appendChild(host);
        window.gdMountInspectorInputs(host, 'structured');
        return host;
      };
      fixture.structuredInput = {status: 'available', fields: [], occupied: [field]};
      let panel = mount();
      fixture.showRecord = record => {
        disposeInlineTypeBodies(panel);
        panel.remove();
        Object.assign(field, record);
        fixture.structuredInput = {status: 'available', fields: [], occupied: [field]};
        panel = mount();
      };
      fixture.restorePanel = {authFetch, loadGraphData, API};
      window.API = {api_structured_input_preview: '/preview', api_structured_input_apply: '/apply'};
      window.authFetch = async (url, options) => {
        const command = JSON.parse(options.body);
        if (url === '/preview') return Response.json({
          ok: true, 'expected-state': 'saved', 'expected-version': fixture.structuredInput.occupied[0]['version-id'],
        });
        fixture.updated = command;
        return Response.json({ok: true});
      };
      window.loadGraphData = async ({keepExpandedTypePath}) => {
        fixture.kept = keepExpandedTypePath;
        disposeInlineTypeBodies(panel);
        panel.remove();
        fixture.structuredInput = fixture.updated.action === 'remove'
          ? {status: 'available', fields: [{name: 'active', type: 'bool', path: ['active']}]}
          : {status: 'available', fields: [], occupied: [
            {...field, 'edit-value': fixture.updated.value, 'version-id': 'v2'},
          ]};
        if (fixture.updated.action === 'edit' && !fixture.finishRefresh) {
          // A concurrent graph refresh can still own the inspector after the
          // edit's own load resolves. Keep controls inert until both finish.
          let ready = false;
          const pending = new Promise(resolve => {
            fixture.finishRefresh = () => {
              // A newer subtree can replace the descriptor after the panel mounted.
              fixture.structuredInput = structuredClone(fixture.structuredInput);
              fixture.structuredInput.occupied[0]['version-id'] = 'v3';
              ready = true;
              panel.inert = false;
              resolve();
            };
          });
          window.gdGraphEditsReady = () => ready;
          window.gdWaitForGraphReady = () => pending;
          panel = mount();
          panel.inert = true;
          return;
        }
        panel = mount();
      };
    });
    const panel = page.locator('[data-inspector-inputs="structured"]');
    const active = panel.getByRole('button', {name: 'Edit profile.active', exact: true});
    await active.press('Enter');
    // A changed accessible caption must not change the identity of the action.
    await active.evaluate(button => button.setAttribute('aria-label', 'Editing profile.active'));
    const editing = page.getByRole('dialog', {name: 'Edit profile.active', exact: true});
    await editing.getByRole('combobox').selectOption('true');
    await editing.getByRole('button', {name: 'Save', exact: true}).press('Enter');
    await editing.waitFor({state: 'hidden', timeout: 5000});
    assert.equal(await page.evaluate(() => fixture.kept), 'structured/inspector-input');
    assert.equal(await active.isDisabled(), true);
    await page.evaluate(() => fixture.finishRefresh());
    assert.equal(await active.evaluate(button => button === document.activeElement), true);
    await page.evaluate(() => {
      delete window.gdGraphEditsReady;
      delete window.gdWaitForGraphReady;
    });
    assert.equal(await panel.locator('.structured-bound-value').textContent(), 'true');
    await panel.getByRole('button', {name: 'Remove profile.active', exact: true}).press('Enter');
    const removing = page.getByRole('dialog', {name: 'Remove profile.active', exact: true});
    await removing.getByRole('button', {name: 'Remove', exact: true}).press('Enter');
    await removing.waitFor({state: 'hidden', timeout: 5000});
    assert.equal(await panel.evaluate(group => group === document.activeElement), true);
    assert.equal(await page.evaluate(() => fixture.updated['expected-version']), 'v3');
    const id = '6a028374-0382-44f7-90fd-837a5635b820';
    await page.evaluate(id => fixture.showRecord({
      path: ['profile', 'row'], type: {id: 'uuid', headers: ['map', 'text', 'text']},
      'edit-value-format': 'tagged', 'edit-value': ['map', [
        [['keyword', null, 'id'], ['uuid', id]],
        [['keyword', null, 'headers'], ['map', [[['string', 'Content-Type'], ['string', 'text/plain']]]]],
      ]],
    }), id);
    const editRow = panel.getByRole('button', {name: 'Edit profile.row', exact: true});
    await editRow.press('Enter');
    const rowEditor = page.getByRole('dialog', {name: 'Edit profile.row', exact: true});
    const draft = rowEditor.getByRole('textbox');
    assert.deepEqual(JSON.parse(await draft.inputValue()), {id, headers: {'Content-Type': 'text/plain'}});
    const duplicate = String.raw`{"id":"${id}","headers":{"x":"first","\u0078":"second"}}`;
    await draft.fill(duplicate);
    await rowEditor.getByRole('button', {name: 'Save', exact: true}).press('Enter');
    await rowEditor.getByText(/Duplicate JSON property/).waitFor({timeout: 3000});
    assert.equal(await draft.inputValue(), duplicate);
    assert.equal(await page.evaluate(() => fixture.updated['expected-version']), 'v3');
    const changed = {id, headers: {'Content-Type': 'application/json'}};
    await draft.fill(JSON.stringify(changed));
    await rowEditor.getByRole('button', {name: 'Save', exact: true}).press('Enter');
    await rowEditor.waitFor({state: 'hidden', timeout: 5000});
    assert.equal(await page.evaluate(() => fixture.updated['value-format']), 'tagged');
    await editRow.press('Enter');
    assert.deepEqual(JSON.parse(await draft.inputValue()), changed);
    await page.keyboard.press('Escape');
    const runRecord = await page.evaluate(() => {
      const host = document.createElement('div');
      const leaf = structuredRunLeaf({...fixture.structuredInput.occupied[0], name: 'row', 'tagged-map-input?': true}, host, ['row']);
      const input = host.querySelector('textarea');
      const format = host.querySelector('select');
      leaf.fill(true, fixture.updated.value)();
      const restored = {value: JSON.parse(input.value), format: format.value};
      input.value = '{"id":"bad"}';
      const rejected = leaf.read(true).error;
      input.value = JSON.stringify(restored.value);
      const same = JSON.stringify(leaf.read(true).value) === JSON.stringify(fixture.updated.value);
      const opaque = ['map', [[['string', 'id'], ['string', 'unknown']]]];
      leaf.fill(true, opaque)();
      return {restored, rejected, same, opaque: format.value === 'tagged'
        && JSON.stringify(leaf.read(true).value) === JSON.stringify(opaque)};
    });
    assert.deepEqual(runRecord.restored, {value: changed, format: 'json'});
    assert.match(runRecord.rejected, /Field "id".*UUID/);
    assert.equal(runRecord.same, true);
    assert.equal(runRecord.opaque, true);
    console.log('PASS nested UUID and text map keys survive inspector save and reopen');
    await page.evaluate(() => fixture.showRecord({
      path: ['profile', 'tags'], type: ['set', 'keyword'],
      'edit-value-format': 'tagged', 'edit-value': ['set', [['keyword', null, 'old']]],
    }));
    const editTags = panel.getByRole('button', {name: 'Edit profile.tags', exact: true});
    await editTags.press('Enter');
    const tagDialog = page.getByRole('dialog', {name: 'Edit profile.tags', exact: true});
    const tags = tagDialog.getByRole('textbox');
    assert.deepEqual(JSON.parse(await tags.inputValue()), [':old']);
    assert.equal(await tags.getAttribute('placeholder'), '[":id", ":name"]');
    const format = tagDialog.getByRole('combobox', {name: 'Value format for profile.tags'});
    await format.selectOption('tagged');
    assert.equal(await tags.getAttribute('placeholder'), '["set", []]');
    await format.selectOption('');
    await tags.fill('[":a", ":ns/b"]');
    await tagDialog.getByRole('button', {name: 'Save', exact: true}).press('Enter');
    await tagDialog.waitFor({state: 'hidden', timeout: 5000});
    assert.deepEqual(await page.evaluate(() => fixture.updated.value),
      ['set', [['keyword', null, 'a'], ['keyword', 'ns', 'b']]]);
    await editTags.press('Enter');
    assert.deepEqual(JSON.parse(await tags.inputValue()), [':a', ':ns/b']);
    await page.keyboard.press('Escape');
    const repeated = await page.evaluate(() => {
      const host = document.createElement('div');
      const leaf = structuredRunLeaf({name: 'tags', type: ['set', 'keyword'], 'tagged-input-kind': 'set'}, host, ['tags']);
      leaf.fill(true, fixture.updated.value)();
      const area = host.querySelector('textarea');
      const result = {draft: JSON.parse(area.value), value: leaf.read(true).value};
      area.value = '[":a", "a"]';
      return {...result, rejected: leaf.read(true).error};
    });
    assert.deepEqual(repeated.draft, [':a', ':ns/b']);
    assert.deepEqual(repeated.value, await page.evaluate(() => fixture.updated.value));
    assert.match(repeated.rejected, /Item 2.*Duplicate set member/);
    const rows = await page.evaluate(() => {
      const host = document.createElement('div');
      const leaf = structuredRunLeaf({name: 'rows', type: ['list', {id: 'uuid', ratio: 'float'}], 'tagged-input-kind': 'list'}, host, ['rows']);
      const area = host.querySelector('textarea');
      area.value = '[{"id":"1c60852a-f25e-4e50-a599-078ede2f0de3","ratio":-0.125}]';
      const sent = leaf.read(true).value;
      area.value = area.value.replace('-0.125', '1e-500');
      const rejected = leaf.read(true).error;
      area.value = '[{},{"id":"invalid"}]';
      const badField = leaf.read(true).error;
      area.value = '';
      leaf.fill(true, sent)();
      return {sent, rejected, badField, draft: JSON.parse(area.value), repeated: leaf.read(true).value};
    });
    assert.match(rows.rejected, /representable fraction/);
    assert.match(rows.badField, /rows: Item 2.*Field "id".*UUID/);
    assert.deepEqual(rows.draft, [{id: '1c60852a-f25e-4e50-a599-078ede2f0de3', ratio: -0.125}]);
    assert.deepEqual(rows.sent, {'tagged-list': ['vector', [
      ['map', [[['keyword', null, 'id'], ['uuid', rows.draft[0].id]], [['keyword', null, 'ratio'], ['float', '-0.125']]]],
    ]]});
    assert.deepEqual(rows.repeated, rows.sent);
    console.log('PASS Run and Repeat for a list of records with UUIDs and fractions');
    console.log('PASS set edit, reopen, Run and duplicate member validation');
    await panel.evaluate(host => {
      disposeInlineTypeBodies(host);
      host.remove();
      fixture.structuredInput = null;
      Object.assign(window, fixture.restorePanel);
    });
    console.log('PASS inspector edit keeps the opened path and restores keyboard focus after refresh');
    console.log('PASS inspector shares versioned controls and blocks stale input actions');
    console.log('PASS saved input summaries preserve scalar values and conceal scoped arguments');
    for (const [name, declarations] of [['empty', null], ['hidden', {display: 'none'}],
      ['transparent', {opacity: '0'}], ['zero', {display: 'block', width: '0', 'font-size': '0'}],
      ['large', {display: 'block', width: '4096px', padding: '16px', 'font-size': '48px'}]]) {
      await page.evaluate(({name, declarations}) => {
        closeInlineEdit(); fixture.chip.focus(); fixture.before = fixture.failures.length;
        for (const identity of ['canvas-type-structure', 'canvas-bindings']) {
          const className = 'gd-' + identity + '-optional';
          const output = {title: '', tree: name === 'empty' ? null
            : [GraphdenBrowser.keyword('span'), {class: className}, 'personal label'],
            styles: declarations ? [{selector: '& .' + className, declarations}] : []};
          fixture.selected[identity] = fixture.outputRuntime(output);
        }
      }, {name, declarations});
      await page.evaluate(() => Promise.all([gdCanvasTypeStructureGraph.reload(), gdCanvasBindingsGraph.reload()]));
      await page.evaluate(() => {
        fixture.check(fixture.chip === fixture.identity && document.activeElement === fixture.chip, 'runtime swap retains focus');
        fixture.failTighten = true;
        fixture.openTop();
      });
      await page.getByText('Additional constraints', {exact: true}).click();
      await page.evaluate(() => {
        const calls = fixture.formats;
        for (const zoom of [.75, 1.25, 1]) {
          fixture.zoom = zoom; repositionAllInlineHosts();
          const r = fixture.top.getBoundingClientRect();
          fixture.check(r.top >= 7 && r.left >= 7 && r.bottom <= innerHeight - 7 && r.right <= innerWidth - 7,
            'native type popover remains viewport bound at zoom ' + zoom + ': ' + JSON.stringify({top:r.top,left:r.left,bottom:r.bottom,right:r.right,width:r.width,height:r.height,viewport:[innerWidth,innerHeight]}));
        }
        fixture.check(fixture.formats === calls, 'pan/zoom reanchors without formatting');
        const effectInputs = [...fixture.top.querySelectorAll('input[type="checkbox"]')];
        const expectedEffects = ['cross-org', 'db', 'env', 'io', 'network', 'process', 'random', 'raw-sql', 'state', 'time'];
        fixture.check(JSON.stringify(effectInputs.map(input => input.value)) === JSON.stringify(expectedEffects)
          && effectInputs.every(input => input.getAttribute('aria-label') === 'Allow effect ' + input.value),
        'every canonical native effect category remains uniquely available with its accessible label');
        for (const input of effectInputs) {
          input.scrollIntoView({block: 'nearest'});
          const r = input.getBoundingClientRect();
          fixture.check(input.getAttribute('aria-label') && r.width > 0 && r.height > 0
            && document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2) === input,
          'every native effect checkbox retains its scrollable hit target');
        }
        fixture.top.querySelector('input[aria-label="Allow effect db"]').focus();
      });
      await page.locator('.type-inline-host input[aria-label="Allow effect db"]').check();
      await page.evaluate(() => {
        const cb = fixture.top.querySelector('input[aria-label="Allow effect db"]');
        const rect = cb.getBoundingClientRect();
        const target = document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2);
        fixture.check(cb.checked && target === cb && !fixture.top.querySelector('.type-explainer-btn').disabled,
          'native type checkbox hit/state enables original Tighten control');
        const tighten = fixture.top.querySelector('.type-explainer-btn'), tr = tighten.getBoundingClientRect();
        const tightenHit = document.elementFromPoint(tr.x + tr.width / 2, tr.y + tr.height / 2);
        fixture.check(tighten === tightenHit || tighten.contains(tightenHit),
          'Tighten remains visible outside optional scrolling body');
        const button = fixture.top.querySelector('.type-inline-header-edit'), r = button.getBoundingClientRect();
        const hit = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
        fixture.check(button === hit || button.contains(hit), 'Change type remains outside optional scrolling body');
      });
      await page.getByRole('button', {name: 'Tighten', exact: true}).click();
      await page.waitForFunction(() => fixture.top.querySelector('.type-explainer-tighten-err').style.display === 'block');
      await page.evaluate(() => {
        const error = fixture.top.querySelector('.type-explainer-tighten-err'), r = error.getBoundingClientRect();
        const button = fixture.top.querySelector('.type-explainer-btn'), b = button.getBoundingClientRect();
        const hit = document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2);
        fixture.check(error.textContent === 'Native test refusal' && r.top >= 0 && r.bottom <= innerHeight
          && !button.disabled && (hit === button || button.contains(hit)),
        'native refusal remains visible with its retry action outside the optional body');
      });
      await page.getByRole('button', {name: 'Tighten', exact: true}).click();
      await page.evaluate(() => {
        const call = fixture.tightens.at(-1);
        fixture.check(call?.url === '/native-tighten/binding'
          && JSON.stringify(call.body) === JSON.stringify({type: ['fn', {request: 'text'}, 'text', ['db'], 'unknown']})
          && fixture.top.style.display === 'none', 'visible Tighten retains the original native request handler');
        fixture.openTop();
      });
      await page.getByRole('button', {name: 'Change type', exact: true}).click();
      await page.evaluate(() => {
        fixture.check(fixture.moves > 0 && fixture.top.style.display === 'none'
          && !fixture.top.querySelector('[data-gd-ui-style]'), 'native Change type callback retires all type owners: ' + JSON.stringify({moves:fixture.moves,display:fixture.top.style.display,connected:fixture.top.isConnected,scopes:fixture.top.querySelectorAll('[data-gd-ui-style]').length}));
        fixture.chip.focus();
      });
      await page.evaluate(() => {
        fixture.check(fixture.chip === fixture.identity && document.activeElement === fixture.chip, 'runtime swap retains focused control');
        fixture.check(compactTypeAsValue(['list', 'text']) === fixture.canonical, 'display never changes canonical save grammar');
        const validation = validateLiteralAgainstType('0', ['refine', 'int', ['>', 0]]);
        fixture.check(validation.ok === false && validation.message.length > 0, 'empty presentation cannot erase native invalid state');
        fixture.outerControls = [fixture.control(fixture.chip), fixture.control(fixture.badge)];
        fixture.badge.click();
      });
      await page.waitForFunction(() => {
        const dialog = document.querySelector('.arg-value-edit-popover.gd-passive-popover');
        if (!dialog?.style.getPropertyValue('--gd-passive-viewport-height')) return false;
        const r = dialog.getBoundingClientRect();
        return r.top >= 7 && r.bottom <= innerHeight - 7;
      });
      const result = await page.evaluate(() => {
        const dialog = document.querySelector('.arg-value-edit-popover');
        const cb = dialog.querySelector('input[data-seal="terminal"]');
        const row = cb.closest('label');
        const hit = (element, owner = element) => {
          const r = element.getBoundingClientRect();
          const target = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
          return target === owner || owner.contains(target);
        };
        const checkbox = cb.getBoundingClientRect(), rowRect = row.getBoundingClientRect();
        const controls = fixture.outerControls;
        const native = controls.every(row => row.minimum && row.hit && row.unscoped && row.visible);
        const accessible = cb.getAttribute('aria-label') === 'Seal against descendants'
          && fixture.chip.getAttribute('aria-label').includes('Type:');
        const target = rowRect.height + .5 >= parseFloat(getComputedStyle(row).minHeight)
          && checkbox.width > 0 && checkbox.height > 0 && hit(cb);
        cb.focus(); const focused = document.activeElement === cb;
        cb.click(); fixture.check(cb.checked, 'native checkbox handler/state survives optional label');
        const blocked = gdSealBlocksBinder(fixture.arg, {sealedBy: 'ancestor', sealedByName: 'parent'});
        const permission = typeof blocked === 'string' && blocked.length > 0 && gdSealCanEdit('fn');
        const boxes = [...dialog.querySelectorAll('input[type="checkbox"]')].map(el => el.getBoundingClientRect());
        const overlap = boxes.some((a, i) => boxes.slice(i + 1).some(b =>
          Math.min(a.right, b.right) > Math.max(a.left, b.left) && Math.min(a.bottom, b.bottom) > Math.max(a.top, b.top)));
        return {native, controls, accessible, target, focused, permission, overlap,
          accepted: fixture.failures.length === fixture.before, coarse: matchMedia('(pointer: coarse)').matches};
      });
      assert(result.native && result.accessible && result.target && result.focused && result.permission
        && !result.overlap && result.accepted, name + ' native controls ' + JSON.stringify(result));
      await page.evaluate(() => {
        const dialog = document.querySelector('.arg-value-edit-popover');
        const sealInputs = [...dialog.querySelectorAll('input[type="checkbox"]')];
        fixture.check(sealInputs.map(input => input.dataset.seal).join(',') === 'terminal,required', 'all applicable native seal controls remain available');
        for (const input of sealInputs) {
          input.scrollIntoView({block: 'nearest'});
          const r = input.getBoundingClientRect();
          const hit = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
          fixture.check(input.getAttribute('aria-label') && r.width > 0 && r.height > 0
            && hit === input,
          'every seal checkbox retains its native accessible hit target: ' + JSON.stringify({key: input.dataset.seal,
            bounds: [r.x, r.y, r.width, r.height], viewport: [innerWidth, innerHeight], hit: hit?.className,
            scroll: dialog.querySelector('.gd-passive-popover-flow').scrollTop}));
        }
        const buttons = [...dialog.querySelectorAll('button')].filter(el => /^(Save|Cancel)$/.test(el.textContent));
        fixture.check(buttons.length === 2 && buttons.some(el => el.textContent === 'Cancel')
          && buttons.some(el => el.textContent === 'Save'), 'both native seal footer actions remain available');
        for (const button of buttons) {
          const r = button.getBoundingClientRect(), hit = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
          fixture.check(r.top >= 0 && r.bottom <= innerHeight && (hit === button || button.contains(hit)),
            'every native seal footer action stays visible');
        }
      });
      await page.getByRole('button', {name: 'Save', exact: true}).click();
      await page.waitForFunction(() => !document.querySelector('.arg-value-edit-popover'));
      assert.equal(await page.evaluate(() => fixture.saves.at(-1).fields.terminal), 'true');
      console.log('PASS optional ' + name + ' type/binding controls ' + JSON.stringify(result));
    }
    await page.evaluate(() => {
      const toggle = document.createElement('button'); toggle.textContent = 'Expand native type';
      document.getElementById('canvas').appendChild(toggle);
      attachInlineExpand(toggle, {field: ['list', 'text']}, 'escape-proof');
      fixture.toggle = toggle; toggle.click(); fixture.beforeEscape = inlineHostsByPath.get('escape-proof');
      fixture.check(fixture.beforeEscape?.isConnected && toggle.getAttribute('aria-expanded') === 'true', 'actual type trigger opens host');
    });
    await page.keyboard.press('Escape');
    await page.evaluate(() => {
      repositionAllInlineHosts(); window.dispatchEvent(new Event('resize'));
      fixture.check(!fixture.beforeEscape.isConnected && !expandedTypePaths.has('escape-proof')
        && fixture.toggle.getAttribute('aria-expanded') === 'false'
        && fixture.toggle.querySelector('.canvas-type-structure-control-mark').textContent === '▸',
      'Escape fully collapses native path, ARIA and mark before queued geometry');
    });
    await page.waitForFunction(() => !document.querySelector('.type-inline-host'));
    await page.getByRole('button', {name: 'Expand native type', exact: true}).click();
    await page.evaluate(() => {
      const reopened = inlineHostsByPath.get('escape-proof');
      fixture.check(reopened?.isConnected && reopened !== fixture.beforeEscape
        && reopened.querySelector('.gd-canvas-body-host') && fixture.toggle.getAttribute('aria-expanded') === 'true',
      'reopen creates new live bodies rather than reviving a disposed host');
      hideAllInlineHosts();
      fixture.pending = [];
      gdLoadUIComponentRuntime = (identity, _plan, _options, signal) => new Promise(resolve => fixture.pending.push({identity, signal, resolve}));
      fixture.loads = [gdCanvasTypeStructureGraph.reload(), gdCanvasBindingsGraph.reload()];
      fixture.scopes = [...document.querySelectorAll('[data-gd-ui-style]')].map(el => el.dataset.gdUiStyle);
      gdPrefOwner = 'different-owner'; window.dispatchEvent(new Event('gd-auth-changed'));
      fixture.check(fixture.pending.every(row => row.signal.aborted), 'auth aborts outstanding source requests');
      fixture.check(!fixture.row.querySelector('[data-gd-ui-style]'), 'auth clears old passive body scopes synchronously');
      fixture.check(fixture.scopes.every(id => !document.querySelector('style[data-gd-ui-styles="' + id + '"]')), 'auth releases old scoped styles');
      for (const row of fixture.pending) row.resolve(fixture.selected[row.identity]);
    });
    await page.evaluate(() => Promise.all(fixture.loads));
    await page.evaluate(() => fixture.check(!fixture.row.querySelector('[data-gd-ui-style]'), 'late source result cannot revive retired owners'));
    assert.deepEqual(errors, []);
    console.log('PASS type/binding native controls, nested collapse and auth lifetime');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
