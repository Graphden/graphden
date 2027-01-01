// The derived collection operation narrows its value to a callback. Its
// provenance belongs to that field inside the structured input disclosure.
const {chromium} = require('playwright');
const {assert, newContext, BASE} = require('./edit-test-helpers');

(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  try {
    await page.goto(BASE + '/#core.collections.assoc-fn');
    const card = page.locator('.node-overlay[data-fn-name="assoc-fn"]');
    const chip = card.locator('.structured-input-strip button.type-chip-expandable');
    const host = page.locator('.type-inline-host[data-structured-inputs]:visible');
    await chip.waitFor({timeout: 60000});
    await page.waitForFunction(() => graphTypesReady() && !graph.animating && graphReady());
    assert(await chip.getAttribute('tabindex') === '0', 'input disclosure is keyboard accessible');
    assert(await host.count() === 0, 'input panel is initially closed');
    await chip.click();
    await host.waitFor();
    assert(await chip.getAttribute('aria-expanded') === 'true', 'expanded state is announced');
    const text = await host.innerText();
    assert(/\bvalue\b/.test(text) && /\bkey\b/.test(text), 'panel lists both key and value');
    await chip.click();
    await host.waitFor({state: 'hidden'});
    assert(await chip.getAttribute('aria-expanded') === 'false', 'second click folds the panel');

    await chip.press('Enter');
    const badge = host.locator('.arg-type-provenance');
    await badge.click({timeout: 10000});
    const dialog = page.locator('.provenance-popover.visible');
    await dialog.waitFor();
    assert(await badge.getAttribute('aria-expanded') === 'true', 'provenance trigger is expanded');
    assert(await dialog.getByRole('link', {name: 'assoc', exact: true}).isVisible(),
      'the narrowing links to the original collection operation');
    await page.keyboard.press('Escape');
    await dialog.waitFor({state: 'hidden'});
    assert(errors.length === 0, 'no browser errors: ' + errors.join(', '));
    console.log('PASS');
  } finally {
    await browser.close();
  }
})().catch(error => {
  console.error('type chip expand failed:', error);
  process.exitCode = 1;
});
