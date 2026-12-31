// Bind and rotate an inline secret through the input editor. The public
// subtree must not carry the stored path or either secret value. Unlink
// the exact saved version and check the field becomes writable again.
// Run from this directory:  node edit-secret-inline.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext, api, getEntities, nodeApi, BASE} =
  require('./edit-test-helpers');


const RUN_ID = '-' + process.pid + '-' + Date.now().toString(36);
const FN = 'secret-inline-probe' + RUN_ID;
const PATH = 'tutorial/inline' + RUN_ID;


const SECRET_INITIAL = 'synthetic-inline-secret-initial-' + require('node:crypto').randomBytes(16).toString('hex');
const SECRET_ROTATED = 'synthetic-inline-secret-rotated-' + require('node:crypto').randomBytes(16).toString('hex');
assert(![FN, PATH].some(text => [SECRET_INITIAL, SECRET_ROTATED].some(value => text.includes(value))),
  'secret sentinels are disjoint from public fixture labels');
const owned = [];
const headers = {'X-Graphden-Branch': 'main'};
const saveOwned = () => require('node:fs').writeFileSync('/tmp/graphden-inline-owned' + RUN_ID + '.json',
  JSON.stringify(owned), {mode: 0o600});
async function cleanup(page) {
  for (const receipt of owned) {
    if (receipt.removed) continue;
    assert(receipt.confirmed, 'unconfirmed creation retained');
    const row = (await getEntities(page, receipt.id)).fns.find(fn => fn.id === receipt.id);
    if (row) {
      assert(row.name === receipt.name && row['namespace-id'] === receipt['namespace-id'], 'exact cleanup identity unchanged');
      assert((await nodeApi('DELETE', '/api/entities/fn/' + receipt.id, undefined, headers)).ok, 'owned delete succeeded');
    }
    assert(!(await getEntities(page, receipt.id)).fns.some(fn => fn.id === receipt.id), 'owned function absent');
    receipt.removed = true; saveOwned();
  }
}


(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => { d.accept(); });
  console.log('edit-secret-inline — 🔒 on the card, rotate in place, delete');

  try {
    await page.goto(BASE + '/?branch=main');
    await page.waitForSelector('#auth-lock-btn', {timeout: 10000});

    const sqlExec = (await getEntities(page, 'sql-exec')).fns.find((f) => f.name === 'sql-exec');
    assert(sqlExec, 'sql-exec found');
    const created = await nodeApi('POST', '/api/entities/fn', new URLSearchParams({name: FN, 'parent-ids': sqlExec.id}).toString(), headers);
    const id = created.headers.get('X-Graphden-Created-Id');
    assert(created.ok && /^[a-f0-9-]{36}$/.test(id || ''), 'canonical creation UUID');
    const receipt = {id, name: FN, confirmed: false};
    owned.push(receipt); saveOwned();
    const fn = (await getEntities(page, id)).fns.find((f) => f.id === id && f.name === FN);
    assert(fn, 'canonical created function identity');
    Object.assign(receipt, {'namespace-id': fn['namespace-id'], confirmed: true}); saveOwned();
    assert(fn, FN + ' created');
    const {openInputs, readInput} = require('./structured-input-helpers');
    const control = async () => (await readInput(page, id))['vault-controls']?.find(row => row.path.join('.') === 'password');
    const button = name => page.getByRole('button', {name, exact: true});
    const save = () => page.click('.arg-value-edit-popover .arg-value-edit-btn:not(.arg-value-edit-btn-secondary):not(.arg-value-edit-btn-danger)');
    const open = async () => {
      await page.goto(BASE + '/?branch=main#fn:' + id);
      await openInputs(page, id);
    };
    await open();
    await button('Bind secret password').click();
    await page.fill('[data-secret-field="path"]', PATH);
    await page.fill('[data-secret-field="value"]', SECRET_INITIAL);
    const [bound] = await Promise.all([
      page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/secret-bindings'),
      save(),
    ]);
    if (bound.status() === 503 && process.env.GRAPHDEN_VAULT_OPTIONAL === '1') {
      await cleanup(page);
      await browser.close();
      console.log('SKIP: inline secret binding unavailable (GRAPHDEN_VAULT_OPTIONAL=1)');
      process.exit(0);
    }
    assert(bound.ok(), 'Vault accepted the binding');
    const bindingId = (await bound.json()).binding.id;
    const saved = await control();
    assert(saved['binding-id'] === bindingId && saved['version-id'], 'exact binding and version are visible');
    await page.waitForFunction(() => !document.querySelector('.arg-value-edit-popover'));
    await page.reload();
    await openInputs(page, id);
    await button('Rotate secret password').click();
    await page.waitForSelector('.arg-value-edit-secret-form-rotate');
    assert(await page.locator('[data-secret-field="path"]').count() === 0, 'rotation cannot change the path');
    assert(await page.locator('[data-secret-field="value"]').inputValue() === '', 'rotation never preloads the secret');
    const rotated = page.waitForResponse((r) => /\/api\/secret-bindings\//.test(r.url()) && r.request().method() === 'PUT', {timeout: 30000});
    await page.fill('.arg-value-edit-popover [data-secret-field="value"]', SECRET_ROTATED);
    await page.click('.arg-value-edit-popover .arg-value-edit-btn:not(.arg-value-edit-btn-secondary):not(.arg-value-edit-btn-danger)');
    const resp = await rotated;
    const body = await resp.json().catch(() => null);
    assert(resp.status() === 200 && body && body.ok === true && body.version >= 2,
      'PUT rotated to a new KV version (status: ' + resp.status() + ')');
    await page.waitForFunction(() => !document.querySelector('.arg-value-edit-popover'), null, {timeout: 15000});
    assert(await page.evaluate(values => values.every(value => !document.body.textContent.includes(value)
      && !Array.from(document.querySelectorAll('[title]')).some(el => el.title.includes(value))), [SECRET_INITIAL, SECRET_ROTATED]),
      'both secret versions are absent from rendered text and titles');
    const after = await api(page, 'GET', '/api/graph/entities?scope=subtree&root-id=' + fn.id);
    const current = await control();
    assert(current['binding-id'] === bindingId && current['version-id'] === saved['version-id'], 'rotation leaves the input unchanged');
    assert([PATH, SECRET_INITIAL, SECRET_ROTATED].every(value => !JSON.stringify(after).includes(value)),
      'subtree contains no Vault path or secret value');

    // ---- rejections over the API ----
    const plain = await api(page, 'PUT', '/api/secret-bindings/' + bindingId, {});
    assert(plain && plain.ok === false && /value/.test(plain.error || ''),
      'a rotate without a value is refused');

    await button('Rotate secret password').click();
    const [removed] = await Promise.all([
      page.waitForResponse(r => new URL(r.url()).pathname === '/api/structured-input/apply'
        && r.request().postDataJSON()['binding-id'] === bindingId),
      page.click('.arg-value-edit-popover .arg-value-edit-btn-danger'),
    ]);
    assert(removed.ok() && removed.request().postDataJSON()['expected-version'] === saved['version-id'],
      'remove checked the exact version');
    assert((await control())?.['slot-id'], 'the secret field is free again');

    await cleanup(page);
    console.log('PASS');
    await browser.close();
    process.exit(0);
  } catch (e) {
    console.error('FAIL — inline secret lifecycle assertion or transport failed');
    try { await cleanup(page); } catch (_) { console.error('exact owned cleanup failed; confirmation retained'); }
    await browser.close();
    process.exit(1);
  }
})();
