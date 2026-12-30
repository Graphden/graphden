// Lesson 12 — trace two users of one cache cell.
//
// Part of the interactive-tutorial drift guard: walks every step of its
// lessons by doing the real UI actions, so a renamed class or a changed
// flow fails HERE, not on a visitor. The lessons are split across files
// because the runner caps one file at 5 minutes — see
// tutorial-tour-helpers.js.
//
// Run from this directory:  node edit-tutorial-tour-ux-state.test.js
// Exit code 0 = PASS, 1 = FAIL.

const {chromium} = require('playwright');
const {assert, newContext} = require('./edit-test-helpers');
const {
  closeTourBrowser, waitTourTitle, clickTourButton, filterAndSelect, tourWhere, waitTourClosed,
} = require('./tutorial-tour-helpers');


(async () => {
  const {browser, page} = await newContext(chromium, {boot: false});
  page.on('dialog', (d) => { d.accept().catch(() => {}); });
  console.log('edit-tutorial-tour-ux-state.test — lesson 12');
  let failed = false;
  try {
    const BASE = process.env.GRAPHDEN_URL || 'http://localhost:9002';

    // ---------- Lesson 12 — in-graph state ----------
    await page.goto(BASE + '/?tutorial=12');
    await waitTourTitle(page, 'A graph can remember', 150000);
    assert(await clickTourButton(page, 'Next'), 'lesson 12 Next');
    async function inspect(title, name, next, parent, fields, dependencies) {
      await waitTourTitle(page, title, 150000);
      await filterAndSelect(page, name.replace(/^_/, ''), name);
      await waitTourTitle(page, next, 150000);
      const data = await page.evaluate(() => {
        const byId = new Map(graphData.fns.map(fn => [fn.id, fn.name]));
        const current = graphData.fns.find(fn => fn.id === selectedFnId);
        return {
          parents: current['parent-ids'].map(id => byId.get(id)),
          fields: window.gdStructuredInputFor(selectedFnId).fields.map(field => field.name).sort(),
          names: [...byId.values()],
          cell: graphData.fns.find(fn => fn.name === 'response-cache-cell')?.id,
        };
      });
      assert(data.parents.includes(parent), name + ' inherits ' + parent);
      assert(JSON.stringify(data.fields) === JSON.stringify(fields), name + ' exposes ' + fields);
      assert(dependencies.every(dep => data.names.includes(dep)), name + ' uses ' + dependencies);
      assert(data.cell, 'cache cell present');
      return data.cell;
    }
    const cell = await inspect('Find the cache', 'response-cache-cell', 'One cell', 'cell', [], []);
    assert(await clickTourButton(page, 'Next'), 'follow the reader');
    const read = await inspect('Follow a read', 'response-cache-get', 'What does the caller supply?',
      'get', ['key'], ['_response-cache-current', 'deref']);
    assert(read === cell, 'reader uses the same cell');
    assert(await clickTourButton(page, 'Next'), 'follow the writer');
    const write = await inspect('Follow a write', '_response-cache-store', 'The same cell',
      'reset', ['key', 'value'], ['_cache-updated']);
    assert(write === cell, 'writer uses the same cell');
    assert(await clickTourButton(page, 'Finish'), 'lesson 12 Finish');
    await waitTourClosed(page, 30000);
    console.log('  lesson 12: walked');

  } catch (err) {
    failed = true;
    console.error('FAIL:', err.message);
    try {
      console.error('  tour at failure:', await tourWhere(page));
      await page.screenshot({path: '/tmp/edit-tutorial-tour-ux-state.test-fail.png'});
      console.error('  screenshot: /tmp/edit-tutorial-tour-ux-state.test-fail.png');
    } catch (_) { /* page may be gone */ }
  } finally {
    await closeTourBrowser(browser, page, failed);
  }
  if (!failed) console.log('PASS');
  process.exit(failed ? 1 : 0);
})();
