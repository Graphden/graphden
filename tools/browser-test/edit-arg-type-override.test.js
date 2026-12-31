'use strict';

const assert = require('node:assert/strict');
const {getEntities} = require('./edit-test-helpers');
const {withInputProbe, openInputs, setValueConstraint} = require('./structured-input-helpers');

withInputProbe('const', 'value', async (page, owner, open) => {
  const int = (await getEntities(page, 'int')).fns.find(row => row.name === 'int' && !row['namespace-id']);
  assert.ok(int?.id);
  await open();
  const configure = page.getByRole('button', {name: 'Constraints value', exact: true});
  await configure.click();
  const dialog = page.getByRole('dialog', {name: 'Constraints for value', exact: true});
  const select = dialog.getByRole('combobox', {name: 'Input type constraint'});
  assert.equal(await select.inputValue(), '');
  await select.locator('option[value="int"]').waitFor({state: 'attached'});
  await page.evaluate(() => closeInlineEdit());

  // A stale event must never reopen a draft against a replacement snapshot.
  const stale = await configure.elementHandle();
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  await page.route('**/api/graph/entities?scope=subtree*', async route => {
    await gate;
    await route.continue();
  }, {times: 1});
  try {
    const requested = page.waitForRequest(request => {
      const url = new URL(request.url());
      return url.pathname === '/api/graph/entities' && url.searchParams.get('scope') === 'subtree';
    });
    await page.evaluate(() => { void initGraph(); });
    await requested;
    await page.waitForFunction(() => !window.gdGraphEditsReady());
    await stale.evaluate(el => el.dispatchEvent(new MouseEvent('click', {bubbles: true})));
    assert.equal(await dialog.count(), 0, 'old constraint control cannot open during refresh');
  } finally {
    release();
    await stale.dispose();
  }
  await page.waitForFunction(id => window.gdGraphEditsReady() && window.gdStructuredInputFor(id)?.status === 'available', owner);
  await openInputs(page, owner);
  const saved = await setValueConstraint(page, owner, 'int', int.id);
  assert.ok(saved.fields.some(item => item.name === 'value'), 'narrowing keeps the input free');
  assert.ok(!saved.occupied?.length, 'type selection never supplies a value');
  console.log('PASS fresh keyboard constraint edit persists the selected type');
}).catch(error => {
  console.error('edit-arg-type-override failed:', error.message);
  process.exitCode = 1;
});
