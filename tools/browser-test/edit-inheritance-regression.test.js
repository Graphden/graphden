'use strict';

const assert = require('node:assert/strict');
const {api, BASE} = require('./edit-test-helpers');
const {readInput, writeInput, withInputChild, withInputProbe} = require('./structured-input-helpers');

async function inheritedValue(parent, field, initial, changed, expected, updated) {
  await withInputProbe(parent, field, async (page, owner) => {
    const run = async id => (await api(page, 'POST', '/api/execute',
      {'fn-id': id, args: {}, 'persist?': false})).result;
    const seed = await writeInput(page, {action: 'bind', 'fn-id': owner, path: [field], value: initial});
    await withInputChild(page, owner, async child => {
      await page.goto(BASE + '/#fn:' + child);
      await page.waitForFunction(id => selectedFnId === id && graphReady() && !graph.animating, child);
      const inherited = await readInput(page, child);
      assert.ok(!inherited.fields.some(item => item.name === field), 'bound input is no longer free');
      assert.ok(!inherited.occupied.some(item => item.path[0] === field), 'ancestor bindings are not editable as local rows');
      assert.equal(await run(child), expected);

      // Forging the parent binding id against the child must not grant write access.
      const edit = {action: 'edit', 'binding-id': seed['binding-id'], value: changed};
      const response = await api(page, 'POST', '/api/structured-input/preview', {...edit, 'fn-id': child});
      assert.ok([403, 404, 409, 422].includes(response.status), 'foreign ownership rejected');
      const unchanged = (await readInput(page, owner)).occupied.find(row => row['binding-id'] === seed['binding-id']);
      assert.equal(unchanged['version-id'], seed['version-id']);
      assert.equal(await run(owner), expected);

      const saved = await writeInput(page, {...edit, 'fn-id': owner});
      assert.notEqual(saved['version-id'], seed['version-id']);
      assert.equal(await run(child), updated, 'descendant follows the new parent version');
      assert.equal(await run(owner), updated);
      await writeInput(page, {action: 'remove', 'fn-id': owner, 'binding-id': seed['binding-id']});
      const free = await readInput(page, child);
      assert.ok(free.fields.some(item => item.name === field), 'removing the parent value releases the input');
      await writeInput(page, {action: 'bind', 'fn-id': child, path: [field], value: initial});
      assert.equal(await run(child), expected);
      assert.ok((await readInput(page, owner)).fields.some(item => item.name === field), 'child edits leave the parent free');
    });
  });
}

(async () => {
  await inheritedValue('str-len', 'string', 'hello', 'world!', 5, 6);
  await inheritedValue('add', 'nums', [1, 2], [1, 2, 3], 3, 6);
})().catch(error => {
  console.error('edit-inheritance-regression failed:', error);
  process.exitCode = 1;
});
