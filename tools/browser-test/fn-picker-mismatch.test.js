const assert = require('node:assert/strict');
const path = require('node:path');
const {chromium} = require('playwright');

(async () => {
  const browser = await chromium.launch({headless: true});
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(3000);
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    await page.setContent('<button id="anchor">Bind</button>');
    const editor = path.join(__dirname, '../../resources/packages/app/editor');
    await page.addStyleTag({path: path.join(editor, 'editor-styles.css')});
    await page.evaluate(() => {
      Object.assign(window, {
        gdCanvasTypeStructureGraph: {bind: () => () => {}},
        installTabTrap() {}, observePopoverAnchor() {}, returnFocusTo() {},
        onViewportChanged() {}, compactTypeChipText: () => '',
        graphData: {fns: [{id: 'one', name: 'first'}, {id: 'two', name: 'second'}]},
        API: {api_types_candidates: '/candidates'},
        picked: [],
        authFetch(url) {
          if (url === '/candidates') return {ok: true, json: () => ({ok: true, candidates: []})};
          if (url.includes('=one')) return new Promise(resolve => { window.finish = resolve; });
          return {ok: false, status: 500};
        },
      });
    });
    await page.addScriptTag({path: path.join(editor, 'editor-fn-picker.js')});
    await page.evaluate(() => window.openFnPicker({
      expectedType: 'int', anchorEl: document.querySelector('#anchor'),
      onPick: fn => window.picked.push(fn.id),
    }));
    const rows = page.locator('.fn-picker-list[data-loaded=true] .fn-picker-row');
    await rows.nth(0).click();
    await rows.nth(1).click();
    const status = page.locator('.fn-picker-status');
    assert.match(await status.innerText(), /second is incompatible/);
    await page.evaluate(() => window.finish({ok: false}));
    assert.match(await status.innerText(), /second is incompatible/);
    assert.deepEqual(await page.evaluate(() => window.picked), []);
    await status.getByRole('button', {name: 'Pick anyway'}).click();
    assert.deepEqual(await page.evaluate(() => window.picked), ['two']);
    await page.evaluate(() => {
      const ex = document.body.appendChild(document.createElement('div'));
      ex.className = 'mismatch-explainer';
      ex.style.left = '650px';
      ex.style.top = '50px';
      window.ensureMismatchExplainerEl = () => ex;
      const fetch = window.authFetch;
      window.authFetch = url => url === '/candidates' ? fetch(url) : {
        ok: true, text: () => '<button data-pick-fn-id="one">Pick anyway</button>',
      };
      window.openFnPicker({
        expectedType: 'int', anchorEl: document.querySelector('#anchor'),
        onPick: fn => window.picked.push(fn.id),
      });
    });
    await rows.nth(1).click();
    assert.match(await status.innerText(), /second is incompatible/);
    await rows.nth(0).click();
    assert.deepEqual(await page.evaluate(() => window.picked), ['two']);
    await page.locator('.visible [data-pick-fn-id="one"]').click();
    assert.deepEqual(await page.evaluate(() => window.picked), ['two', 'one']);
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
